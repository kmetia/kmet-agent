(ns kmet.app.test-client
  "The in-process protocol client's conformance: commands are EDN maps,
   responses and event records are EDN maps, attach replays, a truncation gap
   precedes the replay, and a detached client owns no session."
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is]]
            [kmet.app.client :as client]))

(defn- fake-registry
  "A registry-shaped value for the client's protocol test: sessions are maps,
   attaches send their replay immediately, and submit! emits one event to every
   subscriber of the session."
  []
  (let [sessions (atom {"gap" {:id "gap"
                               :file "gap.ednl"
                               :cwd "/tmp/gap"
                               :first-seq 5
                               :records [{:type :message-start
                                          :session "gap"
                                          :seq 5}]}})
        subscribers (atom {})
        next-id (atom 0)
        emit! (fn [session record]
                (doseq [[_ subscriber] (get @subscribers session)]
                  ((:send! subscriber) record)))]
    {:create! (fn [{:keys [cwd]}]
                (let [id (str "s" (swap! next-id inc))
                      session {:id id :file (str id ".ednl") :cwd cwd}]
                  (swap! sessions assoc id session)
                  session))
     :attach! (fn [id subscriber {:keys [since]}]
                (when-not (get @sessions id)
                  (throw (ex-info "unknown session" {:session id})))
                (swap! subscribers assoc-in [id (:id subscriber)] subscriber)
                (let [session (get @sessions id)
                      records (filter #(> (:seq %) (or since 0))
                                      (:records session))
                      first-seq (:first-seq session 1)]
                  (doseq [record records] ((:send! subscriber) record))
                  {:session (dissoc session :records :first-seq)
                   :seq (or (some-> records last :seq) 0)
                   :first-seq first-seq
                   :replayed (count records)
                   :truncated? (boolean (and first-seq
                                             (< (or since 0) (dec first-seq))))}))
     :detach! (fn [id subscriber-id] (swap! subscribers update id dissoc subscriber-id))
     :submit! (fn [id _text _opts]
                (let [record {:type :message-start
                              :session id
                              :seq (count (:records (get @sessions id)))}]
                  (swap! sessions update-in [id :records] (fnil conj []) record)
                  (emit! id record)
                  :started))
     :steer! (fn [_id _text] :queued)
     :follow-up! (fn [_id _text] :queued)
     :cancel! (fn [_id _opts] nil)
     :state (fn [id] {:session (dissoc (get @sessions id) :records :first-seq)
                      :live? false :status :idle :attached 1})
     :entries (fn [_id] [])
     :list (fn [_dir] (mapv #(dissoc % :records :first-seq) (vals @sessions)))}))

(deftest test-a-client-speaks-edn-commands-and-records
  (let [registry (fake-registry)
        c ((:connect! (client/service registry)))
        created ((:send! c) {:type :create-session :id "c1"
                             :dir "dir" :cwd "/tmp/project"})
        prompted ((:send! c) {:type :prompt :id "p1" :message "hi"})]
    (is (= :create-session (:command created)))
    (is (= :prompt (:command prompted)))
    (is (= :started (get-in prompted [:data :disposition])))
    (is (= "s1" ((:session c))))
    (is (some #(= :message-start (:type %)) ((:records c)))
        "the run's event arrives as a record")
    (doseq [record ((:records c))]
      (is (= record (edn/read-string (pr-str record)))
          "every record round-trips as EDN"))
    (is (every? #(= :response (:type %))
                (filter :success ((:records c))))
        "responses are protocol records")))

(deftest test-attach-replays-and-a-truncation-gap-comes-first
  (let [registry (fake-registry)
        c ((:connect! (client/service registry)))]
    ((:send! c) {:type :attach :id "a1" :session "gap" :since 1})
    (let [records ((:records c))]
      (is (= :stream-gap (:type (first records))))
      (is (= 3 (:dropped (first records))))
      (is (= :message-start (:type (second records))))
      (is (= 5 (:seq (second records)))))))

(deftest test-detach-drops-the-session-and-unknown-commands-fail
  (let [registry (fake-registry)
        c ((:connect! (client/service registry)))]
    (is (= :response (:type ((:send! c) {:type :unknown :id "u1"}))))
    (is (false? (:success ((:send! c) {:type :attach :id "a1"
                                       :session "missing"})))
        "an unknown session is a failure response, not a throw")
    ((:send! c) {:type :create-session :id "c1" :dir "d" :cwd "/tmp"})
    (is (some? ((:session c))))
    ((:send! c) {:type :detach :id "d1" :session "s1"})
    (is (nil? ((:session c))))
    (is (= :get-state (:command ((:send! c) {:type :get-state :id "g1"}))))
    (is (= :list-sessions
           (:command ((:send! c) {:type :list-sessions :id "l1" :dir "d"}))))))
