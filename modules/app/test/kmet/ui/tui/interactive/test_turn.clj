(ns kmet.ui.tui.interactive.test-turn
  "The interactive bash path: `!/!!` delegates to the hub's protocol operation and
   renders the hub's streamed bash records."
  (:require [clojure.test :as t :refer [is testing]]
            [babashka.fs :as fs]
            [kmet.app.test-support :as support]
            [kmet.srce.core :as srce]
            [kmet.test-tmp :as test-tmp]
            [kmet.test-utils :as tu]
            [kmet.ui.client :as ui-client]
            [kmet.ui.tui.chat-history :as chat-history]
            [kmet.ui.tui.interactive.layout :as layout]
            [kmet.ui.tui.interactive.turn :as turn]
            [kmet.ui.tui.interactive.test-handle-support :as hs]))

(t/use-fixtures :each hs/with-boot tu/with-clean-app-registries)

(t/deftest ^:slow a-bash-command-delegates-to-the-hub
  (testing "`!` asks the attached hub to run the command with the exclusion flag"
    (let [cs (hs/core-state (hs/new-handle))
          calls (atom [])]
      (with-redefs [ui-client/run-bash! (fn [engine command exclude?]
                                          (swap! calls conj [engine command exclude?])
                                          {:started true :bash-id "bash-1"})]
        (is (true? ((var turn/handle-bash-command) cs "echo hi" true)))
        (is (= [(:engine cs) "echo hi" true] (first @calls)))))))

(t/deftest a-busy-bash-command-warns-the-user
  (testing "the hub's busy refusal shows a warning instead of starting a component"
    (let [cs (hs/core-state (hs/new-handle))
          warnings (atom [])]
      (with-redefs [ui-client/run-bash! (fn [& _] {:started false :reason :busy})
                    chat-history/show-warning! (fn [_ msg] (swap! warnings conj msg))]
        (is (false? ((var turn/handle-bash-command) cs "echo hi" false)))
        (is (re-find #"already running" (first @warnings)))))))

(t/deftest bash-stream-records-drive-the-component
  (testing "start/output/end records mount, stream and complete the bash component"
    (let [cs (hs/core-state (hs/new-handle))
          chat (:chat-history cs)
          ev (fn [event] ((var layout/on-bash-record) cs event))]
      (ev {:type :bash-start :bash-id "b1" :command "echo hi"
           :exclude-from-context? false :pending? false})
      (let [entry (get @(:bash-components cs) "b1")
            comp (:component entry)]
        (is (some? comp))
        (is (true? @(:bash-running? cs)))
        (is (= 1 (count (filter #(= :bash (:role %))
                                @(:messages-atom chat)))))
        (ev {:type :bash-output :bash-id "b1" :chunk "hi\n"})
        (is (= "hi" (first (:output-lines @(:state-atom comp)))))
        (ev {:type :bash-end :bash-id "b1" :command "echo hi"
             :exclude-from-context? false
             :result {:output "hi\n" :exit-code 0 :cancelled false
                      :truncated false :truncation nil :full-output-path nil}})
        (is (= :complete (:status @(:state-atom comp))))
        (is (empty? @(:bash-components cs)))
        (is (false? @(:bash-running? cs)))))))

(t/deftest bash-end-without-start-rebuilds-a-completed-component
  (testing "a start lost to a gap still renders the completed result from the end record"
    (let [cs (hs/core-state (hs/new-handle))
          chat (:chat-history cs)]
      ((var layout/on-bash-record) cs
                                   {:type :bash-end :bash-id "b2" :command "printf hi"
                                    :exclude-from-context? true
                                    :result {:output "hi" :exit-code 0 :cancelled false
                                             :truncated false :truncation nil :full-output-path nil}})
      (let [msg (first (filter #(= :bash (:role %)) @(:messages-atom chat)))
            comp (:component msg)]
        (is (= "printf hi" (:command msg)))
        (is (= :complete (:status @(:state-atom comp))))
        (is (= ["hi"] (:output-lines @(:state-atom comp))))))))

(defn- wait-record
  [seen pred]
  (support/wait-until #(some pred @seen) 5000))

(defn- bash-entries
  [conn command]
  (->> (get-in (ui-client/send! conn {:type :get-entries}) [:data :entries])
       (filter #(and (= :bash (:role %)) (= command (:command %))))))

(t/deftest ^:slow interactive-bash-over-the-in-process-client
  (testing "the hub runs !/!!, streams records, cancels and records through the
            in-process protocol client"
    (let [ctx (:ctx (hs/current))
          client-service (srce/get ctx :client)
          cwd (test-tmp/temp-dir! "interactive-bash-cwd-")
          dir (str (fs/path cwd "sessions"))
          conn (ui-client/connect! client-service {:cwd cwd})
          seen (atom [])]
      (fs/create-dirs dir)
      (try
        (ui-client/subscribe! conn "bash-test" #(swap! seen conj %))
        (let [session (ui-client/session-for-command!
                       conn {:type :create-session :dir dir :cwd cwd})
              engine {:tui-client conn}
              started (ui-client/run-bash! engine "printf hi" true)
              bash-id (:bash-id started)]
          (is (some? (:id session)))
          (is (true? (:started started)))
          (is (wait-record seen #(and (= :bash-end (:type %))
                                      (= bash-id (:bash-id %)))))
          (let [end (first (filter #(and (= :bash-end (:type %))
                                         (= bash-id (:bash-id %)))
                                   @seen))]
            (is (= "hi" (get-in end [:result :output])))
            (is (= 0 (get-in end [:result :exit-code]))))
          (let [entries (bash-entries conn "printf hi")]
            (is (= 1 (count entries)))
            (is (= "hi" (:output (first entries))))
            (is (true? (:exclude-from-context? (first entries)))))
          (let [started-sleep (ui-client/run-bash! engine "sleep 5" false)
                sleep-id (:bash-id started-sleep)]
            (is (true? (:started started-sleep)))
            (is (wait-record seen #(and (= :bash-start (:type %))
                                        (= sleep-id (:bash-id %)))))
            (is (true? (ui-client/abort-bash! engine)))
            (is (wait-record seen #(and (= :bash-end (:type %))
                                        (= sleep-id (:bash-id %)))))
            (let [end (first (filter #(and (= :bash-end (:type %))
                                           (= sleep-id (:bash-id %)))
                                     @seen))]
              (is (true? (get-in end [:result :cancelled]))))
            (let [entries (bash-entries conn "sleep 5")]
              (is (= 1 (count entries)))
              (is (true? (:cancelled (first entries)))))))
        (finally (ui-client/close! conn))))))

(t/deftest ^:slow interactive-bash-survives-a-client-disconnect
  (testing "a hub bash command keeps running and records its result after the
            initiating connection closes"
    (let [ctx (:ctx (hs/current))
          client-service (srce/get ctx :client)
          cwd (test-tmp/temp-dir! "interactive-bash-disconnect-")
          dir (str (fs/path cwd "sessions"))
          conn (ui-client/connect! client-service {:cwd cwd})]
      (fs/create-dirs dir)
      (try
        (let [session (ui-client/session-for-command!
                       conn {:type :create-session :dir dir :cwd cwd})
              sid (:id session)
              started (ui-client/run-bash!
                       {:tui-client conn} "sleep 1; printf later" false)]
          (is (true? (:started started)))
          (ui-client/close! conn)
          (let [conn2 (ui-client/connect! client-service {:cwd cwd})]
            (try
              (let [attached (ui-client/send! conn2 {:type :attach
                                                     :session sid :since 0})]
                (is (true? (:success attached))))
              (let [entries (atom [])
                    found? (support/wait-until
                            (fn []
                              (let [es (get-in (ui-client/send! conn2
                                                                {:type :get-entries})
                                               [:data :entries])]
                                (reset! entries es)
                                (some #(and (= :bash (:role %))
                                            (= "sleep 1; printf later" (:command %)))
                                      es)))
                            8000)]
                (is found? "the result recorded after the disconnect")
                (when found?
                  (let [entry (first (filter #(and (= :bash (:role %))
                                                   (= "sleep 1; printf later"
                                                      (:command %)))
                                             @entries))]
                    (is (= "later" (:output entry)))
                    (is (= 0 (:exit-code entry))))))
              (finally (ui-client/close! conn2)))))
        (finally (try (ui-client/close! conn) (catch Throwable _ nil)))))))
