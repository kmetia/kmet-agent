(ns kmet.app.client.world
  "The session creation world a protocol connection brings: the defaults
   an `:auth` record names, applied to the commands that create, load, start
   or resolve a session. The socket server and the in-process client share
   these rules so a front end sees the same protocol flow over either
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
  "The session creation defaults a connection's AUTH record brings over
   DEFAULTS (`:settings` the process settings, `:create-opts` the process
   invocation overrides). The connection's full loaded `:config` is merged
   over the process settings, its `:create-opts` over the invocation
   defaults, and its `:cwd` is absolutized. The client's own command fields
   win over any default."
  [{:keys [settings create-opts]} auth]
  (let [auth (protocol/project-edn auth)
        config (:config auth)]
    (when (and (some? config) (not (map? config)))
      (throw (ex-info "a connection's :config is a map of settings overrides"
                      {:type :kmet.app/bad-connection-config :config config})))
    (let [settings (merge settings config)
          create-opts (cond-> (merge create-opts
                                     (invocation/create-opts auth)
                                     (:create-opts auth))
                        config (assoc :config settings))]
      {:cwd (absolute-cwd! auth)
       :dir (or (:session-dir create-opts)
                (cfg/get-session-dir settings))
       :create-opts create-opts})))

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
