(ns kmet.app.protocol.test-support
  "A scripted in-process protocol peer for the skeleton's conformance tests:
   a fake model, a fake session runtime and a client that sees only EDN records.

   The server keeps each session's stream of stamped event records. The client
   consumes them; a missing sequence number becomes a `:stream-gap`, and an
   `attach` with the last cursor replays what the gap hid."
  (:require [kmet.app.protocol :as protocol]))

(defn replying
  "A fake model: every prompt answers with TEXT through the wire's message
   events and settles."
  [text]
  (fn [_command]
    [{:type :message-start
      :message {:role :assistant :content []}}
     {:type :message-update
      :delta {:type :text :content text}}
     {:type :message-end
      :message {:role :assistant
                :content [{:type :text :text text}]}}
     {:type :agent-settled :outcome :completed}]))

(defn echoing
  "A fake model that answers each prompt with its own text."
  []
  (fn [command]
    ((replying (:message command)) command)))

(defn server
  "A fake protocol server over MODEL: `:streams` maps a session id to its
   stamped event records, and `:seqs` is the protocol's counter."
  [model]
  {:model model
   :streams (atom {})
   :seqs (atom {})})

(defn- append!
  "Append RECORD to SESSION-ID's stream, stamped with its next sequence number."
  [server session-id record]
  (let [record (protocol/stamp record (:seqs server) session-id)]
    (swap! (:streams server) update session-id (fnil conj []) record)
    record))

(defn create-session!
  "Create a session and return its response. The response is connection-scoped:
   it names the new session but is not replayed."
  [server]
  (let [id (str (random-uuid))]
    (swap! (:streams server) assoc id [])
    [(protocol/with-session
       (protocol/success :create-session {:session-id id}) id)]))

(defn replay!
  "The session's stream records after SINCE, or a failure for an unknown
   session."
  [server {:keys [session since]}]
  (if-let [records (get @(:streams server) session)]
    (vec (filter #(> (:seq %) (or since 0)) records))
    [(protocol/failure :attach (str "Unknown session: " (pr-str session)))]))

(defn prompt!
  "Start a fake run: the prompt response, then the model's events. Only the
   events enter the session stream."
  [server session-id command]
  (let [response (protocol/with-session
                   (protocol/success :prompt {:disposition :started}) session-id)
        events (map #(append! server session-id %) ((:model server) command))]
    (into [response] events)))

(defn handle!
  "Serve one command against SERVER, returning the records it produced."
  [server command]
  (let [type (:type command)
        session-id (:session command)]
    (case type
      :create-session (create-session! server)
      :attach (replay! server command)
      :detach (if (contains? @(:streams server) session-id)
                [(protocol/with-session
                   (protocol/success :detach {:session session-id}) session-id)]
                [(protocol/failure :detach (str "Unknown session: "
                                                (pr-str session-id)))])
      :prompt (prompt! server session-id command)
      (protocol/failure type (str "The skeleton does not serve "
                                  (pr-str type))))))

(defn client
  "A protocol client over SERVER. It holds only EDN records and a cursor."
  [server]
  (atom {:server server
         :session nil
         :cursor 0
         :records []}))

(defn deliver!
  "Deliver one record to CLIENT. A sequence number past the cursor becomes a
   `:stream-gap` before the record; a replay at or before the cursor is already
   seen and is ignored."
  [client record]
  (let [{:keys [session cursor]} @client
        sid (:session record)
        n (:seq record)
        same-session? (= session sid)]
    (cond
      ;; a session move replaces the stream: the reset gap invalidates the
      ;; cursor, so the restarted stream's first seq is new, not a replay
      (and (= :stream-gap (:type record)) (:reset? record))
      (do (swap! client assoc
                 :session sid
                 :cursor 0
                 :records (conj (:records @client) record))
          @client)

      (and same-session? n (<= n cursor))
      nil

      :else
      (do
        (when (and same-session? n (> n (inc cursor)))
          (swap! client update :records conj
                 {:type :stream-gap
                  :session sid
                  :dropped (- n (inc cursor))}))
        (swap! client update :records conj record)
        (when (and same-session? n)
          (swap! client assoc :cursor n)))))
  @client)

(defn attach!
  "Attach CLIENT to SESSION from SINCE (the last cursor it saw) and deliver the
   replay. The client's record window restarts at the replay, as a reconnect
   reads the log rather than the connection's dead stream."
  [client session since]
  (swap! client assoc :session session :cursor (or since 0) :records [])
  (doseq [record (replay! (:server @client)
                          {:session session :since since})]
    (deliver! client record))
  @client)

(defn send!
  "Send COMMAND through CLIENT's server. The command carries the client's
   session when it names none; a create-session response binds the new one."
  [client command]
  (let [command (cond-> command
                  (and (:session @client) (nil? (:session command)))
                  (assoc :session (:session @client)))
        records (handle! (:server @client) command)
        created (some-> (first records) :data :session-id)]
    (doseq [record records]
      (deliver! client record))
    (when created
      (swap! client assoc :session created :cursor 0))
    @client))

(defn detach!
  [client]
  (send! client {:type :detach})
  (swap! client assoc :session nil)
  @client)

(defn assistant-text
  "The assistant text CLIENT has seen, concatenated from message-update
   deltas."
  [client]
  (->> (:records @client)
       (keep (fn [record]
               (when (and (= :message-update (:type record))
                          (= :text (get-in record [:delta :type])))
                 (get-in record [:delta :content]))))
       (apply str)))
