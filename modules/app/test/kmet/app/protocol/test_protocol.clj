(ns kmet.app.protocol.test-protocol
  "The protocol skeleton's conformance tests: every command and record is EDN,
   and a fake client replays a fake run — including attach from a cursor and
   recovery from a stream gap."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [kmet.app.modes.rpc :as rpc]
            [kmet.app.protocol :as protocol]
            [kmet.app.protocol.test-support :as fake]
            [kmet.app.ui-port :as ui-port]
            [kmet.app.wire :as wire]
            [kmet.ai.models :as models]))

(deftest test-every-command-is-edn
  (doseq [type (into (rpc/command-types)
                     (into protocol/session-commands protocol/client-commands))]
    (let [command {:type type
                   :id "req-1"
                   :session "session-1"
                   :message "hi"}]
      (is (= command (edn/read-string (pr-str command)))
          (str "round-trips as EDN: " type))
      (is (= {:command command} (protocol/parse-line (pr-str command)))
          (str "parses as one command record: " type)))))

(deftest test-every-record-is-edn
  (let [records [(protocol/success :get-state {:model "fake"})
                 (protocol/failure :prompt "boom")
                 (protocol/parse-failure "bad input")
                 {:type :stream-gap :session "s" :dropped 2}
                 {:type :agent-settled
                  :session "s"
                  :seq 3
                  :outcome :completed}
                 (wire/wire-event {:type :error
                                   :message (ex-info "boom" {})})
                 (wire/wire-event {:type :model-select
                                   :model (models/map->Model {:id "m"
                                                              :provider :p})
                                   :previous-model nil})
                 (protocol/ui-request {:method :notify :message "hi"} "ui-1")]]
    (doseq [record records]
      (is (= record (edn/read-string (pr-str record)))
          (str "round-trips as EDN: " (:type record)))))
  (is (string? (:error (protocol/failure :x (ex-info "boom" {}))))
      "a failure carries the message a client reads, never an exception"))

(deftest test-record-shape-predicates-and-sequence
  (let [seqs (atom {})]
    (is (= 1 (protocol/next-seq seqs "s")))
    (is (= 2 (protocol/next-seq seqs "s")))
    (is (= 1 (protocol/next-seq seqs "other"))
        "each session has its own sequence"))
  (is (protocol/response? (protocol/success :get-state nil)))
  (is (not (protocol/response? {:type :agent-settled})))
  (is (= {:type :response :session "s"}
         (protocol/with-session {:type :response} "s")))
  (is (= {:type :hello}
         (protocol/with-session {:type :hello} nil)))
  (is (= {:type :hello}
         (protocol/stamp {:type :hello} (atom {}) nil))
      "a connection record without a session consumes no sequence"))

(deftest test-sequence-numbers-are-unique-under-concurrency
  (let [seqs (atom {})
        numbers (->> (range 64)
                     (mapv (fn [_] (future (protocol/next-seq seqs "s"))))
                     (mapv deref))]
    (is (= (set (range 1 65)) (set numbers))
        "a session's sequence numbers are minted once, even under parallel
         emitters")))

(deftest test-handle-command-is-the-record-discipline
  (is (= {:type :response :command :x :success true :data {:ok true} :id "1"}
         (protocol/handle-record {:x (fn [_] (protocol/success :x {:ok true}))}
                                 {:type :x :id "1"})))
  (is (= {:type :response :command :x :success false :error "boom"}
         (protocol/handle-record {:x (fn [_] (throw (ex-info "boom" {})))}
                                 {:type :x})))
  (is (= {:type :response :command :unknown :success false
          :error "Unknown command: :unknown"}
         (protocol/handle-record {} {:type :unknown})))
  (is (= {:type :response :command nil :success false
          :error "A command must be an EDN map"}
         (protocol/handle-command {} "not-a-map"))))

(deftest test-a-fake-client-replays-a-fake-run
  (let [server (fake/server (fake/replying "hello"))
        client (fake/client server)]
    (fake/send! client {:type :create-session})
    (let [session (:session @client)]
      (fake/attach! client session 0)
      (fake/send! client {:type :prompt :message "hi"})
      (let [records (:records @client)
            stream-records (filter :seq records)
            types (mapv :type records)]
        (is (= "hello" (fake/assistant-text client))
            "the client sees the model's text through the wire events")
        (is (= [:agent-settled] (filterv #{:agent-settled} types))
            "the fake run settles once")
        (is (= (range 1 (inc (count stream-records)))
               (map :seq stream-records))
            "every session-stream record has the session's next sequence number")
        (is (every? #(= session (:session %)) (filter :session records))
            "every record about the session names it")
        (is (= [:response :message-start :message-update :message-end
                :agent-settled]
               (mapv :type records))
            "the prompt response is connection-scoped; the events are the
             replayed session stream")))))

(deftest test-attach-replays-after-the-cursor
  (let [server (fake/server (fake/echoing))
        client (fake/client server)]
    (fake/send! client {:type :create-session})
    (let [session (:session @client)]
      (fake/attach! client session 0)
      (fake/send! client {:type :prompt :message "one"})
      (let [cursor (:cursor @client)]
        (fake/detach! client)
        ;; the run completes while no client is attached
        (fake/handle! server {:type :prompt :session session :message "two"})
        (fake/attach! client session cursor)
        (is (= "two" (fake/assistant-text client))
            "attach replays the run the client missed")
        (is (not (str/includes? (fake/assistant-text client) "one"))
            "and not the records the client already had")))))

(deftest test-a-gap-is-visible-and-recoverable
  (let [server (fake/server (fake/echoing))
        client (fake/client server)]
    (fake/send! client {:type :create-session})
    (let [session (:session @client)]
      (fake/attach! client session 0)
      (fake/send! client {:type :prompt :message "one"})
      (let [cursor (:cursor @client)
            records (fake/handle! server {:type :prompt
                                          :session session
                                          :message "two"})]
        ;; the transport drops the delta, as a bounded client lane may
        (doseq [record records
                :when (not= :message-update (:type record))]
          (fake/deliver! client record))
        (let [gap (first (filter #(= :stream-gap (:type %)) (:records @client)))]
          (is (= {:type :stream-gap :session session :dropped 1} gap)
              "the client learns that its stream has a hole")
          (is (= "one" (fake/assistant-text client))
              "the dropped delta is the text it did not see"))
        (fake/attach! client session cursor)
        (is (= "two" (fake/assistant-text client))
            "replay from the cursor fills the gap")))))

(deftest test-a-reset-gap-replaces-the-cursor
  (let [client (atom {:session "s" :cursor 5 :records []})]
    (fake/deliver! client {:type :stream-gap :session "s" :reset? true})
    (is (= 0 (:cursor @client)) "the move invalidates the cursor")
    (fake/deliver! client {:type :message-start :session "s" :seq 1})
    (is (= 1 (:cursor @client))
        "the restarted stream's first record is new, not a replay")
    (is (= [:stream-gap :message-start] (mapv :type (:records @client))))))

(deftest test-a-record-port-keeps-the-local-call-and-writes-edn
  (let [calls (atom [])
        records (atom [])
        base {:notify (fn [message type & opts]
                        (swap! calls conj [message type opts]))}
        port (ui-port/record-port base #(swap! records conj %))]
    ((:notify port) "hi" :warning {:duration-ms 5})
    ((:set-title port) "title")
    (is (= [["hi" :warning '({:duration-ms 5})]] @calls)
        "the local capability still runs with its options")
    (is (= [:notify :set-title] (mapv :method @records)))
    (is (every? #(= (edn/read-string (pr-str %)) %) @records)
        "every extension UI record round-trips as EDN")
    (is (every? #(= :ui-request (:type %)) @records))))
