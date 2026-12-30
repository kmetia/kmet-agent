(ns kmet.app.session.interactions
  "Session stream records, pending interactions and multi-step flows.
   Helpers here operate on a session entry owned by
   kmet.app.session.registry."
  (:require [kmet.app.debug :as debug]
            [kmet.app.protocol :as protocol]
            [kmet.app.wire :as wire]
            [kmet.host.concurrent :as concurrent]))

(def ^:private cancelled-interaction-answer
  "The answer map for a cancelled or dismissed UI interaction."
  {:cancelled true :value nil})

(def ^:private dismissed-interaction-answer
  "The internal answer map for a flow step closed programmatically. It must
   not look like a client cancellation, which cancels the whole flow."
  {:cancelled false :value nil :dismissed true})

(defn now-ms []
  (concurrent/monotonic-ms))

(defn locked
  "Run F under ENTRY's lock. One session's stream, subscribers, pending
   questions and agent lifecycle are one ordered state: attach/replay and a
   live publish cannot interleave, and a reaper cannot dispose an agent a send
   is just starting."
  [lock f]
  (.lock lock)
  (try (f) (finally (.unlock lock))))

(defn- remember!
  "Append RECORD to ENTRY's replay ring with its delivery ORIGIN (nil for a
   broadcast record, a subscriber id for an initiator-scoped record), keeping
   at most MAX-RECORDS."
  [entry record origin max-records]
  (swap! (:records entry)
         (fn [records]
           (let [records (conj records {:record record :origin origin})
                 excess (- (count records) max-records)]
             (if (pos? excess)
               (subvec records excess)
               records)))))

(defn subscriber-id!
  [subscriber]
  (or (:id subscriber)
      (throw (ex-info "a session subscriber needs an :id"
                      {:type :kmet.app/bad-session-subscriber}))))

(defn broadcast!
  "Send RECORD to subscribers. A non-nil ORIGIN targets only that subscriber
   (initiator scope); nil sends to every subscriber. A failing subscriber is
   logged and dropped; one dead wire must not stop the session's other clients
   or the run. Returns how many subscribers accepted the record."
  [entry record origin]
  (let [subscribers (cond-> @(:subscribers entry)
                      origin (select-keys [origin]))]
    (reduce (fn [delivered [id subscriber]]
              (try
                ((:send! subscriber) record)
                (inc delivered)
                (catch Throwable t
                  (debug/log "session registry: subscriber send failed (dropping " id "): " t)
                  (swap! (:subscribers entry) dissoc id)
                  delivered)))
            0
            subscribers)))

(defn- record-stream!
  "Stamp RECORD as this session's next stream record, refresh ENTRY's
   activity clock and keep it for replay with delivery ORIGIN; returns the
   stamped record. The record is projected to EDN first: a record with a live
   object is logged and dropped (nil), so it never enters the ring or a
   subscriber. The caller holds ENTRY's lock."
  [entry record origin max-records]
  (if-let [projected (protocol/wire-record record)]
    (let [record (protocol/stamp projected (:seqs entry) (:id entry))]
      (reset! (:last-active entry) (now-ms))
      (remember! entry record origin max-records)
      record)
    (do
      (debug/log "session registry: dropping a non-EDN stream record")
      nil)))

(defn emit!
  "Stamp RECORD as this session's next stream record, keep it for replay and
   send it to every subscriber, or only ORIGIN when non-nil. Returns the
   stamped record, or nil when the record was not EDN-safe and was dropped."
  ([entry record max-records]
   (emit! entry record nil max-records))
  ([entry record origin max-records]
   (locked (:lock entry)
           (fn []
             (when-let [record (record-stream! entry record origin max-records)]
               (broadcast! entry record origin)
               record)))))

(defn signal-bash-cancel!
  "Request cancellation of bash JOB on ENTRY and publish one :bash-cancel
   record. Must be called with ENTRY's lock held. Returns true only when this
   call published the cancellation."
  [entry job max-records]
  (when-not @(:abandoned? job)
    (reset! (:signal job) true)
    (when (compare-and-set! (:cancel-announced? job) false true)
      (emit! entry {:type :bash-cancel :bash-id (:id job)} max-records)
      true)))

(defn publish!
  "Stamp EVENT as this session's next stream record, keep it for replay and
   send it to every subscriber."
  [entry event max-records]
  (emit! entry (wire/wire-event event) max-records))

(defn publish-pending!
  "Publish RAW as a stamped pending question identified by ID. PENDING carries
   the answer promise, UI flag, delivery `:scope` (`:session` or `:initiator`)
   and the originating subscriber `:origin` for initiator scope. Registers the
   pending entry before broadcasting so an answer racing delivery is accepted.
   A session-scoped question goes to every subscriber; an initiator-scoped one
   only to `:origin`. Returns `:published` when delivered, else `:no-target`,
   `:pending-limit`, `:duplicate`, `:detached` or `:invalid`. A failed
   publication removes the pending entry and may publish a
   `:request-resolved :detached` record so replay never shows an unanswerable
   question."
  [entry id pending raw max-records max-pending]
  (locked (:lock entry)
          (fn []
            (let [scope (or (:scope pending) :session)
                  origin (when (= :initiator scope) (:origin pending))
                  subscribers @(:subscribers entry)
                  reaches? (if (= :initiator scope)
                             (contains? subscribers origin)
                             (boolean (seq subscribers)))]
              (cond
                (not reaches?) :no-target
                (>= (count @(:pending entry)) max-pending) :pending-limit
                (contains? @(:pending entry) id) :duplicate
                :else
                (if-let [record (record-stream! entry raw origin max-records)]
                  (do
                    (swap! (:pending entry) assoc id
                           (assoc pending :scope scope :origin origin
                                  :record record))
                    (if (pos? (broadcast! entry record origin))
                      :published
                      (do
                        (swap! (:pending entry) dissoc id)
                        (emit! entry {:type :request-resolved
                                      :id id
                                      :reason :detached}
                               origin max-records)
                        :detached)))
                  :invalid))))))

(defn resolve-pending!
  "Close pending question ID in ENTRY: remove it, publish a
   `:request-resolved` record carrying REASON to the pending entry's delivery
   scope, and deliver ANSWER-FN's value for the pending entry to the waiting
   caller. Returns true when this call closed it, false when it was already
   resolved."
  [entry id answer-fn reason max-records]
  (locked (:lock entry)
          (fn []
            (let [[old _] (swap-vals! (:pending entry) dissoc id)]
              (when-let [pending (get old id)]
                (emit! entry {:type :request-resolved
                              :id id
                              :reason reason}
                       (:origin pending) max-records)
                (deliver (:answer pending) (answer-fn pending))
                true)))))

(defn delivery-visible?
  "Whether a delivery ORIGIN is visible to SUBSCRIBER-ID: nil means broadcast,
   otherwise only the named subscriber receives the record."
  [origin subscriber-id]
  (or (nil? origin) (= origin subscriber-id)))

(defn pending-records
  "Pending question records that SINCE has not seen, REPLAY does not already
   carry, and SUBSCRIBER-ID may receive: an evicted ask or dialog a late
   subscriber must still be able to answer, filtered by delivery scope."
  [entry replay since subscriber-id]
  (let [pending-seq #(or (:seq (:record %)) 0)
        replayed-ids (into #{}
                           (comp (filter #(#{:request :ui-request} (:type %)))
                                 (keep :id))
                           replay)]
    (->> @(:pending entry)
         vals
         (filter (fn [pending]
                   (and (delivery-visible? (:origin pending) subscriber-id)
                        (not (contains? replayed-ids (:id (:record pending))))
                        (> (pending-seq pending) since))))
         (sort-by pending-seq)
         (mapv :record))))

(defn deny-pending!
  "Answer every question ENTRY still holds with a deny (approvals) or a
   cancelled interaction answer and publish a `:request-resolved` dismissal
   (REASON) for each in its delivery scope, so replay and the permitted
   attached clients see the question closed. Used when the last subscriber
   detaches, the session moves or its agent goes away: nobody can answer now,
   and a run must not stay parked on a question nobody will see."
  [entry max-records reason]
  (let [[old _] (swap-vals! (:pending entry) (constantly {}))]
    (doseq [[id {:keys [answer ui? origin]}] old]
      (deliver answer (if ui?
                        cancelled-interaction-answer
                        {:decision :deny
                         :reason "no client is attached to this session"}))
      (emit! entry {:type :request-resolved
                    :id id
                    :reason reason}
             origin max-records))))

(defn cancel-pending-by-origin!
  "Resolve every pending initiator-scoped question whose origin is ORIGIN with
   a cancelled answer and REASON."
  [entry origin reason max-records]
  (doseq [id (->> @(:pending entry)
                  (keep (fn [[id pending]]
                          (when (and origin (= origin (:origin pending)))
                            id)))
                  vec)]
    (resolve-pending! entry id
                      (constantly cancelled-interaction-answer)
                      reason max-records)))

(defn- interaction-request!
  "REQUEST projected as a validated `:ui-request` record, or throw
   `:kmet.app/invalid-interaction` for a malformed descriptor. Returns
   `[request-id kind record]`."
  [request]
  (when-not (map? request)
    (throw (ex-info "an interaction request must be an EDN map"
                    {:type :kmet.app/invalid-interaction
                     :request request})))
  (let [request-id (or (:id request) (str "ui-" (random-uuid)))
        record (protocol/ui-request request request-id)]
    (when-let [error (protocol/shape-error record)]
      (throw (ex-info error
                      {:type :kmet.app/invalid-interaction
                       :error error
                       :request request})))
    [request-id (:kind request) record]))

(defn- effective-interaction-scope
  "The delivery scope for interaction REQUEST within SCOPE-DEFAULT: a secret
   request is always :initiator; an explicit `:scope` on the request overrides
   SCOPE-DEFAULT; otherwise ORIGIN defaults to :initiator and a hub/extension
   request to :session."
  [request scope-default origin]
  (let [scope (or (:scope request) scope-default)]
    (when (and (some? scope)
               (not (contains? protocol/interaction-scopes scope)))
      (throw (ex-info ":scope must be :session or :initiator"
                      {:type :kmet.app/invalid-interaction
                       :scope scope})))
    (cond
      (protocol/interaction-secret? request) :initiator
      scope scope
      origin :initiator
      :else :session)))

(defn- prepare-interaction!
  "Validate REQUEST into `[request-id kind record scope origin]` for delivery.
   SCOPE-DEFAULT is the flow or request-opts default, ORIGIN the originating
   subscriber id. A record that named `:scope` echoes its resolved scope."
  [request scope-default origin]
  (let [[request-id kind record] (interaction-request! request)
        scope (effective-interaction-scope request scope-default origin)
        record (cond-> record
                 (contains? request :scope) (assoc :scope scope))]
    [request-id kind record scope (when (= :initiator scope) origin)]))

(def default-interaction-timeout-ms
  "How long a hub flow step waits for an answer when its descriptor names no
   deadline and the flow has no shorter remaining lifetime."
  300000)

(defn cancel-flow!
  "Cancel FLOW-ID in ENTRY with REASON, publishing a `:request-resolved` for
   its pending step and releasing that step's waiting caller. The flow record
   is removed and its own cancel signal set before the pending promise is
   delivered. Returns true when this call cancelled an active flow."
  [entry flow-id reason max-records]
  (let [reason (or reason :cancelled)]
    (locked (:lock entry)
            (fn []
              (let [[old _] (swap-vals! (:flows entry) dissoc flow-id)]
                (when-let [flow (get old flow-id)]
                  (reset! (:reason flow) reason)
                  (reset! (:signal flow) true)
                  (when-let [request-id @(:current flow)]
                    (resolve-pending!
                     entry request-id
                     (constantly cancelled-interaction-answer)
                     reason max-records))
                  true))))))

(defn cancel-flows!
  "Cancel every active flow in ENTRY whose origin matches ORIGIN (or every
   flow when ORIGIN is nil). Returns the cancelled flow ids."
  [entry reason max-records origin]
  (let [ids (->> @(:flows entry)
                 (keep (fn [[id flow]]
                         (when (or (nil? origin)
                                   (= origin (:origin flow)))
                           id)))
                 vec)]
    (doseq [id ids]
      (cancel-flow! entry id reason max-records))
    ids))

(defn- finish-flow!
  "Remove FLOW-ID after its worker exits, closing a step left pending by an
   exceptional exit so no subscriber sees an unanswerable question."
  [entry flow-id max-records]
  (locked (:lock entry)
          (fn []
            (when-let [flow (get @(:flows entry) flow-id)]
              (if @(:current flow)
                (cancel-flow! entry flow-id :cancelled max-records)
                (swap! (:flows entry) dissoc flow-id))))))

(defn- flow-result
  "The result map for a validated step ANSWER, its protocol VALUE and REASON.
   The two-argument arity is the cancelled-answer result."
  ([request-id record reason]
   (flow-result request-id record cancelled-interaction-answer reason))
  ([request-id record answer reason]
   {:request-id request-id
    :answer answer
    :value (protocol/ui-request-answer answer record)
    :reason reason}))

(defn- submit-flow-step!
  "Register a one-shot pending interaction for FLOW under REQUEST-ID with
   delivery SCOPE and ORIGIN. Returns nil when the question was installed and
   ANSWER will settle it, or a closed cancellation result when the flow cannot
   accept the step."
  [entry flow request-id kind record answer deadline max-records max-pending
   scope origin]
  (let [flow-id (:id flow)]
    (locked (:lock entry)
            (fn []
              (let [active (identical? flow (get @(:flows entry) flow-id))
                    flow-reason (or @(:reason flow) :cancelled)]
                (cond
                  (or (not active) @(:signal flow))
                  (flow-result request-id record flow-reason)

                  (some? @(:current flow))
                  (throw (ex-info
                          "a flow step is already waiting for an answer"
                          {:type :kmet.app/flow-step-busy
                           :flow-id flow-id}))

                  (>= (concurrent/monotonic-ms) deadline)
                  (do (cancel-flow! entry flow-id :timeout max-records)
                      (flow-result request-id record :timeout))

                  :else
                  (let [status (publish-pending! entry request-id
                                                 {:answer answer
                                                  :ui? true
                                                  :kind kind
                                                  :flow-id flow-id
                                                  :scope scope
                                                  :origin origin}
                                                 record max-records max-pending)]
                    (case status
                      :published
                      (do (reset! (:current flow) request-id)
                          nil)

                      :pending-limit
                      (throw (ex-info "too many pending interactions"
                                      {:type :kmet.app/pending-limit
                                       :flow-id flow-id}))

                      :duplicate
                      (throw (ex-info "duplicate pending interaction id"
                                      {:type :kmet.app/flow-step-busy
                                       :flow-id flow-id}))

                      (do (cancel-flow! entry flow-id :detached max-records)
                          (flow-result request-id record :detached))))))))))

(defn- cancel-pending-step!
  "Cancel FLOW's pending step with REASON; if the flow is already gone, still
   release the worker parked on ANSWER."
  [entry flow-id reason max-records answer]
  (when-not (cancel-flow! entry flow-id reason max-records)
    (deliver answer cancelled-interaction-answer)))

(defn- await-flow-step!
  "Wait for ANSWER to settle FLOW's published step, cancelling the flow on its
   cancel signal or its deadline. A programmatically dismissed step resolves
   the wait without cancelling the flow and returns :reason :dismissed."
  [entry flow request-id record answer deadline max-records]
  (let [flow-id (:id flow)]
    (loop []
      (cond
        (and @(:signal flow) (not (realized? answer)))
        (do (cancel-pending-step! entry flow-id
                                  (or @(:reason flow) :cancelled)
                                  max-records answer)
            (recur))

        (realized? answer)
        (let [reply @answer
              dismissed? (and (map? reply) (true? (:dismissed reply)))]
          (when (and (not dismissed?) (map? reply)
                     (true? (:cancelled reply)))
            (cancel-flow! entry flow-id :cancelled max-records))
          (locked (:lock entry)
                  (fn []
                    (when (= request-id @(:current flow))
                      (reset! (:current flow) nil))
                    (flow-result request-id record reply
                                 (cond
                                   dismissed? :dismissed
                                   :else (or @(:reason flow) :answered))))))

        (>= (concurrent/monotonic-ms) deadline)
        (do (cancel-pending-step! entry flow-id :timeout
                                  max-records answer)
            (recur))

        :else
        (do
          (try (Thread/sleep 20)
               (catch InterruptedException _ nil))
          (recur))))))

(defn- dismiss-flow-step!
  "Close FLOW's pending step REQUEST-ID programmatically with REASON, emitting
   a :request-resolved in its delivery scope and resolving the waiting step
   without cancelling the flow. Returns true when this call closed it."
  [entry flow request-id reason max-records]
  (locked (:lock entry)
          (fn []
            (let [closed? (resolve-pending!
                           entry request-id
                           (constantly dismissed-interaction-answer)
                           (or reason :resolved)
                           max-records)]
              (when (and closed? (= request-id @(:current flow)))
                (reset! (:current flow) nil))
              closed?))))

(defn- open-flow-step!
  "Publish one one-shot interaction step in FLOW without waiting for its
   answer. Returns a handle map with `:closed? false`, `:request-id`, `:kind`,
   `:record`, `:answer` (the answer promise), `:await` (blocks and returns the
   flow result) and `:dismiss!` (closes the question programmatically), or a
   closed handle carrying the `:result` closed-flow outcome when the flow could
   not accept the step."
  [entry flow request {:keys [max-records max-pending timeout-ms]}]
  (let [request (if (map? request) (dissoc request :id) request)
        [request-id kind record scope origin]
        (prepare-interaction! request (:scope flow) (:origin flow))
        answer (promise)
        deadline (+ (concurrent/monotonic-ms)
                    (long (protocol/interaction-timeout-ms request timeout-ms)))
        closed (submit-flow-step! entry flow request-id kind record answer
                                  deadline max-records max-pending scope origin)]
    (if closed
      {:closed? true :result closed}
      {:closed? false
       :request-id request-id
       :kind kind
       :record record
       :answer answer
       :await (fn []
                (await-flow-step! entry flow request-id record answer deadline
                                  max-records))
       :dismiss! (fn [& [dismiss-reason]]
                   (dismiss-flow-step!
                    entry flow request-id (or dismiss-reason :resolved)
                    max-records))})))

(defn- flow-step!
  "One one-shot interaction step in FLOW: validate REQUEST, mint a fresh
   request id, publish its `:ui-request` record under the step's effective
   delivery scope, and wait for the current answer map. Returns
   `{:request-id :answer :value :reason}`, where REASON is `:answered`,
   `:cancelled`, `:timeout`, `:detached` or `:dismissed`. Timeout,
   cancellation, a dropped subscriber and flow cleanup all close the pending
   question and leave the flow cancelled so stale or out-of-order answers
   cannot advance it."
  [entry flow request opts]
  (let [step (open-flow-step! entry flow request opts)]
    (if (:closed? step)
      (:result step)
      ((:await step)))))

(defn launch-flow!
  "Run the multi-step flow RUN on a hub worker task, bound to ENTRY's session
   context. Returns the flow id. RUN receives the flow context: `:id`,
   `:session`, `:origin`, `:signal` (the per-flow cancel atom), `:reason`
   (atom), `:ask!` (blocking one-shot step), `:open!` (publish a one-shot step
   and return a handle whose `:await` waits for its answer and `:dismiss!`
   closes it programmatically), `:emit-ui!` (emit an initiator-scoped UI
   record) and `:cancel!`. The flow is cleaned up when RUN
   exits and cancelled on timeout, origin disconnect, session move or entry
   dispose."
  [entry opts run {:keys [with-context max-records max-pending
                          interaction-timeout-ms]}]
  (when-not (fn? run)
    (throw (ex-info "a flow needs a run function"
                    {:type :kmet.app/invalid-flow})))
  (let [flow-id (str "flow-" (random-uuid))
        signal (atom false)
        reason (atom nil)
        current (atom nil)
        origin (:origin opts)
        scope (effective-interaction-scope {} (:scope opts) origin)
        step-opts {:max-records max-records
                   :max-pending max-pending
                   :timeout-ms interaction-timeout-ms}
        flow (cond-> {:id flow-id
                      :session (:id entry)
                      :origin origin
                      :scope scope
                      :signal signal
                      :reason reason
                      :current current
                      :started-at (concurrent/monotonic-ms)}
               (:kind opts) (assoc :kind (:kind opts)))
        flow-ctx (assoc (select-keys flow [:id :session :origin :scope
                                           :signal :reason])
                        :ask! (fn [request]
                                (flow-step! entry flow request step-opts))
                        :open! (fn [request]
                                 (open-flow-step! entry flow request step-opts))
                        :emit-ui! (fn [record]
                                    (emit! entry record origin max-records))
                        :cancel! (fn [& [cancel-reason]]
                                   (cancel-flow! entry flow-id
                                                 (or cancel-reason :cancelled)
                                                 max-records)))]
    (locked (:lock entry)
            (fn [] (swap! (:flows entry) assoc flow-id flow)))
    (concurrent/spawn
     (fn []
       (try
         (when-not @signal
           (with-context entry (fn [] (run flow-ctx))))
         (catch Throwable t
           (debug/log "session registry: interaction flow failed: " t))
         (finally
           (finish-flow! entry flow-id max-records)))))
    flow-id))

(defn flow-summaries
  "Active flows in ENTRY as plain EDN maps for command-context inspection."
  [entry]
  (->> @(:flows entry)
       vals
       (sort-by :started-at)
       (mapv (fn [flow]
               (cond-> (select-keys flow [:id :session :origin :scope
                                          :started-at])
                 (:kind flow) (assoc :kind (:kind flow)))))))

(defn request-pending!
  "Publish a client-originated interaction REQUEST on ENTRY and return its
   answer promise when delivered, else nil. OPTS may carry `:origin` (the
   originating connection id) and `:scope`. A request with an origin defaults
   to `:initiator`; a hub/extension request without one defaults to `:session`.
   A secret descriptor always forces `:initiator`."
  [entry request opts max-records max-pending]
  (let [[request-id kind record scope origin]
        (prepare-interaction! request (:scope opts) (:origin opts))
        answer (promise)
        status (publish-pending! entry request-id
                                 {:answer answer :ui? true :kind kind
                                  :scope scope :origin origin}
                                 record max-records max-pending)]
    (when (= :published status)
      answer)))

(defn respond-request!
  "Resolve pending request ID in session SESSION-ID with RECORD's answer map
   from ORIGIN (the answering connection id). An initiator-scoped request only
   accepts answers from its originating connection; a session-scoped request
   accepts the first answer from any connection. Returns true when this call
   resolved it."
  [entries session-id record origin max-records]
  (let [entry (get @entries session-id)
        id (:id record)
        answer (protocol/respond-answer record)
        verdict (if (map? answer)
                  (select-keys answer [:decision :reason :scope])
                  answer)
        cause (:cause record)
        reason (cond
                 (#{:answered :cancelled :timeout :detached} cause) cause
                 (and (map? answer) (true? (:cancelled answer))) :cancelled
                 (true? (:cancelled record)) :cancelled
                 :else :answered)]
    (boolean
     (when (and entry (some? id))
       (locked (:lock entry)
               (fn []
                 (when-let [pending (get @(:pending entry) id)]
                   (when (and (or (nil? (:origin pending))
                                  (= origin (:origin pending)))
                              (or (nil? (:flow-id pending))
                                  (contains? @(:flows entry)
                                             (:flow-id pending))))
                     (when (:ui? pending)
                       (when-let [error
                                  (protocol/interaction-answer-error
                                   {:kind (:kind pending)}
                                   answer)]
                         (throw (ex-info
                                 error
                                 {:type :kmet.app/invalid-answer
                                  :error error
                                  :id id}))))
                     (resolve-pending!
                      entry id
                      (fn [pending]
                        (if (:ui? pending)
                          answer
                          verdict))
                      reason max-records)))))))))
