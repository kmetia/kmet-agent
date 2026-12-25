(ns kmet.app.client.stream
  "The transport-independent receive side of a protocol client.

   Both clients (`kmet.app.client` and `kmet.app.client.socket`) keep their
   connection state in an atom with `:records`, `:listeners`, `:listener-q`,
   `:stream-lock` and `:session`; `state` constructs it. This namespace owns
   the bounded record ring, the listener fan-out lane and its gap,
   replay-on-subscribe, reset-gap adoption and the lane's close. A client owns
   how a record arrives (`deliver!` callers) and what a command does; the shape
   here is the same whether the records came from the in-process registry or
   from a socket."
  (:require [kmet.app.debug :as debug]
            [kmet.host.concurrent :as concurrent]))

(def max-records
  "How many received records a client keeps. A long-lived client is a transport
   consumer, not the session log: replay and the durable log are authoritative,
   so the in-memory ring is bounded like the registry's."
  1024)

(def listener-capacity
  "How many records the listener lane buffers: four rings of headroom, so a
   listener that stops draining sees a gap before the producer stalls."
  (* 4 max-records))

(defn state
  "A client state atom with the stream-owned keys and EXTRA merged in.

   EXTRA carries the client's own state (`:id`, `:registry`, `:transport`, …).
   The stream keys are the bounded record ring (`:records`), the listener map
   (`:listeners`), the bounded listener lane (`:listener-q`), the lock that
   makes a replay subscription's snapshot+install atomic with `deliver!`
   (`:stream-lock`), and the attached session (`:session`)."
  ([extra] (state extra listener-capacity))
  ([extra capacity]
   (atom (merge {:records []
                 :listeners {}
                 :listener-q (concurrent/bounded-queue capacity)
                 :stream-lock (Object.)
                 :session nil}
                extra))))

(defn- remember!
  "Append RECORD to STATE's bounded received-record ring."
  [state record]
  (swap! state update :records
         (fn [records]
           (let [records (conj records record)
                 excess (- (count records) max-records)]
             (if (pos? excess)
               (subvec records excess)
               records)))))

(defn- notify-one!
  [id listener record]
  (try (listener record)
       (catch Throwable t
         (debug/log "client stream listener " id " failed for record " (:type record) ": " t)
         nil)))

(defn- notify-listeners!
  [state record]
  (doseq [[id listener] (:listeners @state)]
    (notify-one! id listener record)))

(defn- in-snapshot?
  "Whether RECORD is one of SNAPSHOT's objects, compared by identity: a
   replaying subscriber must not receive a queued lane copy of a record its
   snapshot already delivered."
  [snapshot record]
  (boolean (some #(identical? % record) snapshot)))

(defn- gap-record
  "The gap a slow listener sees before the records that survived."
  [state dropped]
  (cond-> {:type :stream-gap :dropped dropped}
    (:session @state) (assoc :session (:session @state))))

(defn listen!
  "Consume STATE's listener lane until it closes. A listener may call `send!`
   and wait for its response: this loop is not the transport's reader, so a
   socket response can still be read while the listener blocks. The lane is
   bounded; a slow listener gets a `:stream-gap` before whatever survives."
  [state]
  (loop []
    (let [{:keys [value dropped]} (concurrent/take-dropped! (:listener-q @state))]
      (if (= concurrent/closed value)
        nil
        (do
          (when (pos? dropped)
            (notify-listeners! state (gap-record state dropped)))
          (notify-listeners! state value)
          (recur))))))

(defn subscribe!
  "Add LISTENER for ID. With REPLAY? it first receives the records already in
   the ring; live records that arrive during the replay are buffered behind it,
   so a late subscriber sees the ring before the events that follow. The ring
   snapshot and the listener install are one critical section, so a record
   delivered by another thread is either in the replay or offered after it; a
   queued copy of a record already in the snapshot is not delivered twice."
  ([state id listener] (subscribe! state id listener false))
  ([state id listener replay?]
   (if-not replay?
     (let [lock (:stream-lock @state)]
       (locking lock
         (swap! state assoc-in [:listeners id] listener)))
     (let [lock (Object.)
           buffer (atom [])
           replaying? (atom true)
           snapshot (volatile! nil)
           wrapped (fn [record]
                     (let [direct? (locking lock
                                     (cond
                                       (in-snapshot? @snapshot record) false
                                       @replaying?
                                       (do (swap! buffer conj record) false)
                                       :else true))]
                       (when direct?
                         (notify-one! id listener record))))
           records (let [lock (:stream-lock @state)]
                     (locking lock
                       (let [records (:records @state)]
                         (vreset! snapshot records)
                         (swap! state assoc-in [:listeners id] wrapped)
                         records)))]
       (doseq [record records] (notify-one! id listener record))
       (locking lock
         (doseq [record @buffer] (notify-one! id listener record))
         (reset! replaying? false))))))

(defn unsubscribe!
  "Drop ID's listener."
  [state id]
  (let [lock (:stream-lock @state)]
    (locking lock
      (swap! state update :listeners dissoc id)
      nil)))

(defn deliver!
  "Append RECORD to STATE's received records and offer it to the listener lane
   when a listener exists. The remember+offer step is atomic with a replay
   subscription's snapshot+install, so a concurrent delivery is replayed or
   queued, never dropped between the two."
  [state record]
  (let [lock (:stream-lock @state)]
    (locking lock
      (remember! state record)
      (when (seq (:listeners @state))
        (concurrent/offer! (:listener-q @state) record))))
  record)

(defn reset-session!
  "Forget STATE's received records for a new attachment or session: a later
   replay-on-subscribe listener sees only records delivered after the change."
  [state]
  (let [lock (:stream-lock @state)]
    (locking lock
      (swap! state assoc :records [])
      nil)))

(defn restore-session!
  "Restore STATE's session and received records from SNAPSHOT (`:session`,
   `:records`) when an attempted attach is refused."
  [state {:keys [session records]}]
  (let [lock (:stream-lock @state)]
    (locking lock
      (swap! state assoc :session session :records records)
      nil)))

(defn adopt-gap!
  "Adopt the new session id a reset gap names, so a client that did not
   initiate the move still addresses the stream it now receives. A reset gap
   replaces the stream, so the old session's ring is cleared before the gap is
   delivered. A transport gap (dropped records) carries no `:reset?` and
   changes nothing."
  [state record]
  (when (and (= :stream-gap (:type record))
             (:reset? record)
             (:session record))
    (let [lock (:stream-lock @state)]
      (locking lock
        (swap! state assoc :session (:session record) :records [])
        nil)))
  record)

(defn close!
  "Close STATE's listener lane. Buffered records stay readable; later
   deliveries are dropped."
  [state]
  (concurrent/close! (:listener-q @state))
  nil)
