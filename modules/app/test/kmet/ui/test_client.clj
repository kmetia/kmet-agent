(ns kmet.ui.test-client
  "The TUI's client seam prefers the attached :client state and commands,
   falling back to the local engine only when no client is attached."
  (:require [clojure.test :refer [deftest is testing]]
            [kmet.ui.client :as ui-client]))

(defn- fake-conn
  "A connection whose :get-state answers STATE and logs every command."
  [state commands]
  {:send! (fn [command]
            (swap! commands conj command)
            (case (:type command)
              :get-state {:type :response :command :get-state :success true
                          :data @state}
              :get-tools {:type :response :command :get-tools :success true
                          :data {:tools [{:name "read" :description "Read a file"}]
                                 :enabled ["read" "eval"]}}
              :get-live-state {:type :response :command :get-live-state
                               :success true
                               :data {:turn-running? true
                                      :compacting? false
                                      :queues {:steering ["s"] :follow-up []}
                                      :compaction-queued []
                                      :has-queued-messages? true
                                      :cancel-signal false}}
              :get-system-prompt {:type :response :command :get-system-prompt
                                  :success true
                                  :data {:system-prompt "prompt"}}
              :rebuild-system-prompt {:type :response :command :rebuild-system-prompt
                                      :success true
                                      :data {:value "rebuilt"}}
              :get-active-tools {:type :response :command :get-active-tools
                                 :success true
                                 :data [{:name "read"}]}
              :get-resources {:type :response :command :get-resources :success true
                              :data {:available [{:type :tool :name "read"
                                                  :selected? true :enabled? true
                                                  :global? true :project-state :inherit}]
                                     :unavailable {:global [] :project []}}}
              :get-session {:type :response :command :get-session
                            :success true
                            :data {:session {:id "s1" :file "s1.ednl"}
                                   :header {:cwd "/p"}
                                   :entries [{:id "e1" :role :user :content "hi"}]
                                   :leaf-id "e1"
                                   :count 1}}
              :prompt {:type :response :command :prompt :success true
                       :data {:disposition {:action :started :text "hi"}}}
              :send {:type :response :command :send :success true
                     :data {:disposition :sent}}
              :continue {:type :response :command :continue :success true
                         :data {:disposition :continued}}
              :abort {:type :response :command :abort :success true
                      :data {:idle true}}
              {:type :response :command (:type command) :success true
               :data {:value (:type command)}}))
   :subscribe! (fn [& _] nil)
   :close! (fn [])})

(defn- client-engine
  [state commands]
  (let [view (atom nil)
        conn (fake-conn state commands)]
    {:tui-client conn :tui-state view :tui-session (atom nil)
     :tui-resources (atom nil) :view view}))

(deftest test-reads-use-the-client-state-and-cache-it
  (let [commands (atom [])
        state (atom {:config {:theme "dark"}
                     :model "m1"
                     :thinking-level :high
                     :turn-running? true
                     :queues {:steering [] :follow-up []}
                     :compaction-queued []})
        engine (client-engine state commands)]
    (testing "the first read asks the client once"
      (is (= "m1" (ui-client/model engine)))
      (is (= #{"read" "eval"} (:enabled (ui-client/tools-view engine))))
      (is (= [{:type :get-state} {:type :get-tools}] @commands)))
    (testing "a later read uses the cached view"
      (is (= :high (ui-client/thinking-level engine)))
      (is (= [{:type :get-state} {:type :get-tools}] @commands)))
    (testing "invalidation refreshes on the next read"
      (ui-client/invalidate-state! engine)
      (is (= {:theme "dark"} (ui-client/config engine)))
      (is (= 3 (count @commands))))))

(deftest test-live-reads-go-through-the-client
  (let [commands (atom [])
        engine (client-engine (atom {}) commands)]
    (is (true? (ui-client/turn-running? engine)))
    (is (false? (ui-client/compacting? engine)))
    (is (= {:steering ["s"] :follow-up []} (ui-client/queues engine)))
    (is (true? (ui-client/has-queued-messages? engine)))
    (is (= "prompt" (ui-client/system-prompt engine)))
    (is (= [{:type :get-live-state} {:type :get-live-state}
            {:type :get-live-state} {:type :get-live-state}
            {:type :get-system-prompt}]
           @commands))))

(deftest test-the-session-is-a-refetchable-client-view
  (let [commands (atom [])
        engine (client-engine (atom {}) commands)
        sess (ui-client/session engine)]
    (is (= "s1" (:id sess)))
    (is (= ["e1"] (mapv :id @(:entries sess))))
    (is (= "e1" @(:leaf-id sess)))
    (is (= [{:type :get-session :since 0}] @commands))
    (is (identical? sess (ui-client/session engine)) "cached until invalidated")
    (ui-client/invalidate-session! engine)
    (ui-client/session engine)
    (is (= [{:type :get-session :since 0} {:type :get-session :since 1}]
           @commands))
    (ui-client/reset-session! engine)
    (ui-client/session engine)
    (is (= 3 (count @commands)) "a reset refetches from zero")))

(deftest test-active-tools-are-the-prompt-projection
  (let [commands (atom [])
        engine (client-engine (atom {}) commands)]
    (is (= [{:name "read"}] (ui-client/active-tools engine)))
    (is (= [{:type :get-active-tools}] @commands))))

(deftest test-the-resources-service-is-the-client-projection
  (let [commands (atom [])
        engine (client-engine (atom {}) commands)
        service (ui-client/resources engine)]
    (is (= ["read"] (mapv :name ((:catalog service) :tool))))
    (is (= #{"read"} ((:enabled-names service) :tool)))
    (is (true? ((:enabled? service) :tool "read")))
    (is (= [{:type :get-resources}] @commands))
    ((:set-global! service) :tool "read" false)
    (is (= {:type :set-resource :kind :tool :name "read"
            :scope :global :value false}
           (last (butlast @commands))))
    (is (= :get-resources (:type (last @commands))) "the write reloads the view")))

(deftest test-submit-and-abort-go-through-the-client
  (let [commands (atom [])
        engine (client-engine (atom {}) commands)]
    (is (= {:action :started :text "hi"}
           (ui-client/submit! engine "hi" {:expand? true})))
    (is (= :sent (ui-client/send-next-turn! engine "hi")))
    (is (= :continued (ui-client/continue-run! engine)))
    (is (= {:idle true} (ui-client/abort! engine)))
    (is (= [{:type :prompt :message "hi" :expand? true}
            {:type :send :message "hi" :target :next-turn}
            {:type :continue}
            {:type :abort}]
           @commands))))

(deftest test-mutations-go-through-the-client-and-invalidate-the-view
  (let [commands (atom [])
        state (atom {:config {}})
        engine (client-engine state commands)]
    (is (= :set-thinking-level
           (ui-client/set-thinking-level! engine :low)))
    (is (= [{:type :set-thinking-level :level :low}] @commands))
    (is (nil? @(:view engine)) "the mutation drops the cached view")
    (is (ui-client/state-record? {:type :model-select}))
    (is (not (ui-client/state-record? {:type :response}))))
  (testing "a settings command with a multi-field payload"
    (let [commands (atom [])
          engine (client-engine (atom {}) commands)]
      (ui-client/switch-model! engine {:provider :test :id "m2"} :low)
      (is (= [{:type :switch-model :provider :test :model-id "m2"
               :thinking-level :low}]
             @commands)))))

(deftest test-the-tools-view-is-the-client-projection
  (let [commands (atom [])
        engine (client-engine (atom {}) commands)
        view (ui-client/tools-view engine)]
    (is (= {"read" {:name "read" :description "Read a file"}}
           (:table view)))
    (is (= #{"read" "eval"} (:enabled view)))
    (is (= [{:type :get-tools}] @commands))))

(deftest test-session-moves-go-through-the-client
  (let [commands (atom [])
        engine (client-engine (atom {}) commands)]
    (is (= :new-session (ui-client/new-session! engine)))
    (is (= :fork (ui-client/fork! engine "e1")))
    (is (= :clone (ui-client/clone! engine)))
    (is (= :switch-session (ui-client/switch-session! engine "/tmp/s.ednl")))
    (is (= :branch-session
           (ui-client/branch-session! engine {:target-leaf "e1"})))
    (is (= [{:type :new-session}
            {:type :fork :entry-id "e1"}
            {:type :clone}
            {:type :switch-session :path "/tmp/s.ednl"}
            {:type :branch-session :target-leaf "e1"}]
           (map #(dissoc % :id) @commands)))
    (is (nil? @(:tui-session engine))
        "a move drops the session cache so the new session refetches")))

(deftest test-a-failed-command-is-surfaced
  (let [engine {:tui-client {:send! (fn [_]
                                      {:type :response :command :set-thinking-level
                                       :success false :error "boom"})}
                :tui-state (atom nil)}]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"client command failed"
                          (ui-client/set-thinking-level! engine :low)))))

(deftest test-ui-requests-use-the-client
  (let [seen (atom nil)
        engine {:tui-client {:request! (fn [request]
                                         (reset! seen request)
                                         "Yes")}}]
    (is (= "Yes" (ui-client/request! engine {:kind :confirm :title "Proceed?"})))
    (is (= {:kind :confirm :title "Proceed?"} @seen))
    (is (= ui-client/no-client
           (ui-client/request! {} {:kind :confirm}))
        "no client means the caller's local surface answers")
    (is (= ui-client/no-client
           (ui-client/request! {:tui-client {}} {:kind :confirm}))
        "a connection without a request method falls back too")))

(deftest test-system-prompt-rebuilds-use-the-client
  (let [commands (atom [])
        engine (client-engine (atom {}) commands)]
    (is (= "rebuilt" (ui-client/rebuild-system-prompt! engine {:cwd "/p"})))
    (is (= [{:type :rebuild-system-prompt :cwd "/p"}] @commands))))
