(ns kmet.ui.tui.interactive.session-connection
  "TUI connection wiring: session selection, client engine and auth."
  (:require [babashka.fs :as fs]
            [kmet.app.invocation :as invocation]
            [kmet.srce.core :as srce]
            [kmet.ui.client :as runtime]))

(defn create-opts
  "The session creation options a TUI run sends through the client: when the
   mode row named any, the preset names mounted under the agent's child ctx.
   Presets stay data so the same command crosses either transport; the session
   registry mounts them when it creates the agent. A profile author's EDN may
   name one preset or a list; an empty list means no presets. The hub derives
   the session config from the session cwd, so the TUI sends no full config."
  [_config opts]
  (let [p (:presets opts)
        presets (if (coll? p) (not-empty (vec p)) p)]
    (cond-> {}
      presets (assoc :presets presets))))

(defn unwind-session!
  "Release the session attachment CONNECT-SESSION! made when the layout
   never became live: close the client (which detaches it). Best-effort — the
   caller is already throwing the layout's failure, so a cleanup error must
   not replace it. Detach leaves the hub session alive for other clients."
  [{:keys [client-conn]}]
  (when client-conn
    (try (runtime/close! client-conn) (catch Throwable _ nil)))
  nil)

(defn- newest-cwd-session
  "The connection's newest stored session in this cwd, or nil when none exists
   or the listing fails."
  [conn]
  (try
    (some-> (runtime/list-sessions conn (str (fs/cwd))) first :path)
    (catch Exception _ nil)))

(defn- session-command
  "The command that registers the run's session through the connection: resolve
   `--session`, load the newest session for this cwd for `--continue`,
   otherwise create (including the landing session `--resume` opens on)."
  [conn opts]
  (cond
    (:session opts) {:type :resolve-session :path (:session opts)}
    (:continue opts) (if-let [path (newest-cwd-session conn)]
                       {:type :load-session :path path}
                       {:type :create-session})
    :else {:type :create-session}))

(defn- client-engine
  "A TUI engine handle over an attached connection: the accessors that have no
   client command read the local ctx/config/cwd/session shadows, while every
   protocol operation goes through the attached client. The TUI creates no
   local agent."
  [ctx config session client-conn]
  {:ctx ctx
   :config (atom config)
   :cwd (atom (or (:cwd session)
                  (str (fs/cwd))))
   :session (atom session)
   ;; set by a move command and consumed by the gap handler, so the initiator
   ;; does not replay the move twice (it also gets the gap)
   :session-move (atom nil)
   :tui-client client-conn
   :tui-state (atom nil)
   :tui-session (atom nil)
   :tui-resources (atom nil)
   :tui-models (atom nil)})

(defn- connection-auth
  "The auth record every TUI connection sends: its cwd, the run's explicit
   overrides (--model and friends, applied to the hub-derived session world),
   its creation options (presets) and the interactive marker that keeps the
   server's idle reaper from dropping a human-attended client. The hub owns
   `:session-dir` as a process setting, so no connection sends it and both
   transports carry the same fields through the connection world."
  [config opts]
  (merge (select-keys opts invocation/run-override-keys)
         {:cwd (str (fs/cwd))
          :interactive? true
          :create-opts (create-opts config opts)}))

(defn connect-session!
  "Open the composition's `:client` connection, register the run's session
   through the session protocol (resolve, continue or create) and return the
   handle the TUI reads through. Both transports take the same path: the
   client is the only access to sessions and agents, and the hub owns them.

   Returns `:engine`, `:client-conn` and the effective `:session` view."
  [ctx config opts]
  (let [client (or (srce/get ctx :client)
                   (throw (ex-info "the TUI needs a :client service on its ctx"
                                   {:type :kmet.app/no-client
                                    :ctx (:name ctx)})))
        conn (runtime/connect! client (connection-auth config opts))]
    (try
      (let [session (runtime/session-for-command! conn (session-command conn opts))]
        {:engine (client-engine ctx config session conn)
         :client-conn conn
         :session session})
      (catch Throwable t
        (unwind-session! {:client-conn conn})
        (throw t)))))
