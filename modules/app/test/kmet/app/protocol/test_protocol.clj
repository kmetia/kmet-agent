(ns kmet.app.protocol.test-protocol
  "The protocol skeleton's conformance tests: every command and record is EDN,
   and a fake client replays a fake run — including attach from a cursor and
   recovery from a stream gap."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [kmet.app.modes.rpc :as rpc]
            [kmet.app.protocol :as protocol]
            [kmet.app.protocol.test-support :as fake]
            [kmet.app.ui-port :as ui-port]
            [kmet.app.wire :as wire]
            [kmet.ai.models :as models]))

(def ^:private client-command-samples
  "Shared with the real-server conformance coverage."
  fake/command-samples)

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

(deftest test-every-client-command-payload-round-trips
  (is (= protocol/client-commands (set (keys client-command-samples)))
      "every client command has a guarded payload shape")
  (doseq [[type payload] client-command-samples]
    (let [command (merge {:type type :id "cmd-1" :session "session-1"}
                         payload)
          projected (protocol/project-command command)]
      (is (= command projected) (str "projection preserves a plain command: " type))
      (is (= projected (edn/read-string (pr-str projected)))
          (str "round-trips as EDN: " type))
      (is (= {:command projected} (protocol/parse-line (pr-str projected)))
          (str "parses as one command record: " type)))))

(deftest test-project-edn-projects-and-rejects-non-edn-values
  (let [model (models/map->Model {:id "m" :provider :p})
        projected (protocol/project-edn {:model model
                                         :entries (map identity [1 2])
                                         :data {:ok true}})]
    (is (= {:model (into {} model)
            :entries [1 2]
            :data {:ok true}}
           projected)
        "records flatten to maps and sequences become vectors")
    (is (= projected (edn/read-string (pr-str projected)))
        "the projection is plain EDN"))
  (doseq [bad [(atom false) (fn [_] nil) (promise) (Object.)]]
    (is (= ::protocol/non-edn
           (try (protocol/project-edn {:value bad})
                (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
        "a live control object is not EDN"))
  (is (thrown? clojure.lang.ExceptionInfo
               (protocol/project-command {:type :emit-event
                                          :event {:type :session-before-tree
                                                  :signal (atom false)}}))
      "a command with a live atom is refused")
  (is (thrown? clojure.lang.ExceptionInfo
               (protocol/project-command "not-a-map")))
  (is (= {:method :notify :message "hi" :type :ui-request :id "ui-1"}
         (protocol/ui-request {:method :notify :message "hi"
                               :signal (atom false)}
                              "ui-1"))
      "a UI request projects to EDN and drops transport-owned keys"))

(deftest test-outbound-records-project-or-become-edn-failures
  (let [valid {:type :response :id "r1" :command :get-state
               :session "s1" :success true :data {:model "m"}}]
    (is (= valid (protocol/outbound-record valid))
        "an EDN-safe record crosses unchanged")
    (is (= valid (edn/read-string (pr-str (protocol/outbound-record valid))))))
  (let [bad-response {:type :response :id "r2" :command :get-tree
                      :session "s1" :success true
                      :data {:tree [(atom 1)]}}
        safe (protocol/outbound-record bad-response)]
    (is (= :response (:type safe)))
    (is (= :get-tree (:command safe)))
    (is (= "r2" (:id safe)))
    (is (= "s1" (:session safe)))
    (is (false? (:success safe)))
    (is (string? (:error safe)))
    (is (= safe (edn/read-string (pr-str safe)))
        "a non-EDN response becomes a correlated EDN failure"))
  (is (nil? (protocol/outbound-record {:type :stream-gap :session (atom :s)}))
      "a non-EDN stream record is dropped")
  (is (= ::protocol/invalid-record
         (try (protocol/project-record [])
              (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
      "a record must be a typed map"))

(deftest test-every-record-shape-round-trips
  (let [seqs (atom {})
        stamp #(protocol/stamp (protocol/ui-request %1 %2) seqs "session-1")
        records [(protocol/success :get-state {:model "fake"})
                 (protocol/success :create-session nil)
                 (protocol/correlated
                  (protocol/failure :prompt "boom") "cmd-1")
                 (protocol/with-session
                   (protocol/success :attach {:session-id "session-1"})
                   "session-1")
                 (protocol/parse-failure "bad input")
                 {:type :hello :auth-required true :transport :tcp :port 7331
                  :protocol-version protocol/protocol-version
                  :kmet-version "test-build"
                  :capabilities protocol/protocol-capabilities
                  :limits (protocol/limits {})}
                 {:type :ready :client-id "client-1"
                  :protocol-version protocol/protocol-version
                  :kmet-version "test-build"
                  :capabilities protocol/protocol-capabilities
                  :client-capabilities protocol/protocol-capabilities
                  :limits (protocol/limits {})}
                 {:type :error :error "authentication failed"}
                 {:type :stream-gap :session "session-1" :dropped 2}
                 {:type :stream-gap :session "session-1" :reset? true}
                 {:type :request :id "req-1" :method :ask
                  :tool-name "bash" :args {:command "ls"}
                  :tool-call-id "call-1" :reason "ask" :call "$ ls"
                  :session "session-1"}
                 (stamp {:method :notify :message "hi"
                         :notify-type :warning} "ui-1")
                 (stamp {:method :set-status :status-key "k"
                         :status-text "v"} "ui-2")
                 (stamp {:method :set-widget :widget-key "w"
                         :widget-lines ["one" "two"]
                         :widget-placement :dock} "ui-3")
                 (stamp {:method :set-title :title "title"} "ui-4")
                 (stamp {:method :chat-info :label "info" :content "text"}
                        "ui-5")
                 (stamp {:method :set-editor-text :text "draft"} "ui-6")
                 (stamp {:method :paste-to-editor :text "paste"} "ui-7")
                 (stamp {:kind :confirm :title "Proceed?"}
                        "ui-8")
                 (stamp {:kind :select :title "Pick" :options ["a" "b"]}
                        "ui-9")
                 (stamp {:kind :input :title "Name?" :prefill "x"}
                        "ui-10")
                 (stamp {:kind :editor :title "Edit" :value "x"}
                        "ui-11")
                 (wire/wire-event {:type :error
                                   :message (ex-info "boom" {})})
                 (wire/wire-event {:type :model-select
                                   :model (models/map->Model {:id "m"
                                                              :provider :p})
                                   :previous-model nil})
                 (wire/wire-event {:type :message-update
                                   :message {:role :assistant}
                                   :delta {:type :text :content "hi"}})
                 (wire/wire-event {:type :agent-settled
                                   :session "session-1"
                                   :seq 3
                                   :outcome :completed})]]
    (doseq [record records]
      (is (= record (protocol/project-edn record))
          (str "already EDN-safe: " (:type record)))
      (is (= record (edn/read-string (pr-str record)))
          (str "round-trips as EDN: " (:type record))))))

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

(deftest test-handshake-limits-and-record-bounds
  (let [limits (protocol/limits {:max-in-flight-commands 7})]
    (is (= 7 (:max-in-flight-commands limits)))
    (is (= protocol/max-line-bytes (:max-line-bytes limits)))
    (is (= protocol/max-record-bytes (:max-record-bytes limits)))
    (is (= protocol/max-pending-requests (:max-pending-requests limits))))
  (with-redefs [protocol/max-record-bytes 16]
    (let [big {:type :response :command :get-state :success true
               :data {:blob (apply str (repeat 32 "x"))}}]
      (is (= ::protocol/record-too-large
             (try (protocol/project-record big)
                  (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
    (let [too-big {:type :response :command :get-state :id "r" :success true
                   :data {:blob (apply str (repeat 32 "x"))}}
          safe (protocol/outbound-record too-big)]
      (is (= :response (:type safe)))
      (is (false? (:success safe)))
      (is (str/includes? (str (:error safe)) "max-record-bytes"))))
  (testing "known record shapes are validated; unknown types are tolerated"
    (is (= ::protocol/invalid-record-shape
           (try (protocol/project-record {:type :hello :auth-required true})
                (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
    (is (nil? (protocol/shape-error {:type :future-record :x 1}))
        "an unknown record type passes the tolerance rule")
    (is (map? (protocol/project-record {:type :future-record :x 1})))
    (is (= {:type :future-record :x 1}
           (edn/read-string (pr-str (protocol/project-record
                                     {:type :future-record :x 1}))))))
  (testing "a command type must be a keyword"
    (is (thrown? clojure.lang.ExceptionInfo
                 (protocol/project-command {:type "nope"})))))

(deftest test-bounded-line-reader
  (is (nil? (protocol/read-line-bounded (java.io.StringReader. "") 10)))
  (is (= {:line "abc"}
         (protocol/read-line-bounded (java.io.StringReader. "abc\nrest") 10)))
  (is (= {:line "abc"}
         (protocol/read-line-bounded (java.io.StringReader. "abc\r\n") 10)))
  (is (= {:line ""}
         (protocol/read-line-bounded (java.io.StringReader. "\n") 10)))
  (is (= {:line "a\rb"}
         (protocol/read-line-bounded (java.io.StringReader. "a\rb\n") 10))
      "only a CR before LF is a terminator; an embedded CR is content")
  (is (= {:line "a\r"}
         (protocol/read-line-bounded (java.io.StringReader. "a\r") 10))
      "a trailing CR at EOF is content")
  (is (= :line-too-long
         (:error (protocol/read-line-bounded (java.io.StringReader. "a\rb\n") 2)))
      "embedded CR counts toward the line bound")
  (is (= :line-too-long
         (:error (protocol/read-line-bounded (java.io.StringReader. "abcdef\n") 5)))))

(deftest test-renderer-and-custom-ui-data-shapes
  (let [shapes
        [{:role :custom :custom-type :my-ext/panel
          :data {:rows [{:label "x" :count 2}]}}
         {:role :custom-message :custom-type :my-ext/note
          :content [{:type :text :text "hello"}] :display true
          :details {:source :ext}}
         {:role :assistant :tool-calls [{:id "c1" :name "bash"
                                         :arguments {:command "ls"}}]}
         {:role :tool :tool-call-id "c1" :tool-name "bash"
          :content "out" :is-error false
          :details {:exit-code 0}}
         {:type :ui-request :id "ui-1" :kind :select :source :hub
          :title "Pick" :items [{:id :a :label "A"} {:id :b :label "B"}]
          :fields [] :actions [:submit] :default "a" :timeout-ms 1000}
         {:type :ui-request :id "ui-2" :method :notify
          :message "hi" :notify-type :info}
         {:type :respond :id "ui-1" :value "a"}]]
    (doseq [shape shapes]
      (let [projected (protocol/project-edn shape)]
        (is (= shape projected)
            (str "EDN-safe renderer/UI data: " (pr-str shape)))
        (is (= projected (edn/read-string (pr-str projected)))))))
  (testing "interaction kinds are validated"
    (doseq [kind protocol/interaction-kinds]
      (is (nil? (protocol/shape-error
                 {:type :ui-request :id "ui-1" :kind kind :source :hub})))
      (is (string? (protocol/shape-error
                    {:type :ui-request :id "ui-1" :kind kind :source :bogus}))))
    (is (nil? (protocol/shape-error
               {:type :ui-request :id "ui-1" :kind :confirm :source :hub})))
    (is (string? (protocol/shape-error
                  {:type :ui-request :id "ui-1" :kind :confirm})))
    (is (= ::protocol/invalid-record-shape
           (try (protocol/project-record
                 {:type :ui-request :id "ui-1" :kind :future-dialog
                  :source :hub})
                (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
  (testing "descriptor fields are plain EDN data"
    (let [form {:type :ui-request :id "ui-form" :kind :form :source :hub
                :title "Settings"
                :fields [{:id :name :kind :input :label "Name"
                          :default "Ada"}
                         {:id :level :kind :select :items ["low" "high"]}]
                :actions [{:id :submit :label "Save"}
                          {:id :cancel :label "Cancel"}]
                :default {:cancelled true}
                :timeout-ms 5000}]
      (is (nil? (protocol/shape-error form)))
      (is (= form (protocol/project-record form)))
      (is (nil? (protocol/shape-error
                 {:type :ui-request :id "ui-s" :kind :input :source :hub
                  :scope :initiator})))
      (is (string? (protocol/shape-error
                    {:type :ui-request :id "ui-s" :kind :input :source :hub
                     :scope :bogus}))))
    (is (string? (protocol/shape-error
                  {:type :ui-request :id "ui-x" :kind :input :source :hub
                   :view [:box {} "hi"]})))
    (is (string? (protocol/shape-error
                  {:type :ui-request :id "ui-x" :kind :select :source :hub
                   :items [[:text "hi"]]})))
    (is (string? (protocol/shape-error
                  {:type :ui-request :id "ui-x" :kind :input :source :hub
                   :timeout-ms -1})))
    (is (string? (protocol/shape-error
                  {:type :ui-request :id "ui-x" :kind :input :source :hub
                   :foo [:box {} "hi"]})))
    (is (nil? (protocol/shape-error
               {:type :ui-request :id "ui-y" :kind :input :source :hub
                :default {:tree [1 2]}})))
    (is (nil? (protocol/shape-error
               {:type :ui-request :id "ui-tree" :kind :select :source :hub
                :view :tree :cancel-value :back :items []})))
    (is (string? (protocol/shape-error
                  {:type :ui-request :id "ui-tree" :kind :select :source :hub
                   :view :bogus :items []})))
    (is (thrown? clojure.lang.ExceptionInfo
                 (protocol/project-record
                  {:type :ui-request :id "ui-x" :kind :input :source :hub
                   :handler (fn [] nil)}))))
  (testing "answer maps are validated per kind"
    (is (nil? (protocol/interaction-answer-error {:kind :confirm} {:value true})))
    (is (nil? (protocol/interaction-answer-error {:kind :select} {:value "a"})))
    (is (nil? (protocol/interaction-answer-error {:kind :input} {:value "Ada"})))
    (is (nil? (protocol/interaction-answer-error {:kind :editor} {:value "text"})))
    (is (nil? (protocol/interaction-answer-error
               {:kind :form} {:values {:name "Ada"} :action :submit})))
    (is (nil? (protocol/interaction-answer-error {:kind :wait} {:cancelled true})))
    (is (string? (protocol/interaction-answer-error {:kind :confirm} {:value "yes"})))
    (is (string? (protocol/interaction-answer-error {:kind :input} "not-a-map")))
    (is (nil? (protocol/ui-request-answer
               {:value "ignored" :cancelled true} {:kind :input})))
    (is (false? (protocol/ui-request-answer
                 {:value true :cancelled true} {:kind :confirm})))
    (is (true? (protocol/ui-request-answer
                {:confirmed true :cancelled false} {:kind :confirm}))))
  (testing "renderer code cannot cross the protocol as data"
    (is (thrown? clojure.lang.ExceptionInfo
                 (protocol/project-edn
                  {:role :custom :custom-type :x
                   :data {:render (fn [] nil)}})))))
