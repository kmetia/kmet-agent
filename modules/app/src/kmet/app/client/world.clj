(ns kmet.app.client.world
  "The connection defaults a protocol connection brings: the cwd and explicit
   creation overrides an `:auth` record names, applied to the commands that
   create, load, start or resolve a session. The hub derives the session's
   config and resources from the session cwd (`kmet.app.session.world`), not
   from a client-loaded config. The socket server and the in-process client
   share these rules so a front end sees the same protocol flow over either
   transport: the command's own fields win over the connection defaults.

   The trust boundary lives here too. A trusted in-process connection is the
   process owner; a socket connection (`:trusted? false`) may carry run
   overrides and a cwd, never hub-owned policy or the session root itself.
   The hub's `:allowed-roots` setting (default: home and the process cwd) bounds
   every client-supplied cwd and import/export path, while session-file
   commands stay under the hub's session root."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [kmet.app.config :as cfg]
            [kmet.app.invocation :as invocation]
            [kmet.app.libs.path :as path]
            [kmet.app.protocol :as protocol]))

;; ── the trust boundary ───────────────────────────────────────────────────

(def ^:private client-create-opt-keys
  "Creation options a protocol client may send: explicit run overrides only.
   The hub owns `:config`, `:presets` and `:session-dir`."
  (disj (set invocation/run-override-keys) :session-dir))

(def ^:private hub-owned-config-keys
  "Config keys a protocol client may not replace through `set-config`: the
   session root and the hub's trust/policy settings."
  [:session-dir :permissions :allowed-roots])

(defn- untrusted? [world]
  (and (map? world) (not (:trusted? world))))

(defn- policy-active?
  "True when WORLD enforces the protocol trust boundary: an untrusted
   connection with a hub session root."
  [world]
  (and (untrusted? world) (some? (:dir world))))

(defn- fail!
  "Throw ex-info MESSAGE with DATA carrying TYPE."
  [type message data]
  (throw (ex-info message (assoc data :type type))))

(defn- forbidden-opts!
  "Throw the typed refusal a protocol connection gets for hub-owned creation
   options."
  [message opts]
  (fail! :kmet.app/forbidden-create-option message {:create-opts opts}))

(defn- refuse-session-dir!
  "Refuse a client-supplied `:session-dir` from any connection."
  [opts]
  (when (contains? opts :session-dir)
    (forbidden-opts! (str "this connection cannot supply :session-dir: "
                          "the hub owns the session root")
                     {:session-dir (:session-dir opts)})))

(defn- refuse-config-keys!
  [keys]
  (fail! :kmet.app/forbidden-config
         (str "this connection cannot set hub-owned config key(s) "
              (pr-str keys))
         {:keys keys}))

(defn check-create-opts!
  "Validate client-supplied creation options against WORLD's trust boundary.
   Every connection refuses `:session-dir` (the hub owns the process root).
   A trusted in-process connection passes otherwise. A protocol connection may
   send only explicit run overrides: `:config` and `:presets` are hub-owned,
   and unknown keys are refused rather than silently merged. Returns OPTS."
  [world opts]
  (when (map? opts) (refuse-session-dir! opts))
  (when (and (untrusted? world) (some? opts))
    (when-not (map? opts)
      (fail! :kmet.app/bad-connection-create-opts
             "a connection's :create-opts must be a map"
             {:create-opts opts}))
    (when-let [bad (not-empty (select-keys opts [:config :presets]))]
      (forbidden-opts! "this connection cannot supply :config or :presets creation options"
                       bad))
    (when-let [unknown (not-empty (apply dissoc opts client-create-opt-keys))]
      (forbidden-opts! (str "this connection cannot supply creation option(s) "
                            (pr-str (vec (sort (keys unknown))))
                            "; allowed: " (pr-str (sort client-create-opt-keys)))
                       unknown)))
  opts)

(defn check-config!
  "Refuse a `set-config` payload that would replace hub-owned policy or the
   session root. `:session-dir` is refused from every connection; the other
   hub-owned keys are refused from an untrusted connection. The payload must
   be a map — a vector of map entries would merge through
   `clojure.core/merge` just the same."
  [world config]
  (when (and (map? config) (contains? config :session-dir))
    (refuse-config-keys! [:session-dir]))
  (when (untrusted? world)
    (when-not (map? config)
      (fail! :kmet.app/bad-config "set-config :config must be a map"
             {:config config}))
    (let [keys (->> hub-owned-config-keys
                    (filter #(contains? config %))
                    sort
                    vec)]
      (when (seq keys) (refuse-config-keys! keys))))
  config)

(defn- absolute [path]
  (str (fs/normalize (fs/absolutize (fs/expand-home (str path))))))

(defn- canonical-target
  "The canonical form of PATH even when it does not exist yet: the deepest
   existing ancestor is canonicalized and the remaining segments appended, so
   a symlinked parent cannot make a path look contained when it escapes."
  [path]
  (let [abs (absolute path)]
    (if (fs/exists? abs)
      (try (str (fs/canonicalize abs)) (catch Throwable _ abs))
      (loop [x abs suffix ()]
        (let [parent (fs/parent x)]
          (if (or (nil? parent) (fs/exists? x))
            (let [base (try (str (fs/canonicalize x)) (catch Throwable _ x))]
              (str (apply fs/path base suffix)))
            (recur parent (cons (str (fs/file-name x)) suffix))))))))

(defn- path-under? [path root]
  (let [p (fs/path (str path))
        r (fs/path (str root))]
    (or (= p r) (fs/starts-with? p r))))

(defn- under-any-root? [canonical roots]
  (some #(path-under? canonical %) roots))

(defn- outside-root! [what path root]
  (fail! :kmet.app/outside-session-root
         (str what " must be under the hub session root: " (pr-str path))
         {:path path :base-dir root}))

(defn- outside-allowed! [what path world]
  (fail! :kmet.app/outside-allowed-roots
         (str what " is outside the hub's allowed roots: " (pr-str path))
         {:path path :allowed-roots (vec (:allowed-roots world))}))

(defn- assert-root!
  "The hub session root, refusing an explicit path that names another root."
  [world supplied what]
  (let [root (:dir world)]
    (when (some? supplied)
      (when-not (path-under? (canonical-target supplied) (canonical-target root))
        (outside-root! what supplied root)))
    root))

(defn- checked-file!
  "PATH canonicalized, refusing a blank/non-string path with WHAT named."
  [path what]
  (when-not (and (string? path) (not (str/blank? path)))
    (fail! :kmet.app/bad-session-path (str what " needs a path") {:path path}))
  (canonical-target path))

(defn- ednl-file!
  "CANONICAL must be an existing `.ednl` file for WHAT."
  [canonical path what]
  (when-not (and (fs/regular-file? canonical)
                 (str/ends-with? canonical ".ednl"))
    (fail! :kmet.app/bad-session-path
           (str what " must be an existing .ednl file: " (pr-str path))
           {:path path}))
  canonical)

(defn- session-file!
  "PATH as an existing `.ednl` session file under the hub session root; throws
   a typed error otherwise."
  [world path what]
  (let [root (:dir world)
        canonical (checked-file! path what)]
    (when-not (path-under? canonical (canonical-target root))
      (outside-root! what path root))
    (ednl-file! canonical path what)))

(defn- allowed-file!
  "PATH canonicalized under the hub's allowed roots; EXISTING? requires an
   existing `.ednl` file, otherwise a file path (not a directory)."
  [world path what existing?]
  (let [canonical (checked-file! path what)]
    (when-not (under-any-root? canonical (:allowed-roots world))
      (outside-allowed! what path world))
    (if existing?
      (ednl-file! canonical path what)
      (do (when (fs/directory? canonical)
            (fail! :kmet.app/bad-session-path
                   (str what " must name a file, not a directory: "
                        (pr-str path))
                   {:path path}))
          canonical))))

(defn check-export-path!
  "The trust-boundary check for an export target PATH under WORLD. A nil
   path stays nil, a trusted/no-policy world passes PATH through, and an
   untrusted connection's path must stay under the allowed roots and name a
   file (not a directory). Returns the canonical path."
  [world path]
  (cond
    (nil? path) nil
    (policy-active? world) (allowed-file! world path
                                          "export-session :path" false)
    :else path))

(defn check-file-path!
  "The trust-boundary check for a hub file path PATH read on behalf of a
   client (an edit preview): under the allowed roots and naming a file, not a
   directory. A trusted/no-policy world passes PATH through."
  [world path what]
  (if (policy-active? world)
    (allowed-file! world path what false)
    path))

(defn check-session-file!
  "Trust-boundary check for a stored session file path on behalf of a
   client: under WORLD's session root and an existing `.ednl` file when the
   policy is active; a trusted or policy-less world passes PATH."
  [world path what]
  (if (policy-active? world)
    (session-file! world path what)
    path))

(defn check-import-path!
  "Trust-boundary check for an import or fork source path on behalf of a
   client: under WORLD's allowed roots and an existing `.ednl` file when the
   policy is active; a trusted or policy-less world passes PATH."
  [world path what]
  (if (policy-active? world)
    (allowed-file! world path what true)
    path))

(defn folder-completions
  "Directory argument completions for PREFIX on the hub, resolved against the
   connection's cwd. An untrusted connection may only complete directories
   under its allowed roots; a read outside them is refused. Returns nil when
   no directory matches."
  [world prefix]
  (let [base (or (when (map? world) (:cwd world)) (str (fs/cwd)))]
    (when (and (map? world) (policy-active? world))
      (let [dir (canonical-target (path/folder-completion-dir base prefix))]
        (when-not (under-any-root? dir (:allowed-roots world))
          (outside-allowed! "folder-completions :prefix" prefix world))))
    (path/folder-completions base prefix)))

(defn- check-cwd-in!
  "CWD validated as an existing directory under ALLOWED-ROOTS; returns the
   absolutized string."
  [cwd allowed-roots]
  (when-not (and (string? cwd) (fs/directory? cwd))
    (fail! :kmet.app/bad-session-cwd
           (str "a session cwd must be an existing directory: " (pr-str cwd))
           {:cwd cwd}))
  (let [canonical (canonical-target cwd)]
    (when-not (under-any-root? canonical allowed-roots)
      (fail! :kmet.app/outside-allowed-roots
             (str "a session cwd is outside the hub's allowed roots: "
                  (pr-str cwd))
             {:path cwd :allowed-roots (vec allowed-roots)})))
  (absolute cwd))

(defn check-cwd!
  "Validate CWD for an untrusted connection against the world's allowed roots;
   a trusted or policy-less world passes CWD through."
  [world cwd]
  (if (and (policy-active? world) (some? cwd))
    (check-cwd-in! cwd (:allowed-roots world))
    cwd))

(defn check-session-cwd!
  "Refuse an existing recorded session cwd outside WORLD's allowed roots on an
   untrusted connection; a missing cwd (Continue/Fork owns that prompt) or a
   trusted/policy-less world passes. Returns CWD."
  [world cwd]
  (when (and (policy-active? world) (some? cwd))
    (let [abs (absolute cwd)]
      (when (and (fs/directory? abs)
                 (not (under-any-root? (canonical-target abs)
                                       (:allowed-roots world))))
        (outside-allowed! "session cwd" abs world))))
  cwd)

(defn check-session!
  "Validate a session resolved by a command: its file must stay under the hub
   session root and an existing recorded cwd under the allowed roots on an
   untrusted connection. Returns SESSION."
  [world session]
  (when (and (policy-active? world) session)
    (when-let [file (:file session)]
      (when-not (path-under? (canonical-target file)
                             (canonical-target (:dir world)))
        (outside-root! "session file" file (:dir world))))
    (check-session-cwd! world (get-in session [:header :cwd])))
  session)

(defn- path-like? [arg]
  (and (string? arg)
       (or (str/includes? arg "/")
           (str/includes? arg "\\")
           (str/ends-with? arg ".ednl")
           (str/ends-with? arg ".jsonl"))))

(defn- session-root-field!
  "COMMAND with FIELD set to the hub session root, refusing another root."
  [world command field what]
  (assoc command field (assert-root! world (get command field) what)))

(defn- check-command-cwd!
  "COMMAND with a supplied :cwd validated against the allowed roots."
  [world command]
  (cond-> command
    (some? (:cwd command))
    (assoc :cwd (check-cwd! world (:cwd command)))))

(defn- policy-command!
  "Enforce the session-root and allowed-roots policy on COMMAND for an
   untrusted connection with a hub session root."
  [world command]
  (let [type (:type command)]
    (case type
      :create-session
      (check-command-cwd!
       world
       (assoc (session-root-field! world command :dir "create-session :dir")
              :cwd (or (:cwd command) (str (fs/cwd)))))

      :new-session (check-command-cwd! world command)

      :list-sessions
      (session-root-field! world command :dir "list-sessions :dir")

      :resolve-session
      (let [command (session-root-field! world command :base-dir
                                         "resolve-session :base-dir")]
        (if (path-like? (:path command))
          (assoc command :path
                 (session-file! world (:path command) "resolve-session :path"))
          command))

      (:load-session :switch-session)
      (assoc command :path
             (session-file! world (:path command) (str (name type) " :path")))

      (:import-session :plan-session-import :fork-from)
      (assoc command :path
             (allowed-file! world (:path command)
                            (str (name type) " :path") true))

      :export-session
      (cond-> command
        (some? (:path command))
        (assoc :path (check-export-path! world (:path command))))

      (:rename-session :delete-session :read-session-header)
      (session-root-field! world command :base-dir (str (name type) " :base-dir"))

      :rebuild-system-prompt (check-command-cwd! world command)

      command)))

;; ── the connection world ─────────────────────────────────────────────────

(defn- absolute-cwd!
  "AUTH's `:cwd`, absolutized, or nil when it named none. A cwd that is not a
   directory is refused by name."
  [auth]
  (when-let [cwd (:cwd auth)]
    (when-not (and (string? cwd)
                   (fs/directory? cwd))
      (fail! :kmet.app/bad-connection-cwd
             (str "a connection's :cwd must be an existing directory: "
                  (pr-str cwd))
             {:cwd cwd}))
    (str (fs/absolutize cwd))))

(defn- check-auth!
  "Validate AUTH's shape and, on an untrusted connection, its hub-owned
   fields before the connection world is built."
  [auth auth-create-opts trusted?]
  (when (contains? auth :config)
    (fail! :kmet.app/bad-connection-config
           (str "a connection's :config is retired: the hub derives "
                "the session world from the session cwd — send run "
                "overrides (e.g. :model) or :create-opts instead")
           {:config (:config auth)}))
  (when (and trusted? (some? auth-create-opts) (not (map? auth-create-opts)))
    (fail! :kmet.app/bad-connection-create-opts
           "a connection's :create-opts must be a map"
           {:create-opts auth-create-opts}))
  (refuse-session-dir! auth)
  (check-create-opts! {:trusted? trusted?} auth-create-opts))

(defn auth-world
  "The connection defaults a protocol connection's AUTH record brings over
   DEFAULTS (`:settings` the hub's loaded settings, `:create-opts` the hub
   launch overrides): its `:cwd` (absolutized and, for an untrusted connection,
   under the hub's `:allowed-roots`), and its run overrides — the
   `--model`/`--provider`/`--thinking`/`--models`/`--tools`/prompt keys plus an
   explicit `:create-opts` map that wins over them. The hub's `:settings`
   carry the process session root (`--session-dir` resolved at startup).

   A connection no longer brings a full loaded `:config`: the hub derives the
   session config from the session cwd's project settings over the global
   settings (`kmet.app.session.world`). `:config` on the auth record is refused
   by name so an old client fails loudly instead of silently losing its world.
   No connection can supply `:session-dir` (auth or creation options); an
   untrusted connection also cannot supply `:config`/`:presets` or unknown
   creation options: the hub owns the session root, policy and composition."
  [{:keys [settings create-opts trusted?] :or {trusted? false}} auth]
  (let [auth (protocol/project-edn auth)
        auth-create-opts (:create-opts auth)
        _ (check-auth! auth auth-create-opts trusted?)
        roots (cfg/get-allowed-roots settings)
        cwd (absolute-cwd! auth)
        create-opts (merge create-opts
                           (invocation/create-opts auth)
                           auth-create-opts)
        dir (cfg/get-session-dir settings)
        allowed-roots (vec (distinct (concat (map canonical-target roots)
                                             (when dir
                                               [(canonical-target dir)]))))
        _ (when (and cwd (not trusted?))
            (check-cwd-in! cwd allowed-roots))]
    {:cwd cwd
     :dir dir
     :allowed-roots allowed-roots
     :create-opts create-opts
     :trusted? trusted?}))

(defn- resolve-command-cwd
  "CWD resolved against BASE when it is relative, or absolutized when it is
   absolute. The hub resolves command cwds on its own filesystem; the
   connection's cwd is the base for a relative client-supplied folder."
  [base cwd]
  (let [expanded (fs/expand-home (str cwd))]
    (if (fs/absolute? expanded)
      (str (fs/absolutize expanded))
      (str (fs/absolutize (fs/path (str base) expanded))))))

(defn- with-folder-cwd
  "COMMAND with a folder command's :cwd resolved against the connection cwd,
   or defaulted to it when absent. Non-folder commands pass through."
  [base-cwd command]
  (if-not (#{:create-session :new-session} (:type command))
    command
    (cond
      (some? (:cwd command))
      (update command :cwd #(resolve-command-cwd
                             (or base-cwd (str (fs/cwd))) %))

      (some? base-cwd) (assoc command :cwd base-cwd)
      :else command)))

(defn- with-defaults
  "COMMAND with WORLD's connection defaults filled in where it names none."
  [{:keys [cwd dir create-opts]} command]
  (let [type (:type command)
        command (with-folder-cwd cwd command)]
    (cond-> command
      (and (= :resolve-session type)
           (nil? (:base-dir command))
           (some? dir)) (assoc :base-dir dir)
      ;; the session-admin operations read/write/delete on disk: the
      ;; connection's session root decides what they may touch, never the client
      (and (#{:rename-session :delete-session :read-session-header} type)
           (some? dir)) (assoc :base-dir dir)
      (and (= :list-sessions type)
           (nil? (:dir command))
           (some? dir)) (assoc :dir dir)
      (and (= :create-session type)
           (nil? (:dir command)) (some? dir)) (assoc :dir dir)
      (and (#{:create-session :new-session :load-session :resolve-session}
            type)
           (some? create-opts))
      (assoc :create-opts (merge create-opts (:create-opts command))))))

(defn apply-world
  "COMMAND with WORLD's defaults under it when it creates, starts, loads or
   resolves a session, and with the hub's trust-boundary policy applied on an
   untrusted connection. A new-session without an explicit :cwd starts in the
   connection's :cwd — the client's folder. The command's own fields win,
   except the hub-owned session root and, for untrusted connections, the
   allowed-roots and session-root checks. A nil world leaves COMMAND
   untouched."
  [world command]
  (if-not (map? command)
    command
    (do (check-create-opts! world (:create-opts command))
        (let [command (with-defaults world command)]
          (if (policy-active? world)
            (policy-command! world command)
            command)))))
