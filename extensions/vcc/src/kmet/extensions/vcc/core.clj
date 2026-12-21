;; VCC extension — deterministic compaction plus session recall.
;;
;; Enabling the row mounts the :compactor/vcc service (the app uses it by
;; default when present), registers the deferred `session_recall` tool, and
;; contributes the `:vcc` eval source (`vcc/session-recall`). Row :config holds
;; the VCC settings; see README.md.

(ns kmet.extensions.vcc.core
  (:require [kmet.extension :as ext]
            [kmet.extensions.vcc.compactor :as compactor]
            [kmet.extensions.vcc.session-recall :as session-recall]
            [kmet.srce.core :as srce]))

(defn init
  "Mount the VCC compactor service app-wide, the deferred session_recall tool,
   and the eval source. The row's :config is normalized into the compactor's
   settings and its debug snapshots write under the host agent dir."
  [api]
  (let [config (or (:config api) {})
        strategy (compactor/make-strategy
                  (assoc config :agent-dir (ext/get-agent-dir api)))]
    (ext/provide! api :compactor/vcc strategy {:in (ext/app-root api)})
    (ext/register-tool! api session-recall/definition)
    (ext/register-eval-source!
     api :vcc
     (fn [{:keys [session]}]
       {:doc "Recall the live session history, including entries dropped by compaction."
        :ns {'ext.vcc
             {'session-recall (session-recall/make-eval-recall! session)}}
        :macros {}})
     {:description "Session history recall: vcc/session-recall."
      :verb-names ["ext.vcc/session-recall"]})
    ;; A compaction's summary names session_recall; promote the deferred tool so
    ;; the next request declares it without a tool_search round trip.
    (let [session-api (ext/session api)]
      (ext/on-event
       api :session-compact
       (fn [_event _ctx]
         (when-not (some #(some #{"session_recall"} (get-in % [:data :names]))
                         ((:get-entries session-api) :tool-load))
           ((:append-entry! session-api) :tool-load
                                         {:names ["session_recall"]})))))
    nil))

(srce/defplugin plugin
  {:name :ext/vcc
   :apply (fn [_ctx api] (init api) nil)})
