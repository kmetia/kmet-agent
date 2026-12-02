(ns kmet.ui.client
  "The TUI's client boundary.

   The interactive front end reads and writes this namespace; it does not
   require the engine's runtime, lifecycle, submission or event namespaces
   directly. The functions here are the in-process adapter today — they share
   the host's vars by reference — and the protocol client row replaces their
   internals without changing the TUI call sites.

   The require guard (`kmet.ui.test-client-guard`) fails when a TUI namespace
   adds a direct engine require again."
  (:require [kmet.app.debug :as debug]
            [kmet.app.events :as events]
            [kmet.app.session.lifecycle :as lifecycle]
            [kmet.app.session.runtime :as runtime]
            [kmet.app.session.submission :as submission]))

;; runtime: state and settings
(defn active-tools [& args] (apply runtime/active-tools args))
(defn add-bash-result! [& args] (apply runtime/add-bash-result! args))
(defn add-context-message! [& args] (apply runtime/add-context-message! args))
(defn agent-ctx [& args] (apply runtime/agent-ctx args))
(defn apply-run-tools! [& args] (apply runtime/apply-run-tools! args))
(defn cancel-signal [& args] (apply runtime/cancel-signal args))
(defn clear-queues! [& args] (apply runtime/clear-queues! args))
(defn compacting? [& args] (apply runtime/compacting? args))
(defn compaction-queued [& args] (apply runtime/compaction-queued args))
(defn config [& args] (apply runtime/config args))
(defn cwd [& args] (apply runtime/cwd args))
(defn cycle-model! [& args] (apply runtime/cycle-model! args))
(defn cycle-thinking-level! [& args] (apply runtime/cycle-thinking-level! args))
(defn enabled-tool-names [& args] (apply runtime/enabled-tool-names args))
(defn ensure-cwd-session-dir [& args] (apply runtime/ensure-cwd-session-dir args))
(defn extension-context [& args] (apply runtime/extension-context args))
(defn extension-runtime [& args] (apply runtime/extension-runtime args))
(defn find-recent-session [& args] (apply runtime/find-recent-session args))
(defn generate-branch-summary [& args] (apply runtime/generate-branch-summary args))
(defn has-queued-messages? [& args] (apply runtime/has-queued-messages? args))
(defn model [& args] (apply runtime/model args))
(defn model-record [& args] (apply runtime/model-record args))
(defn provider [& args] (apply runtime/provider args))
(defn queues [& args] (apply runtime/queues args))
(defn refresh-loop-stages! [& args] (apply runtime/refresh-loop-stages! args))
(defn refresh-resources! [& args] (apply runtime/refresh-resources! args))
(defn resources [& args] (apply runtime/resources args))
(defn run-options [& args] (apply runtime/run-options args))
(defn scoped-models [& args] (apply runtime/scoped-models args))
(defn session [& args] (apply runtime/session args))
(defn set-active-tools! [& args] (apply runtime/set-active-tools! args))
(defn set-auto-compact! [& args] (apply runtime/set-auto-compact! args))
(defn set-block-images! [& args] (apply runtime/set-block-images! args))
(defn set-compactor! [& args] (apply runtime/set-compactor! args))
(defn set-config! [& args] (apply runtime/set-config! args))
(defn set-follow-up-mode! [& args] (apply runtime/set-follow-up-mode! args))
(defn set-http-idle-timeout-ms! [& args] (apply runtime/set-http-idle-timeout-ms! args))
(defn set-http-total-timeout-ms! [& args] (apply runtime/set-http-total-timeout-ms! args))
(defn set-run-options! [& args] (apply runtime/set-run-options! args))
(defn set-scoped-models! [& args] (apply runtime/set-scoped-models! args))
(defn set-steering-mode! [& args] (apply runtime/set-steering-mode! args))
(defn set-system-prompt! [& args] (apply runtime/set-system-prompt! args))
(defn set-thinking-level! [& args] (apply runtime/set-thinking-level! args))
(defn shell [& args] (apply runtime/shell args))
(defn switch-model! [& args] (apply runtime/switch-model! args))
(defn system-prompt [& args] (apply runtime/system-prompt args))
(defn thinking-level [& args] (apply runtime/thinking-level args))
(defn tool-table [& args] (apply runtime/tool-table args))
(defn turn-running? [& args] (apply runtime/turn-running? args))

;; lifecycle and submission: the session moves and the input chain
(defn emit-session-start-async! [& args] (apply lifecycle/emit-session-start-async! args))
(defn execute-extension-command! [& args] (apply submission/execute-extension-command! args))
(defn extension-command? [& args] (apply submission/extension-command? args))

;; events: the TUI's subscription and emission seam
(defn emit! [& args] (apply events/emit! args))
(defn on-every [& args] (apply events/on-every args))
(defn unsubscribe!
  "Release a subscription: an event subscription record, or the close fn a
   client attachment returns."
  [subscription]
  (if (fn? subscription)
    (subscription)
    (events/unsubscribe! subscription)))

;; client: the session transport the TUI attaches through
(defn connect! [client] ((:connect! client)))
(defn send! [conn command] ((:send! conn) command))
(defn subscribe! [conn id listener] ((:subscribe! conn) id listener))
(defn close! [conn] ((:close! conn)))
(defn ui!
  "Publish an extension UI record on CONN's session stream. Delivery is
   best-effort: a protocol failure must not break the extension call that the
   local UI already rendered."
  [conn record]
  (try
    ((:ui! conn) record)
    (catch Throwable t
      (debug/log "extension UI record not published: " t)
      nil)))
