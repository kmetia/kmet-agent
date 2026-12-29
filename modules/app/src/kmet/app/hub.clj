(ns kmet.app.hub
  "The hub's UI and approval delivery rows.

   A hub session's dialogs and permission asks travel as records on the
   session stream: `:ui-request` for an extension dialog and `:request`
   (`:method :ask`) for an approval. The session registry owns the pending
   answers; a front end — an in-process or attached TUI client, or another
   protocol client — renders the record and answers with `:respond`. The
   server profile and an in-process `:tui` run both mount these rows, so the
   in-process path and the socket path have one delivery seam."

  (:require [kmet.app.extensions.core :as extensions]
            [kmet.app.permissions :as permissions]
            [kmet.app.protocol :as protocol]
            [kmet.app.tools.registry :as tool-registry]
            [kmet.app.tools.util :as tool-util]
            [kmet.app.ui :as ui]
            [kmet.app.ui-port :as ui-port]
            [kmet.host.concurrent :as concurrent]
            [kmet.srce.core :as srce]))

;; ── dialogs ───────────────────────────────────────────────────────────────

(defn- session-registry
  "The session registry service when it answers OP, else a composition error."
  [ctx op]
  (let [registry (srce/get ctx :sessionRegistry)]
    (when-not (fn? (get registry op))
      (throw (ex-info (str "hub rows need the :sessionRegistry service ("
                           (name op) ")")
                      {:type :kmet.app/incomplete-service
                       :missing :sessionRegistry})))
    registry))

(defn- with-call-title
  "REQUEST with the tool's one-line call title resolved from RUN-CTX's tool
   registry, when the tool declares one."
  [run-ctx request]
  (let [tools (srce/get run-ctx :tools)
        tool (when tools (tool-registry/get-tool tools (:tool-name request)))
        call (when tool (tool-util/title-body (:title tool) (:args request)))]
    (cond-> request
      call (assoc :call call))))

(defn- serve-approvals
  "The `:hub-approvals` row: a run's `:ask` is the session registry's
   per-session question, broadcast to the session's subscribers. The registry
   owns the wait and the cancellation rule."
  [ctx _config]
  (let [registry (session-registry ctx :ask!)]
    (srce/provide! ctx :approvals
                   (permissions/approver (fn [run-ctx request]
                                           ((:ask! registry) run-ctx
                                                             (with-call-title run-ctx request))))
                   {:in (:parent ctx)})))

(srce/defplugin approvals
  {:name :hub-approvals
   :inject [:sessionRegistry]
   :provide #{:approvals}
   :apply serve-approvals})

(def default-ui-request-timeout-ms
  "How long a hub-side extension dialog waits for an answer before taking the
   ABI's default."
  300000)

(def provider-capabilities
  "The optional UI capabilities the hub provider advertises: its dialog answer
   plus every output method `ui-port/record-port` emits."
  (conj ui-port/output-capabilities :dialogs))

(defn- current-session-id
  "The session the current run belongs to, or nil outside a run."
  []
  (when-let [session-fn (:session extensions/*agent-context*)]
    (:id (session-fn))))

(defn- await-ui-answer
  "Wait for ANSWER: the answer value from the interaction answer map, or a
   default with `:cause :cancelled|:timeout` when the run is cancelled or the
   deadline passes."
  [answer timeout-ms request]
  (let [deadline (+ (concurrent/monotonic-ms) (long timeout-ms))
        signal (:signal request)
        default (extensions/ui-request-default (:kind request))]
    (loop []
      (cond
        (realized? answer)
        {:value (protocol/ui-request-answer @answer request)}

        (and signal @signal)
        {:value default :cause :cancelled}

        (>= (concurrent/monotonic-ms) deadline)
        {:value default :cause :timeout}

        :else (do (Thread/sleep 20) (recur))))))

(defn- ui-request!
  "Ask the current run's session subscribers and wait for the interaction
   answer. The descriptor is stamped `:source :extension`; the registry refuses
   an unknown or malformed descriptor and this answers the ABI default instead
   of publishing it. The wait has a deadline and watches the run's cancel
   signal; an unanswered request takes the ABI default instead of parking the
   run forever and is cleared from the registry's pending map with the cause so
   every attached client dismisses its dialog."
  [registry timeout-ms request]
  (let [session (current-session-id)
        default (extensions/ui-request-default (when (map? request)
                                                 (:kind request)))]
    (if (or (nil? session) (not (map? request)))
      default
      (let [request-id (or (:id request) (str "ui-" (random-uuid)))
            request (assoc request :id request-id :source :extension)
            answer (try ((:request! registry) session request)
                        (catch Exception e
                          (if (= :kmet.app/invalid-interaction
                                 (:type (ex-data e)))
                            nil
                            (throw e))))]
        (if answer
          (let [timeout (protocol/interaction-timeout-ms request timeout-ms)
                {:keys [value cause]} (await-ui-answer answer timeout request)]
            (when (and cause (not (realized? answer)))
              (when-let [respond! (:respond! registry)]
                (try (respond! session {:id request-id
                                        :cause cause
                                        :answer {:cancelled true :value nil}})
                     (catch Throwable _ nil))))
            value)
          default)))))

(defn- serve-ui
  "The `:hub-ui` row: extension dialogs in a run route to that run's session
   subscribers, and output-only UI calls become `:ui-request` records on the
   same stream. A dialog is the one a client must answer."
  [ctx config]
  (let [registry (session-registry ctx :request!)
        output (ui-port/record-port
                {}
                (fn [record]
                  (when-let [session (current-session-id)]
                    (try ((:ui! registry) session record)
                         (catch Throwable t
                           (srce/log! ctx :warn
                                      "hub: extension UI record not published" t))))))]
    (ui/provide! ctx :hub
                 (assoc output
                        :kind :hub
                        :extension-mode (or (:extension-mode config)
                                            (:mode config)
                                            :rpc)
                        :render-tree (fn [_tree] nil)
                        :request! (fn [_ctx request]
                                    (ui-request! registry
                                                 (or (:request-timeout-ms config)
                                                     default-ui-request-timeout-ms)
                                                 request))
                        :capabilities provider-capabilities))))

(srce/defplugin ui
  {:name :hub-ui
   :inject [:sessionRegistry]
   :provide #{:ui}
   :apply serve-ui})
