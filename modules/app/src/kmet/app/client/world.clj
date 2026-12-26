(ns kmet.app.client.world
  "The connection defaults a protocol connection brings: the cwd and explicit
   creation overrides an `:auth` record names, applied to the commands that
   create, load, start or resolve a session. The hub derives the session's
   config and resources from the session cwd (`kmet.app.session.world`), not
   from a client-loaded config. The socket server and the in-process client
   share these rules so a front end sees the same protocol flow over either
   transport: the command's own fields win over the connection defaults."
  (:require [babashka.fs :as fs]
            [kmet.app.config :as cfg]
            [kmet.app.invocation :as invocation]
            [kmet.app.protocol :as protocol]))

(defn- absolute-cwd!
  "AUTH's `:cwd`, absolutized, or nil when it named none. A cwd that is not a
   directory is refused by name."
  [auth]
  (when-let [cwd (:cwd auth)]
    (when-not (and (string? cwd)
                   (fs/directory? cwd))
      (throw (ex-info (str "a connection's :cwd must be an existing directory: "
                           (pr-str cwd))
                      {:type :kmet.app/bad-connection-cwd :cwd cwd})))
    (str (fs/absolutize cwd))))

(defn auth-world
  "The connection defaults a protocol connection's AUTH record brings over
   DEFAULTS (`:settings` the hub's loaded settings, `:create-opts` the hub
   launch overrides): its `:cwd` (absolutized), and its run overrides — the
   `--model`/`--provider`/`--thinking`/`--models`/`--tools`/prompt/session-dir
   keys plus an explicit `:create-opts` map that wins over them.

   A connection no longer brings a full loaded `:config`: the hub derives the
   session config from the session cwd's project settings over the global
   settings (`kmet.app.session.world`). `:config` on the auth record is refused
   by name so an old client fails loudly instead of silently losing its world."
  [{:keys [settings create-opts trusted?] :or {trusted? false}} auth]
  (let [auth (protocol/project-edn auth)
        auth-create-opts (:create-opts auth)]
    (when (contains? auth :config)
      (throw (ex-info (str "a connection's :config is retired: the hub derives "
                           "the session world from the session cwd — send run "
                           "overrides (e.g. :model) or :create-opts instead")
                      {:type :kmet.app/bad-connection-config
                       :config (:config auth)})))
    (when (and (some? auth-create-opts) (not (map? auth-create-opts)))
      (throw (ex-info "a connection's :create-opts must be a map"
                      {:type :kmet.app/bad-connection-create-opts
                       :create-opts auth-create-opts})))
    (when (and (not trusted?)
               (seq (select-keys auth-create-opts [:config :presets])))
      (throw (ex-info (str "this connection cannot supply :config or :presets "
                           "creation options")
                      {:type :kmet.app/forbidden-create-option
                       :create-opts (select-keys auth-create-opts [:config :presets])})))
    (let [settings (or settings {})
          create-opts (merge create-opts
                             (invocation/create-opts auth)
                             auth-create-opts)]
      {:cwd (absolute-cwd! auth)
       :dir (or (:session-dir create-opts)
                (cfg/get-session-dir settings))
       :create-opts create-opts
       :trusted? trusted?})))

(defn apply-world
  "COMMAND with WORLD's defaults under it when it creates, starts, loads or
   resolves a session, and with the session root under a rename or delete.
   A new-session without an explicit :cwd starts in the connection's :cwd —
   the client's folder. The command's own fields win; a nil world leaves
   COMMAND untouched."
  [world command]
  (if-not (map? command)
    command
    (let [{:keys [cwd dir create-opts]} world
          type (:type command)
          create? (= :create-session type)]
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
        (and (#{:create-session :new-session} type)
             (nil? (:cwd command)) (some? cwd)) (assoc :cwd cwd)
        (and create? (nil? (:dir command)) (some? dir)) (assoc :dir dir)
        (and (#{:create-session :new-session :load-session :resolve-session} type)
             (some? create-opts))
        (assoc :create-opts (merge create-opts (:create-opts command)))))))
