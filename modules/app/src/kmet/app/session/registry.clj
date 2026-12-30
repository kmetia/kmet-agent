(ns kmet.app.session.registry
  "The session-keyed runtime: sessions own their live agents, their event
   stream and their approval questions.

   A session entry is created from the `:sessions` log or loaded from a stored
   file. It has no agent until the first send, submit or steer asks for one;
   `attach` only subscribes and replays. Detaching drops the subscription and
   leaves the run alone; reaping disposes an idle, unattached agent and keeps
   the session log.

   Every session-stream record is stamped with the session's id and its next
   `:seq` (`kmet.app.protocol/stamp`), kept in a bounded replay ring, and fanned
   out to the session's subscribers. Command responses are not stream records:
   they name the session but are never replayed. One session's stream,
   subscribers and agent lifecycle are serialized by its own lock, so attach
   replay cannot interleave with a live publish and a reaper cannot dispose an
   agent a send is starting.

   Approvals and extension UI requests are per session. A question is a
   stamped stream record in the replay ring, delivered by scope: `:session`
   broadcasts to every subscriber (first answer wins, late attach replays
   pending questions even if the ring evicted them), while `:initiator`
   delivers only to the originating connection (only it replays and answers,
   and its detach or a session move cancels). A secret descriptor forces
   `:initiator`. A resolved question publishes `:request-resolved` in the same
   scope. A late attach also receives a `:ui-state` snapshot of stateful
   extension output (statuses, widgets, title). With no permitted subscriber
   the answer is the default deny (approvals) or no listener (UI requests) and
   the pending question is dismissed. That is the routing rule the socket
   transport and the in-process client share."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [kmet.app.agents :as agent-registry]
            [kmet.app.commands :as commands]
            [kmet.app.commands.builtins :as builtins]
            [kmet.app.config :as cfg]
            [kmet.app.debug :as debug]
            [kmet.app.events :as events]
            [kmet.app.extensions.core :as extensions]
            [kmet.app.front-end :as front-end]
            [kmet.app.permissions :as permissions]
            [kmet.app.root :as root]
            [kmet.net.http :as net-http]
            [kmet.app.presets :as presets]
            [kmet.app.protocol :as protocol]
            [kmet.app.session.core :as session]
            [kmet.app.session.export :as session-export]
            [kmet.app.session.listing :as listing]
            [kmet.app.session.resume :as session-resume]
            [kmet.app.session.lifecycle :as lifecycle]
            [kmet.app.session.submission :as submission]
            [kmet.app.session.tree :as session-tree]
            [kmet.app.session.runtime :as runtime]
            [kmet.app.session.views :as views]
            [kmet.app.session.world :as world]
            [kmet.app.tools.bash :as bash-tool]
            [kmet.app.tools.bash-executor :as bash-exec]
            [kmet.app.tools.util :as tools-util]
            [kmet.app.ui-port :as ui-port]
            [kmet.ai.models :as models]
            [kmet.app.wire :as wire]
            [kmet.host.concurrent :as concurrent]
            [kmet.srce.core :as srce])
  (:import [java.util.concurrent.locks ReentrantLock]))

(def ^:private cancelled-interaction-answer
  "The answer map for a cancelled or dismissed UI interaction."
  {:cancelled true :value nil})

(def ^:private dismissed-interaction-answer
  "The internal answer map for a flow step closed programmatically. It must
   not look like a client cancellation, which cancels the whole flow."
  {:cancelled false :value nil :dismissed true})

(def default-max-records
  "How many session-stream records one session keeps for replay. A reconnect
   older than the ring is told it was truncated and can read the durable log
   instead; an unbounded ring would make a long-lived server's memory grow with
   every turn."
  1024)

(def ^:private interactive-bash-timeout-s
  "The interactive `!`/`!!` command timeout in seconds (pi's TUI shell command
   timeout)."
  300)

(def ^:private bash-settle-ms
  "How long a session move waits for a cancelled interactive bash command to
   record its result before dropping the late result."
  1000)

(defn- bash-failure-result
  "The result map for a bash worker that threw before producing one."
  [t]
  {:output (or (ex-message t) (str t))
   :exit-code nil
   :cancelled false
   :truncated false
   :truncation nil
   :full-output-path nil
   :failed true})

(defn- bash-session-env
  "The KMET_* session env HANDLE runs with, when it has an agent state."
  [handle sess]
  (let [ag (runtime/agent-state handle)]
    (bash-tool/session-env
     {:session sess
      :provider (when ag (runtime/provider handle))
      :model (when ag (runtime/model handle))
      :thinking-level (when ag (runtime/thinking-level handle))})))

(defn- now-ms []
  (concurrent/monotonic-ms))

(defn- locked
  "Run F under ENTRY's lock. One session's stream, subscribers, pending
   questions and agent lifecycle are one ordered state: attach/replay and a
   live publish cannot interleave, and a reaper cannot dispose an agent a send
   is just starting."
  [lock f]
  (.lock lock)
  (try (f) (finally (.unlock lock))))

(defn- empty-output
  "The starting stateful extension UI state of a session: keyed status and
   widget records and the terminal title."
  []
  {:statuses {} :widgets {} :title nil})

(defn- apply-output
  "Apply a `:ui!` record's stateful method to OUTPUT: `:set-status` and
   `:set-widget` keyed last-write-wins (nil clears the key), `:set-title` sets
   the title. Transient methods (notify, chat-info, editor text) change no
   state."
  [output record]
  (case (:method record)
    :set-status
    (let [k (:status-key record)
          text (:status-text record)]
      (if (nil? text)
        (update output :statuses dissoc k)
        (assoc-in output [:statuses k] text)))

    :set-widget
    (let [k (:widget-key record)
          lines (:widget-lines record)]
      (if (nil? lines)
        (update output :widgets dissoc k)
        (assoc-in output [:widgets k]
                  (cond-> {:lines lines}
                    (:widget-placement record)
                    (assoc :placement (:widget-placement record))))))

    :set-title
    (assoc output :title (:title record))

    output))

(defn- output-snapshot
  "The attach-time `:ui-state` record for OUTPUT, or nil when no stateful
   output is set."
  [output session-id]
  (when (or (seq (:statuses output))
            (seq (:widgets output))
            (some? (:title output)))
    (protocol/with-session
      (assoc output :type :ui-state)
      session-id)))

(def ^:private wire-ui-capabilities
  "Extension UI capabilities whose hub provider implementation stays authoritative
   over an in-process terminal's local map: output records cross the session
   stream, and dialogs use the hub's request/respond path."
  (conj ui-port/output-capabilities :request))

(defn- session-front-end
  "The front-end surface a hub session's extension calls read: the composition's
   :ui provider port (the hub provider routes records to the session's stream),
   its extension mode and whether a UI port exists. LOCAL-UI, an in-process
   terminal's local capability map, adds front-end-only capabilities (custom
   components, editor access, shortcuts) while the provider's wire output and
   dialog request path stay authoritative. Built per call so a composition
   with no UI provider still answers the headless defaults."
  [scope local-ui]
  (let [provider (when (srce/ctx? scope) (srce/get scope :ui))
        port (or (:port provider) {})
        ui (if local-ui
             (merge port local-ui (select-keys port wire-ui-capabilities))
             port)]
    (front-end/surface
     (cond-> {:mode (or (:extension-mode provider) :rpc)
              :has-ui (boolean (or (:port provider) local-ui))
              :ui ui}
       local-ui (merge (select-keys local-ui [:context-sink :entry-sink]))))))

(defn- entry-for
  "A fresh session entry. `:seqs` feeds `protocol/stamp`; `:pending` holds
   the approval questions and extension UI requests the session's subscribers
   may answer; `:flows` owns multi-step interaction flows and their cancel
   signals; `:bash` owns the one active interactive `!`/`!!` command;
   `:ui-state` is the last stateful output (statuses, widgets,
   title) a late subscriber receives as a snapshot. `:ops` serializes agent
   operations, moves included, without holding the entry lock that event
   publishing, cancellation and replay need."
  [sess create-opts]
  {:id (:id sess)
   :session sess
   :session-file (:file sess)
   :create-opts create-opts
   :handle (atom nil)
   :listener (atom nil)
   :world-cache (atom nil)
   :config-cache (atom nil)
   :lock (ReentrantLock.)
   :ops (ReentrantLock.)
   :subscribers (atom {})
   :seqs (atom {})
   :records (atom [])
   :pending (atom {})
   :flows (atom {})
   :bash (atom nil)
   :ui-state (atom (empty-output))
   :last-active (atom (now-ms))})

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

(defn- subscriber-id!
  [subscriber]
  (or (:id subscriber)
      (throw (ex-info "a session subscriber needs an :id"
                      {:type :kmet.app/bad-session-subscriber}))))

(defn- broadcast!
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

(defn- emit!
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

(defn- signal-bash-cancel!
  "Request cancellation of bash JOB on ENTRY and publish one :bash-cancel
   record. Must be called with ENTRY's lock held. Returns true only when this
   call published the cancellation."
  [entry job max-records]
  (when-not @(:abandoned? job)
    (reset! (:signal job) true)
    (when (compare-and-set! (:cancel-announced? job) false true)
      (emit! entry {:type :bash-cancel :bash-id (:id job)} max-records)
      true)))

(defn- publish!
  "Stamp EVENT as this session's next stream record, keep it for replay and
   send it to every subscriber."
  [entry event max-records]
  (emit! entry (wire/wire-event event) max-records))

(defn- publish-pending!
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

(defn- resolve-pending!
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

(defn- delivery-visible?
  "Whether a delivery ORIGIN is visible to SUBSCRIBER-ID: nil means broadcast,
   otherwise only the named subscriber receives the record."
  [origin subscriber-id]
  (or (nil? origin) (= origin subscriber-id)))

(defn- pending-records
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

(defn- deny-pending!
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

(defn- cancel-pending-by-origin!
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

(defn- entry-by-ctx
  [entries ctx]
  (some (fn [[_ entry]]
          (when-let [handle @(:handle entry)]
            (when (srce/inside? ctx (:ctx handle))
              entry)))
        @entries))

(defn- create-entry!
  [entries session create-opts]
  (let [entry (entry-for session create-opts)]
    (swap! entries (fn [m]
                     (if (contains? m (:id entry))
                       m
                       (assoc m (:id entry) entry))))
    (get @entries (:id session))))

(defn- find-entry
  [entries id]
  (or (get @entries id)
      (throw (ex-info (str "unknown session: " (pr-str id))
                      {:type :kmet.app/unknown-session :session id}))))

(defn- entry-file
  "The stored file for ENTRY, even after its live session value was released."
  [entry]
  (or (:session-file entry)
      (some-> (:session entry) :file)))

(defn- unknown-session!
  [id]
  (throw (ex-info (str "unknown session: " (pr-str id))
                  {:type :kmet.app/unknown-session :session id})))

(defn- session-of!
  "ENTRY's session, reloading a persisted one that was released from memory.
   The reload is serialized by the entry's lock and tracks the session in the
   log index again."
  [entries sessions entry]
  (or (:session entry)
      (locked (:lock entry)
              (fn []
                (let [id (:id entry)]
                  (or (:session (get @entries id))
                      (let [file (entry-file entry)
                            _ (when-not file (unknown-session! id))
                            sess (or ((:get sessions) id)
                                     ((:load sessions) file))]
                        (when-not sess (unknown-session! id))
                        (swap! entries
                               (fn [m]
                                 (if-let [e (get m id)]
                                   (assoc m id
                                          (if (:session e)
                                            e
                                            (assoc e
                                                   :session sess
                                                   :session-file (or (:file sess) file))))
                                   m)))
                        (or (:session (get @entries id)) sess))))))))

(defn- canonical-file
  [path]
  (try (str (fs/canonicalize path))
       (catch Throwable _ (str path))))

(defn- entry-by-file
  "The registry entry whose session file is PATH, or nil. A deleted or
   not-yet-created file still compares by its literal path."
  [entries path]
  (let [path (canonical-file path)]
    (some (fn [[_ entry]]
            (when (= path (canonical-file (entry-file entry)))
              entry))
          @entries)))

(defn- session-path!
  "PATH canonical when it is an existing `.ednl` file under BASE-DIR; throws a
   typed error otherwise. The socket server passes its own session root, never
   a client-supplied one."
  [path base-dir]
  (let [raw-path path
        path (try (some-> path fs/canonicalize str) (catch Throwable _ nil))
        root (try (some-> base-dir fs/canonicalize str) (catch Throwable _ nil))]
    (when-not (and path root
                   (str/ends-with? path ".ednl")
                   (fs/regular-file? path)
                   (fs/starts-with? (fs/path path) (fs/path root)))
      (throw (ex-info (str "a session path must be an .ednl file under the session root: "
                           (pr-str raw-path))
                      {:type :kmet.app/outside-session-root
                       :path raw-path
                       :base-dir base-dir})))
    path))

(defn- extension-summary
  "One loaded extension as EDN for the loaded-resources panel: identity,
   path and lifecycle state; a failure carries its message, not the throwable."
  [ext]
  (cond-> (select-keys ext [:name :path :kind :fiber-state :waiting-for])
    (:error ext) (assoc :error (some-> (:error ext) ex-message))))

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

(defn- cancel-flow!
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

(defn- cancel-flows!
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

(defn- launch-flow!
  "Run the multi-step flow RUN on a hub worker task, bound to ENTRY's session
   context. Returns the flow id. RUN receives the flow context: `:id`,
   `:session`, `:origin`, `:signal` (the per-flow cancel atom), `:reason`
   (atom), `:ask!` (blocking one-shot step), `:open!` (publish a one-shot step
   and return a handle whose `:await` waits for its answer and `:dismiss!`
   closes it programmatically) and `:cancel!`. The flow is cleaned up when RUN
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

(defn- flow-summaries
  "Active flows in ENTRY as plain EDN maps for command-context inspection."
  [entry]
  (->> @(:flows entry)
       vals
       (sort-by :started-at)
       (mapv (fn [flow]
               (cond-> (select-keys flow [:id :session :origin :scope
                                          :started-at])
                 (:kind flow) (assoc :kind (:kind flow)))))))

(defn- request-pending!
  "Publish a client-originated interaction REQUEST on session ID and return
   its answer promise when delivered, else nil. OPTS may carry `:origin` (the
   originating connection id) and `:scope`. A request with an origin defaults
   to `:initiator`; a hub/extension request without one defaults to `:session`.
   A secret descriptor always forces `:initiator`."
  [entries id request opts max-records max-pending]
  (let [entry (find-entry entries id)
        [request-id kind record scope origin]
        (prepare-interaction! request (:scope opts) (:origin opts))
        answer (promise)
        status (publish-pending! entry request-id
                                 {:answer answer :ui? true :kind kind
                                  :scope scope :origin origin}
                                 record max-records max-pending)]
    (when (= :published status)
      answer)))

(defn- respond-request!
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

(defn service
  "The `:sessionRegistry` value serving SCOPE over the `:agents` registry and
   the `:sessions` log. OPTS may carry `:max-records` (the replay ring size)
   `:interaction-timeout-ms` (the default flow-step deadline) and
   `:projections` (the derived-state cache to forget on delete/rekey)."
  ([scope agents sessions] (service scope agents sessions {}))
  ([scope agents sessions {:keys [max-records max-pending projections
                                  interaction-timeout-ms]
                           :or {max-records default-max-records
                                max-pending protocol/max-pending-requests
                                interaction-timeout-ms
                                default-interaction-timeout-ms}}]
   (when-not (and (fn? (:create! agents)) (fn? (:dispose! agents)))
     (throw (ex-info "a session registry needs the :agents service"
                     {:type :kmet.app/incomplete-service :missing :agents})))
   (when-not (and (fn? (:create! sessions)) (fn? (:load sessions)))
     (throw (ex-info "a session registry needs the :sessions service"
                     {:type :kmet.app/incomplete-service :missing :sessions})))
   (let [entries (atom {})
         rekey-lock (Object.)
         forget-projection! (fn [session]
                              (when-let [forget (:forget! projections)]
                                (try (forget session)
                                     (catch Throwable t
                                       (debug/log "session registry: projection forget failed: " t)))))
         local-ui (atom nil)
         front-end-for (fn [] (session-front-end scope @local-ui))
         entry-context (fn [entry]
                         (let [sess (fn [] (or (some-> @(:handle entry)
                                                       runtime/session)
                                               (session-of! entries sessions entry)))
                               surface (fn [] (or (some-> @(:handle entry)
                                                          front-end/read-surface)
                                                  (front-end-for)))]
                           (if-let [handle @(:handle entry)]
                             (assoc (runtime/extension-agent-context handle)
                                    :front-end (or (front-end/read-surface handle)
                                                   (front-end-for)))
                             {:session sess
                              :runtime {}
                              :context (fn []
                                         (let [cwd (some-> (sess)
                                                           session/session-cwd)]
                                           (cond-> {} cwd (assoc :cwd cwd))))
                              :front-end (surface)})))
         with-context (fn [entry f]
                        (extensions/call-in-context (entry-context entry) f))
         start-hub-flow! (fn [entry origin opts run]
                           (launch-flow! entry
                                         (cond-> opts
                                           (nil? (:origin opts))
                                           (assoc :origin origin))
                                         run
                                         {:with-context with-context
                                          :max-records max-records
                                          :max-pending max-pending
                                          :interaction-timeout-ms
                                          interaction-timeout-ms}))
         interaction-helper (fn [entry origin]
                              {:session (:id entry)
                               :origin origin
                               :start! (fn
                                         ([run]
                                          (start-hub-flow! entry origin {} run))
                                         ([opts run]
                                          (start-hub-flow! entry origin opts run)))
                               :cancel! (fn [flow-id & [reason]]
                                          (cancel-flow! entry flow-id
                                                        (or reason :cancelled)
                                                        max-records))
                               :cancel-all! (fn [& [reason]]
                                              (cancel-flows! entry
                                                             (or reason :cancelled)
                                                             max-records nil))
                               :flows (fn [] (flow-summaries entry))})
         event-ctx (fn [entry]
                     (or (some-> @(:handle entry) :ctx) scope))
         session-event! (fn [entry type event after]
                          (with-context
                            entry
                            (fn []
                              (let [ctx (event-ctx entry)
                                    result (events/emit! ctx (assoc event :type type))]
                                (when after (after ctx))
                                result))))
         emit-session-event! (fn [entry event]
                               (if-let [handle @(:handle entry)]
                                 (runtime/emit-event! handle event)
                                 (do
                                   (session-event! entry (:type event) event nil)
                                   (publish! entry event max-records))))
         emit-state-change! (fn [entry field]
                              (emit-session-event!
                               entry
                               {:type :session-state-changed :field field}))
         discover-resources! (fn [ctx reason]
                               (try (extensions/discover-resources! ctx reason)
                                    (catch Throwable t
                                      (debug/log
                                       "session-start: resource discovery failed: "
                                       t))))
         add-entry (fn [session create-opts]
                     (locking rekey-lock
                       (create-entry! entries session create-opts)))
         listen! (fn [entry handle]
                   (events/on-every (:ctx handle)
                                    (fn [event] (publish! entry event max-records))))
         stop-listener! (fn [entry]
                          (when-let [dispose @(:listener entry)]
                            (reset! (:listener entry) nil)
                            (try (dispose)
                                 (catch Throwable t
                                   (debug/log "session registry: listener dispose failed: " t)))))
         detach-handle! (fn [entry]
                          (when-let [handle @(:handle entry)]
                            (stop-listener! entry)
                            (reset! (:handle entry) nil)
                            handle))
         rewire-listener! (fn [entry]
                            (stop-listener! entry)
                            (when-let [handle @(:handle entry)]
                              (reset! (:listener entry) (listen! entry handle))))
         ensure-agent! (fn ensure-agent!
                         [entry]
                         (or @(:handle entry)
                             (locked (:lock entry)
                                     (fn []
                                       (or @(:handle entry)
                                           (let [entry-opts (:create-opts entry)
                                                 sess (session-of! entries sessions entry)
                                                 cwd (or (session/session-cwd sess)
                                                         (str (fs/cwd)))
                                                 config (world/config-for cwd entry-opts)
                                                 opts (cond-> (-> entry-opts
                                                                  (dissoc :resume :cwd :session)
                                                                  (assoc :session sess
                                                                         :config config))
                                                        (:presets entry-opts)
                                                        (assoc :setup (presets/setup (:presets entry-opts))))
                                                 handle ((:create! agents) scope opts)]
                                             (front-end/publish! handle (front-end-for))
                                             (reset! (:handle entry) handle)
                                             (reset! (:listener entry)
                                                     (listen! entry handle))
                                             handle))))))
         dispose-handle! (fn [handle]
                           (try ((:dispose! agents) handle)
                                (catch Throwable t
                                  (srce/log! scope :error
                                             "session agent teardown failed" t))))
         release-session! (fn [entry]
                            (when-let [sess (:session entry)]
                              (let [file (or (:file sess) (:session-file entry))]
                                (when (and file
                                           (fs/exists? file)
                                           (empty? @(:subscribers entry))
                                           (nil? @(:handle entry)))
                                  (let [released? (atom false)]
                                    (swap! entries
                                           (fn [m]
                                             (if-let [e (get m (:id entry))]
                                               (if (identical? (:session e) sess)
                                                 (do (reset! released? true)
                                                     (assoc m (:id entry)
                                                            (-> e
                                                                (assoc :session nil
                                                                       :session-file file
                                                                       :records (atom [])
                                                                       :seqs (atom {})
                                                                       :listener nil
                                                                       :pending (atom {})
                                                                       :flows (atom {})
                                                                       :bash (atom nil)
                                                                       :ui-state (atom (empty-output))))))
                                                 m)
                                               m)))
                                    (when @released?
                                      (forget-projection! sess)
                                      (when-let [forget (:forget! sessions)]
                                        (forget sess))))))))
         dispose-entry! (fn [entry]
                          (locked (:lock entry)
                                  (fn []
                                    (when-let [job @(:bash entry)]
                                      (reset! (:abandoned? job) true)
                                      (reset! (:signal job) true)
                                      (reset! (:bash entry) nil))
                                    (when-let [handle (detach-handle! entry)]
                                      (dispose-handle! handle))
                                    (cancel-flows! entry :cancelled max-records nil)
                                    (deny-pending! entry max-records :cancelled)
                                    (release-session! entry))))
         ;; Control ops skip the per-session locks so cancellation and replies
         ;; are never parked behind a blocking move or summary; moves run under
         ;; :ops only, and ordinary ops hold both :ops and :lock.
         lock-free-ops #{:cancel! :abort-compaction! :clear-compaction-queue!
                         :clear-queues! :branch-summary! :when-idle}
         move-ops #{:new-session! :resume-session! :switch-session!
                    :import-session! :fork! :fork-from! :branch-session! :clone!}
         settle-bash! (fn [entry]
                        (when-let [job (locked (:lock entry)
                                               (fn []
                                                 (when-let [job @(:bash entry)]
                                                   (signal-bash-cancel! entry job max-records)
                                                   job)))]
                          (when (= ::timeout
                                   (deref (:done job) bash-settle-ms ::timeout))
                            (reset! (:abandoned? job) true)
                            (locked (:lock entry)
                                    (fn []
                                      (when (identical? job @(:bash entry))
                                        (reset! (:bash entry) nil)))))))
         state-change-fields
         {:set-config! :config
          :set-scoped-models! :scoped-models
          :set-run-options! :run-options
          :set-auto-compaction! :auto-compact
          :set-steering-mode! :steering-mode
          :set-follow-up-mode! :follow-up-mode
          :set-block-images! :block-images
          :set-http-idle-timeout-ms! :http-idle-timeout
          :set-http-total-timeout-ms! :http-total-timeout
          :refresh-loop-stages! :loop-stages
          :apply-run-tools! :active-tools
          :rebuild-system-prompt! :system-prompt
          :set-system-prompt! :system-prompt}
         dispatch-op (fn [op ensure?]
                       (fn [id & args]
                         (let [entry (find-entry entries id)
                               handle! (fn []
                                         (or @(:handle entry)
                                             (when ensure?
                                               (locked (:lock entry)
                                                       (fn []
                                                         (ensure-agent! entry))))))
                               run! (fn [handle]
                                      (when handle
                                        (when ensure?
                                          (reset! (:last-active entry) (now-ms)))
                                        (front-end/publish! handle (front-end-for))
                                        (with-context
                                          entry
                                          (fn [] (apply (get agents op) handle args)))))
                               result (cond
                                        (contains? lock-free-ops op)
                                        (run! (handle!))

                                        (contains? move-ops op)
                                        (locked (:ops entry)
                                                (fn []
                                                  (settle-bash! entry)
                                                  (run! (handle!))))

                                        :else
                                        (locked (:ops entry)
                                                (fn []
                                                  (locked (:lock entry)
                                                          (fn []
                                                            (run! (if ensure?
                                                                    (ensure-agent! entry)
                                                                    @(:handle entry))))))))]
                           (when-let [field (get state-change-fields op)]
                             (emit-state-change! entry field))
                           result)))
         entry-cwd (fn [entry]
                     (str (fs/absolutize
                           (or (session/session-cwd
                                (session-of! entries sessions entry))
                               (str (fs/cwd))))))
         entry-world (fn [entry]
                       (or (some-> @(:handle entry) runtime/session-world)
                           (let [sess (session-of! entries sessions entry)
                                 cwd (entry-cwd entry)
                                 key [(:id sess) (:file sess) cwd]
                                 cache (:world-cache entry)
                                 hit (when (and cache (= key (:key @cache)))
                                       (:world @cache))]
                             (or hit
                                 (let [derived (world/derive-for-ctx scope cwd {})]
                                   (when cache
                                     (reset! cache {:key key :world derived}))
                                   derived)))))
         entry-config (fn [entry]
                        (let [sess (session-of! entries sessions entry)
                              cwd (entry-cwd entry)
                              create-opts (:create-opts entry)
                              key [(:id sess) (:file sess) cwd (hash create-opts)]
                              cache (:config-cache entry)
                              hit (when (and cache (= key (:key @cache)))
                                    (:config @cache))]
                          (or hit
                              (let [derived (runtime/create-opts-config create-opts cwd)]
                                (when cache
                                  (reset! cache {:key key :config derived}))
                                derived))))
         snapshot (fn [entry]
                    (let [handle @(:handle entry)
                          status (when (and handle (:status agents))
                                   ((:status agents) handle))]
                      (views/state (views/session-info
                                    (session-of! entries sessions entry))
                                   handle
                                   (count @(:subscribers entry))
                                   status
                                   (:create-opts entry)
                                   (when-not handle (entry-config entry)))))
         ensured (fn [id]
                   (let [entry (find-entry entries id)]
                     (locked (:lock entry)
                             (fn []
                               (let [handle (ensure-agent! entry)]
                                 (reset! (:last-active entry) (now-ms))
                                 handle)))))
         abort-bash! (fn [id]
                       (let [entry (find-entry entries id)]
                         (locked (:lock entry)
                                 (fn []
                                   (boolean
                                    (when-let [job @(:bash entry)]
                                      (signal-bash-cancel! entry job max-records)))))))
         record-bash-result! (fn [entry job result]
                               (try
                                 (with-context
                                   entry
                                   (fn []
                                     ((:add-bash-result! (:handle job))
                                      (:command job) result
                                      (:exclude-from-context? job))))
                                 (catch Throwable t
                                   (debug/log
                                    "session registry: bash result record failed: "
                                    t))))
         finish-bash! (fn [entry job result]
                        (let [done (:done job)]
                          (try
                            (locked (:lock entry)
                                    (fn []
                                      (when-not @(:abandoned? job)
                                        (record-bash-result! entry job result)
                                        (emit! entry
                                               {:type :bash-end
                                                :bash-id (:id job)
                                                :command (:command job)
                                                :exclude-from-context? (:exclude-from-context? job)
                                                :result result}
                                               max-records))
                                      (when (identical? job @(:bash entry))
                                        (reset! (:bash entry) nil))))
                            (catch Throwable t
                              (debug/log "session registry: bash completion failed: " t))
                            (finally (deliver done true)))))
         start-bash! (fn [id command exclude-from-context?]
                       (let [entry (find-entry entries id)
                             exclude? (boolean exclude-from-context?)]
                         (when-not (and (string? command)
                                        (seq (str/trim command)))
                           (throw (ex-info "bash requires a non-empty :command"
                                           {:type :kmet.app/bad-bash-command
                                            :command command})))
                         (locked (:ops entry)
                                 (fn []
                                   (let [handle (ensure-agent! entry)
                                         sess (session-of! entries sessions entry)
                                         cwd (entry-cwd entry)
                                         shell (or (runtime/shell handle) {})
                                         env (bash-session-env handle sess)
                                         pending? (runtime/turn-running? handle)
                                         bash-id (str "bash-" (random-uuid))
                                         signal (atom false)
                                         job {:id bash-id
                                              :command command
                                              :exclude-from-context? exclude?
                                              :signal signal
                                              :cancel-announced? (atom false)
                                              :abandoned? (atom false)
                                              :done (promise)
                                              :handle handle}
                                         started? (locked (:lock entry)
                                                          (fn []
                                                            (when-not @(:bash entry)
                                                              (reset! (:bash entry) job)
                                                              (emit! entry
                                                                     {:type :bash-start
                                                                      :bash-id bash-id
                                                                      :command command
                                                                      :exclude-from-context? exclude?
                                                                      :pending? pending?
                                                                      :cwd cwd}
                                                                     max-records)
                                                              true)))
                                         worker (fn []
                                                  (try
                                                    (binding [bash-tool/*cancel-signal* signal
                                                              bash-tool/*shell* shell
                                                              bash-tool/*session-env-fn* (constantly env)
                                                              tools-util/*cwd* cwd]
                                                      (session-event! entry :user-bash
                                                                      {:type :user-bash
                                                                       :command command
                                                                       :exclude-from-context? exclude?
                                                                       :cwd cwd}
                                                                      nil))
                                                    (let [result (bash-exec/execute-bash
                                                                  {:command command
                                                                   :cwd cwd
                                                                   :env env
                                                                   :shell-path (:shell-path shell)
                                                                   :command-prefix (:command-prefix shell)
                                                                   :on-chunk (fn [chunk]
                                                                               (when-not @(:abandoned? job)
                                                                                 (emit! entry
                                                                                        {:type :bash-output
                                                                                         :bash-id bash-id
                                                                                         :chunk chunk}
                                                                                        max-records)))
                                                                   :signal signal
                                                                   :spawn-hook nil
                                                                   :timeout interactive-bash-timeout-s})]
                                                      (finish-bash! entry job result))
                                                    (catch Throwable t
                                                      (debug/log "session registry: interactive bash failed: " t)
                                                      (finish-bash! entry job (bash-failure-result t)))))]
                                     (if-not started?
                                       {:started false :reason :busy}
                                       (do
                                         (concurrent/spawn worker)
                                         {:started true :bash-id bash-id})))))))
         persistable-create-opts session/persistable-create-opts
         merge-create-opts (fn [session create-opts]
                             (merge (or (:create-opts (:header session)) {})
                                    create-opts))
         stamp-create-opts (fn [session create-opts]
                             (if-let [opts (and (nil? (:create-opts (:header session)))
                                                (persistable-create-opts create-opts))]
                               (update session :header assoc :create-opts opts)
                               session))
         ;; A rekey either updates the same entry, relocates it, or merges it
         ;; into an entry already registered under the target id. A merge keeps
         ;; the live side (the moving agent wins when both are live) and joins
         ;; both subscriber sets.
         same-id-rekey! (fn [old-id session]
                          (if-let [entry (get @entries old-id)]
                            (let [updated (stamp-create-opts session (:create-opts entry))]
                              (swap! entries update old-id assoc
                                     :session updated
                                     :session-file (or (:file updated)
                                                       (:session-file entry))))
                            (add-entry session {}))
                          old-id)
         moved-entry (fn [base new-id session subscribers]
                       (let [sess (stamp-create-opts session (:create-opts base))]
                         (cond-> (assoc base
                                        :id new-id
                                        :session sess
                                        :session-file (or (:file sess)
                                                          (:session-file base))
                                        :records (atom [])
                                        :seqs (atom {})
                                        :pending (atom {})
                                        :flows (atom {})
                                        :bash (atom nil)
                                        :ui-state (atom (empty-output)))
                           (some? subscribers)
                           (assoc :subscribers (atom subscribers)))))
         ;; a move replaces the stream; an attached client's cursor belongs
         ;; to the old one, so tell it to resync instead of mistaking the new
         ;; stream's first seq for a replay
         notify-stream-reset! (fn [entry]
                                (when-let [record (protocol/wire-record
                                                   (protocol/with-session
                                                     {:type :stream-gap
                                                      :reset? true}
                                                     (:id entry)))]
                                  (broadcast! entry record nil)))
         relocate-entry! (fn [entry old-id new-id session]
                           (locked (:lock entry)
                                   (fn []
                                     (cancel-flows! entry :detached max-records nil)
                                     (deny-pending! entry max-records :detached)
                                     (let [moved (moved-entry entry new-id session nil)]
                                       ;; the listener closes over its entry map;
                                       ;; rebuild it or events keep the old id
                                       ;; and replay ring
                                       (rewire-listener! moved)
                                       (swap! entries (fn [m]
                                                        (-> m
                                                            (dissoc old-id)
                                                            (assoc new-id moved))))
                                       (notify-stream-reset! moved)
                                       new-id))))
         merge-entry! (fn [entry target old-id new-id session]
                        ;; the caller holds rekey-lock; the target's agent is
                        ;; returned for disposal after that lock is released
                        (locked (:lock entry)
                                (fn []
                                  (cancel-flows! entry :detached max-records nil)
                                  (deny-pending! entry max-records :detached)
                                  (locked (:lock target)
                                          (fn []
                                            (cancel-flows! target :detached max-records nil)
                                            (deny-pending! target max-records :detached)
                                            (let [source-handle @(:handle entry)
                                                  target-handle @(:handle target)
                                                  base (if (and (nil? source-handle)
                                                                (some? target-handle))
                                                         target
                                                         entry)
                                                  target-to-dispose
                                                  (when (and source-handle
                                                             target-handle
                                                             (not (identical? source-handle
                                                                              target-handle)))
                                                    target-handle)
                                                  subscribers (merge @(:subscribers target)
                                                                     @(:subscribers entry))]
                                              (when target-to-dispose
                                                ;; detach the target under the
                                                ;; lock; its agent goes after
                                                ;; the rekey lock is free
                                                (detach-handle! target))
                                              (let [moved (moved-entry base new-id session
                                                                       subscribers)]
                                                (rewire-listener! moved)
                                                (swap! entries (fn [m]
                                                                 (-> m
                                                                     (dissoc old-id)
                                                                     (assoc new-id moved))))
                                                (notify-stream-reset! moved)
                                                [new-id target-to-dispose])))))))
         rekey-entry! (fn [old-id session]
                        (let [id (:id session)
                              old-session (some-> (get @entries old-id) :session)
                              [new-id target-to-dispose]
                              (locking rekey-lock
                                (let [entry (get @entries old-id)]
                                  (cond
                                    (= old-id id)
                                    [(same-id-rekey! old-id session) nil]
                                    entry
                                    (if-let [target (get @entries id)]
                                      (merge-entry! entry target old-id id session)
                                      [(relocate-entry! entry old-id id session) nil])
                                    :else
                                    (do (add-entry session {})
                                        [id nil]))))]
                          (when target-to-dispose
                            (dispose-handle! target-to-dispose))
                          (when (not= old-id new-id)
                            (forget-projection! {:id old-id})
                            (when-let [forget (:forget! sessions)]
                              (when old-session (forget old-session))))
                          new-id))
         setting-dispatch (assoc (into {}
                                       (map (fn [op] [op (dispatch-op op true)]))
                                       (concat agent-registry/setting-ops
                                               agent-registry/session-ops))
                                  ;; a resource refresh applies to a live agent; it
                                  ;; must not create an idle one
                                 :refresh-resources! (dispatch-op :refresh-resources! false))
         reload-session! (fn [id]
                           (let [entry (find-entry entries id)
                                 handle @(:handle entry)]
                             (when (and handle (runtime/turn-running? handle))
                               (throw (ex-info "Wait for the current response to finish before reloading."
                                               {:type :kmet.app/turn-running})))
                             (let [all (vec (vals @entries))
                                   emit-lifecycle!
                                   (fn [e type event after]
                                     (session-event! e type event after)
                                     (when-not @(:handle e)
                                       (publish! e event max-records)))]
                               ;; Every session hears the shutdown before the extension host
                               ;; is reloaded, then the start after its world and prompt are
                               ;; re-derived — attached clients refresh their cached state
                               ;; and extensions restore state on every session, not only
                               ;; the connection that asked.
                               (doseq [e all]
                                 (emit-lifecycle! e :session-shutdown
                                                  {:type :session-shutdown :reason :reload}
                                                  nil))
                               (doseq [e all]
                                 (some-> (:world-cache e) (reset! nil))
                                 (some-> (:config-cache e) (reset! nil)))
                               (let [result (lifecycle/reload-process!)]
                                 (doseq [e all]
                                   (let [h @(:handle e)]
                                     (when h
                                       (lifecycle/refresh-session-world!
                                        h (session-of! entries sessions e))
                                       (when-let [op (get agents :refresh-loop-stages!)]
                                         (op h)))
                                     (emit-lifecycle!
                                      e :session-start {:type :session-start :reason :reload}
                                      (fn [ctx] (discover-resources! ctx :reload)))))
                                 (let [sess (session-of! entries sessions entry)
                                       config (or (some-> handle runtime/config)
                                                  (entry-config entry))
                                       pending (lifecycle/pending-fibers scope)]
                                   (cond-> (assoc result
                                                  :config config
                                                  :session (views/session-info sess)
                                                  :restart-required (boolean (seq pending)))
                                     (seq pending) (assoc :pending pending)))))))
         models-changed! (fn []
                           (models/load-models-config! (cfg/get-agent-dir))
                           (doseq [[_ entry] @entries]
                             (emit-state-change! entry :models))
                           nil)
         resources-view! (fn [id]
                           (let [entry (find-entry entries id)]
                             (views/resources-view @(:handle entry)
                                                   (entry-world entry))))
         set-resource! (fn [id {:keys [kind name value] resource-scope :scope}]
                         (let [entry (find-entry entries id)
                               res (or (some-> @(:handle entry) runtime/resources)
                                       (:resources (entry-world entry))
                                       (srce/get scope :resources))]
                           (when-not res
                             (throw (ex-info "the composition mounted no :resources service"
                                             {:type :kmet.app/no-resources-service})))
                           (case resource-scope
                             :global ((:set-global! res) kind name value)
                             :project ((:set-project! res) kind name value)
                             (throw (ex-info (str "unknown resource scope: "
                                                  (pr-str resource-scope))
                                             {:type :kmet.app/bad-resource-scope
                                              :scope resource-scope})))
                           ;; Global selection changes affect every session;
                           ;; a project change affects sessions sharing this cwd.
                           ;; Live handles refresh and publish :resources-change;
                           ;; idle entries drop their cache and publish it directly.
                           (let [cwd (when (= :project resource-scope)
                                       (entry-cwd entry))]
                             (doseq [[_ e] @entries
                                     :when (or (= :global resource-scope)
                                               (= cwd (entry-cwd e)))]
                               (some-> (:world-cache e) (reset! nil))
                               (if-let [handle @(:handle e)]
                                 (runtime/refresh-resources! handle [kind])
                                 (emit-session-event!
                                  e {:type :resources-change :types [kind]}))))
                           [kind]))
         save-setting! (fn [path value]
                         (cfg/save-setting! path value)
                         (when (= path [:http-transport])
                           (net-http/set-transport!
                            (cfg/get-http-transport {:http-transport value})))
                         (doseq [[_ entry] @entries]
                           (some-> (:world-cache entry) (reset! nil))
                           (some-> (:config-cache entry) (reset! nil))
                           (when-let [handle @(:handle entry)]
                             (when (instance? clojure.lang.IAtom (:config handle))
                               (when-let [current (runtime/config handle)]
                                 (runtime/set-config! handle (assoc-in current path value)))))
                           (emit-state-change! entry :config))
                         path)
         set-active-tools! (fn [id names]
                             (let [entry (find-entry entries id)]
                               (runtime/set-active-tools! (ensured id) names)
                               (emit-state-change! entry :active-tools)
                               nil))
         plan-session-import! (fn [id path]
                                (let [entry (find-entry entries id)
                                      sess (session-of! entries sessions entry)
                                      dest-dir (or (some-> (:file sess) fs/parent str)
                                                   (let [config (or (some-> @(:handle entry)
                                                                            runtime/config)
                                                                    (entry-config entry))]
                                                     (runtime/ensure-cwd-session-dir
                                                      (cfg/get-session-dir config)
                                                      (entry-cwd entry))))
                                      plan (session/plan-session-import path dest-dir)]
                                  (-> plan
                                      (dissoc :header)
                                      (assoc :missing-cwd
                                             (views/missing-cwd (:header plan))))))
         render-html! (fn [id]
                        (let [entry (find-entry entries id)
                              sess (session-of! entries sessions entry)
                              handle @(:handle entry)]
                          (if handle
                            (runtime/render-html handle)
                            (session-export/render-html sess))))
         command-ops (assoc setting-dispatch
                            :set-active-tools set-active-tools!
                            :send! (dispatch-op :send! true)
                            :submit! (dispatch-op :submit! true))
         command-move! (fn [id op & args]
                         (let [result (apply (get setting-dispatch op) id args)]
                           (when-let [sess (when (map? result) (:session result))]
                             (rekey-entry! id sess))
                           result))
         execute-command! (fn execute-command! [id text frontend world opts]
                            (let [entry (find-entry entries id)
                                  parsed (commands/find-command-line text frontend)]
                              (when-not (and parsed
                                             (commands/hub-command? (:command parsed)))
                                (throw (ex-info (str "Unknown hub command: "
                                                     (pr-str text))
                                                {:type :kmet.app/unknown-command
                                                 :message text})))
                              (let [c (:command parsed)
                                    handle (if (and (:handler c)
                                                    (not= false
                                                          (:requires-agent? c)))
                                             (ensured id)
                                             @(:handle entry))
                                    port (:ui (front-end-for))
                                    session-fn (fn []
                                                 (or (some-> @(:handle entry)
                                                             runtime/session)
                                                     (session-of! entries sessions entry)))
                                    hub {:session session-fn
                                         :session-info (fn []
                                                         (views/session-info
                                                          (session-fn)))
                                         :config (fn []
                                                   (or (some-> @(:handle entry)
                                                               runtime/config)
                                                       (entry-config entry)))
                                         :save-setting! save-setting!
                                         :call (fn [op & args]
                                                 (apply (get command-ops op)
                                                        id args))
                                         :move! (fn [op & args]
                                                  (apply command-move! id op args))
                                         :plan-import (fn [path]
                                                        (plan-session-import! id path))
                                         :render-html! (fn [] (render-html! id))
                                         :resources-view (fn [] (resources-view! id))
                                         :execute! (fn [text frontend world origin]
                                                     (execute-command!
                                                      id text frontend world
                                                      {:origin origin}))
                                         :session-before-tree!
                                         (fn [event]
                                           (session-event!
                                            entry :session-before-tree event nil))
                                         :set-resource! (fn [spec]
                                                          (set-resource! id spec))}]
                                (with-context
                                  entry
                                  (fn []
                                    (submission/execute-hub-command!
                                     text
                                     {:runtime handle
                                      :ui (ui-port/command-ui port)
                                      :frontend (or frontend :interactive)
                                      :world world
                                      :interaction (interaction-helper
                                                    entry (:origin opts))
                                      :hub hub
                                      :reload! #(reload-session! id)
                                      :models-changed! models-changed!}))))))]
     (merge
      {:create! (fn [{:keys [dir cwd create-opts]}]
                  (let [session ((:create! sessions)
                                 {:dir dir :cwd cwd
                                  :create-opts (persistable-create-opts create-opts)})]
                    (add-entry session create-opts)
                    session))
       :load! (fn [path & [create-opts]]
                (let [session ((:load sessions) path)]
                  (add-entry session (merge-create-opts session create-opts))
                  session))
       :resolve! (fn [id-or-path base-dir & [create-opts]]
                   (let [entry (get @entries id-or-path)
                         session (or (when entry
                                       (session-of! entries sessions entry))
                                     ((:get sessions) id-or-path)
                                     (when-let [path (session/resolve-session-path
                                                      id-or-path base-dir)]
                                       ((:load sessions) path)))]
                     (when-not session
                       (throw (ex-info (str "unknown session: " (pr-str id-or-path))
                                       {:type :kmet.app/unknown-session
                                        :session id-or-path})))
                     (add-entry session (merge-create-opts session create-opts))
                     session))
       :rename-session! (fn [path name base-dir]
                          (let [path (session-path! path base-dir)
                                entry (entry-by-file entries path)
                                rename! (fn []
                                          (let [sanitized
                                                (session/sanitize-session-name name)]
                                            (if-let [handle (some-> entry :handle deref)]
                                              (runtime/set-session-name! handle sanitized)
                                              (let [sess (if entry
                                                           (session-of! entries sessions entry)
                                                           ((:load sessions) path))]
                                                (session/append-session-info! sess sanitized)
                                                (when entry
                                                  (publish!
                                                   entry
                                                   {:type :session-info-changed
                                                    :session-file (:file sess)
                                                    :name sanitized}
                                                   max-records))
                                                sanitized))))]
                            (if entry
                              (locked (:lock entry) rename!)
                              (rename!))))
       :delete-session! (fn [path base-dir]
                          (let [path (session-path! path base-dir)
                                entry (entry-by-file entries path)
                                delete! (fn []
                                          (if (and entry
                                                   (or (some? @(:handle entry))
                                                       (seq @(:subscribers entry))))
                                            {:ok false
                                             :method :unlink
                                             :error "cannot delete a live or attached session"}
                                            (try
                                              (let [sess (if entry
                                                           (session-of! entries sessions entry)
                                                           ((:load sessions) path))]
                                                ((:delete! sessions) sess)
                                                (forget-projection! sess)
                                                (when entry
                                                  (swap! entries dissoc (:id entry))))
                                              {:ok true}
                                              (catch Throwable t
                                                {:ok false
                                                 :method :unlink
                                                 :error (ex-message t)}))))]
                            (if entry
                              (locked (:lock entry) delete!)
                              (delete!))))
       :read-session-header (fn [path base-dir]
                              (when (and path (fs/regular-file? path))
                                (session-path! path base-dir)
                                (listing/read-session-header path)))
       :plan-session-import plan-session-import!
       :render-html! render-html!
       :resume-info (fn [id]
                      (let [entry (find-entry entries id)
                            sess (session-of! entries sessions entry)
                            handle @(:handle entry)
                            config (or (some-> handle runtime/config)
                                       (:config (:create-opts entry)))]
                        (when-let [argv (session-resume/resume-args sess config)]
                          {:session-id (:id sess)
                           :session-file (:file sess)
                           :session-dir (cfg/get-session-dir config)
                           :argv argv
                           :cwd (str (fs/absolutize
                                      (or (get-in sess [:header :cwd])
                                          (str (fs/cwd)))))})))
       :export! (fn [id {:keys [format path]}]
                  (let [entry (find-entry entries id)
                        sess (session-of! entries sessions entry)
                        handle @(:handle entry)]
                    (if (= :ednl format)
                      (do
                        (when (or (nil? path) (= "" (str path)))
                          (throw (ex-info "EDNL export needs a path"
                                          {:type :export-error
                                           :path path})))
                        (session-export/export-to-ednl! sess path))
                      (if handle
                        (runtime/export-html! handle {:path path})
                        (session-export/export-to-html!
                         sess
                         (cond-> {}
                           path (assoc :path path)
                           (nil? path) (assoc :cwd
                                              (or (session/session-cwd sess)
                                                  (str (fs/cwd))))))))))
       :adopt! (fn [session create-opts]
                 (let [session (stamp-create-opts session create-opts)]
                   (add-entry session create-opts)
                   session))
       :rekey! rekey-entry!
       :list (fn [base-dir]
               (mapv (fn [info]
                       (let [entry (get @entries (:id info))]
                         (cond-> info
                           entry (assoc :live? (some? @(:handle entry))
                                        :attached (count @(:subscribers entry))))))
                     (session/list-sessions-info base-dir)))
       :session (fn [id]
                  (session-of! entries sessions (find-entry entries id)))
       :entries (fn [id]
                  (let [entry (find-entry entries id)]
                    ((:entries sessions)
                     (session-of! entries sessions entry))))
       :handle (fn [id] @(:handle (find-entry entries id)))
       :state (fn [id]
                (snapshot (find-entry entries id)))
       :commands (fn [id frontend]
                   (let [entry (find-entry entries id)]
                     (views/commands-view @(:handle entry)
                                          (or frontend :rpc)
                                          (entry-world entry))))
       :loaded-resources (fn [id]
                           (let [entry (find-entry entries id)]
                             (assoc (views/loaded-resources-view @(:handle entry)
                                                                 (entry-world entry))
                                    :extensions (mapv extension-summary
                                                      (extensions/get-loaded-extensions)))))
       :system-prompt-options (fn [id]
                                (let [entry (find-entry entries id)
                                      handle @(:handle entry)]
                                  (views/system-prompt-options
                                   handle
                                   (entry-world entry)
                                   (if handle
                                     (runtime/config handle)
                                     (entry-config entry)))))
       :tools (fn [id]
                (views/tools-view @(:handle (find-entry entries id))))
       :resources resources-view!
       :ui-state (fn [id]
                   (let [entry (find-entry entries id)]
                     (output-snapshot @(:ui-state entry) (:id entry))))
       :set-resource! set-resource!
       :save-setting! save-setting!
       :set-active-tools set-active-tools!
       :set-entry-label! (fn [id entry-id label]
                           (let [entry (find-entry entries id)
                                 value (session-tree/set-label!
                                        (session-of! entries sessions entry)
                                        entry-id label)]
                             (emit-state-change! entry :session)
                             value))
       :execute-command! execute-command!
       :tree (fn [id]
               (views/tree-view
                (session-of! entries sessions (find-entry entries id))))
       :ensure! (fn [id]
                  (let [entry (find-entry entries id)]
                    (ensure-agent! entry)))
       :with-context (fn [id f]
                       (with-context (find-entry entries id) f))
       :start-flow! (fn
                      ([id run]
                       (start-hub-flow! (find-entry entries id) nil {} run))
                      ([id opts run]
                       (start-hub-flow! (find-entry entries id) nil opts run)))
       :cancel-flow! (fn [id flow-id & [reason]]
                       (cancel-flow! (find-entry entries id) flow-id
                                     (or reason :cancelled) max-records))
       :flows (fn [id]
                (flow-summaries (find-entry entries id)))
       :set-local-ui! (fn [ui]
                        (reset! local-ui ui)
                        (doseq [[_ entry] @entries]
                          (when-let [handle @(:handle entry)]
                            (front-end/publish! handle (front-end-for))))
                        nil)
       :reload! reload-session!
       :models-changed! models-changed!
       :session-start! (fn [id event]
                         (session-event!
                          (find-entry entries id) :session-start event
                          (fn [ctx]
                            (discover-resources!
                             ctx
                             (if (= :reload (:reason event))
                               :reload
                               :startup)))))
       :session-shutdown! (fn [id event]
                            (session-event! (find-entry entries id)
                                            :session-shutdown event nil))
       :session-before-tree! (fn [id event]
                               (session-event! (find-entry entries id)
                                               :session-before-tree event nil))
       :user-bash! (fn [id event]
                     (session-event! (find-entry entries id)
                                     :user-bash event nil))
       :start-bash! start-bash!
       :abort-bash! abort-bash!
       :attach! (fn [id subscriber {:keys [since]}]
                  (let [entry (find-entry entries id)
                        subscriber-id (subscriber-id! subscriber)
                        since (or since 0)]
                    (locked (:lock entry)
                            (fn []
                              (let [ring @(:records entry)
                                    replay (->> ring
                                                (filter (fn [{:keys [record origin]}]
                                                          (and (> (:seq record) since)
                                                               (delivery-visible?
                                                                origin subscriber-id))))
                                                (mapv :record))
                                    first-seq (some-> ring first :record :seq)
                                    pending (pending-records entry replay since
                                                             subscriber-id)
                                    snapshot (output-snapshot @(:ui-state entry)
                                                              (:id entry))]
                                (swap! (:subscribers entry) assoc subscriber-id subscriber)
                                (reset! (:last-active entry) (now-ms))
                                (doseq [record pending]
                                  ((:send! subscriber) record))
                                (doseq [record replay]
                                  ((:send! subscriber) record))
                                (when snapshot
                                  ((:send! subscriber) snapshot))
                                {:session (views/session-info
                                           (session-of! entries sessions entry))
                                 :seq (get @(:seqs entry) (:id entry) 0)
                                 :first-seq first-seq
                                 :replayed (+ (count pending) (count replay))
                                 :truncated? (boolean
                                              (and first-seq
                                                   (< since (dec first-seq))))})))))
       :detach! (fn [id subscriber-id]
                  (let [entry (find-entry entries id)]
                    (locked (:lock entry)
                            (fn []
                              (swap! (:subscribers entry) dissoc subscriber-id)
                              (if (empty? @(:subscribers entry))
                                (do
                                  (cancel-flows! entry :detached max-records nil)
                                  (deny-pending! entry max-records :detached))
                                (when subscriber-id
                                  (cancel-flows! entry :cancelled max-records
                                                 subscriber-id)
                                  (cancel-pending-by-origin!
                                   entry subscriber-id :cancelled max-records)))
                              nil))))
       :send! (dispatch-op :send! true)
       :submit! (dispatch-op :submit! true)
       :steer! (dispatch-op :steer! true)
       :follow-up! (dispatch-op :follow-up! true)
       :cancel! (dispatch-op :cancel! false)
       :when-idle (dispatch-op :when-idle false)
       :dispose! (fn [id]
                   (dispose-entry! (find-entry entries id))
                   nil)
       :reap! (fn [idle-ms]
                (if-not (pos? idle-ms)
                  []
                  (let [now (now-ms)]
                    (into []
                          (keep (fn [[id entry]]
                                  (locked (:lock entry)
                                          (fn []
                                            (when (and (empty? @(:subscribers entry))
                                                       (nil? @(:bash entry))
                                                       (>= (- now @(:last-active entry))
                                                           idle-ms))
                                              (if-let [handle @(:handle entry)]
                                                (when (and (not (runtime/turn-running? handle))
                                                           (not (runtime/compacting? handle)))
                                                  (dispose-entry! entry)
                                                  id)
                                                ;; An empty session that never reached
                                                ;; the log has nothing to reattach to.
                                                (let [file (entry-file entry)]
                                                  (when-not (and file (fs/exists? file))
                                                    (cancel-flows! entry :detached
                                                                   max-records nil)
                                                    (swap! entries dissoc id)
                                                    id))))))))
                          @entries))))
       :ask! (fn [ctx request]
               (if-let [entry (entry-by-ctx entries ctx)]
                 (let [id (str "req-" (random-uuid))
                       answer (promise)
                       record (cond-> {:type :request
                                       :id id
                                       :method :ask
                                       :tool-name (:tool-name request)
                                       :args (:args request)
                                       :tool-call-id (:tool-call-id request)}
                                (:reason request) (assoc :reason (:reason request))
                                (:call request) (assoc :call (:call request)))
                       signal (:signal request)
                       asked? (= :published
                                 (publish-pending!
                                  entry id
                                  {:answer answer :ui? false
                                   :scope :session}
                                  record max-records max-pending))]
                   (if asked?
                     (loop []
                       (cond
                         (realized? answer) @answer
                         (and signal @signal)
                         (do
                           (resolve-pending!
                            entry id
                            (constantly permissions/cancelled-answer)
                            :cancelled max-records)
                           @answer)
                         :else (do (Thread/sleep 20) (recur))))
                     (permissions/no-approver ctx request)))
                 (permissions/no-approver ctx request)))
       :request! (fn
                   ([id request]
                    (request-pending! entries id request {} max-records
                                      max-pending))
                   ([id request opts]
                    (request-pending! entries id request opts max-records
                                      max-pending)))
       :respond! (fn
                   ([session-id record]
                    (respond-request! entries session-id record nil max-records))
                   ([session-id record origin]
                    (respond-request! entries session-id record origin
                                      max-records)))
       :ui! (fn [id record]
              (let [entry (find-entry entries id)]
                (locked (:lock entry)
                        (fn []
                          (let [record (protocol/ui-request record)]
                            (swap! (:ui-state entry) apply-output record)
                            (emit! entry record max-records))))))}
      setting-dispatch))))

(defn- serve
  "The `:session-registry` row: the session-keyed runtime over the injected
   agent registry and session log, provided into the mount site's scope. The
   hub owns the slash-command catalog, so mounting the registry registers the
   hub commands once for every transport (in-process TUI and server)."
  [ctx _config]
  (let [scope (:parent ctx)]
    (builtins/register-hub-commands! (fn [] (or (root/ctx) scope)))
    (srce/provide! ctx :sessionRegistry
                   (service scope
                            (srce/get ctx :agents)
                            (srce/get ctx :sessions)
                            {:projections (srce/get ctx :projections)})
                   {:in scope})))

(srce/defplugin plugin
  {:name :session-registry
   :inject [:agents :sessions]
   :provide #{:sessionRegistry}
   :apply serve})
