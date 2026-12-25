(ns kmet.app.front-end
  "Per-session front-end surfaces for the extension host.

   A session's surface carries the front-end kind (:mode), whether a UI
   port exists (has-ui), the port itself, and optional output sinks. It
   lives on the agent's engine (:front-end atom) and travels with the
   session's dynamic *agent-context*; there is no process-wide install, so
   two sessions in one process never read each other's front end.

   The port is the session's :ui provider port (kmet.app.ui): the hub
   provider routes a hub session's dialogs and output records to that
   session's stream, while the headless provider answers the ABI's degraded
   defaults.")

(defn surface
  "Build a session's extension front-end surface from OPTS. MODE is the
   front-end kind (:interactive | :print | :rpc | ...), UI the capability map
   (kmet.app.ui's provider port), HAS-UI whether a port is available, and
   :context-sink/:entry-sink optional sinks for extension appends."
  [{:keys [mode has-ui ui] :as opts}]
  (assoc (select-keys opts [:context-sink :entry-sink])
         :mode (or mode :print)
         :has-ui (boolean (if (some? has-ui) has-ui (some? ui)))
         :ui (or ui {})))

(defn publish!
  "Publish SURFACE on ENGINE for every extension call made for that
   session: the engine's :front-end atom, which runs bind through
   *agent-context* and out-of-run work reads from the same session
   context. Returns SURFACE."
  [engine surface]
  (when-let [a (:front-end engine)]
    (reset! a surface))
  surface)

(defn read-surface
  "ENGINE's published front-end surface, or nil."
  [engine]
  (some-> (:front-end engine) deref))
