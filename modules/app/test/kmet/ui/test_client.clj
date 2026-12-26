(ns kmet.ui.test-client
  "The TUI's protocol-only client seam: every read and write goes through the
   attached connection; there is no local-engine fallback."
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
    (is (ui-client/state-record? {:type :agent-start}))
    (is (ui-client/state-record? {:type :session-state-changed
                                  :field :active-tools}))
    (is (ui-client/session-record? {:type :session-state-changed
                                    :field :active-tools}))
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

(deftest test-remote-compaction-bridges-completion-callbacks
  (let [listener-id (atom nil)
        listener (atom nil)
        unsubscribed (atom nil)
        completed (atom nil)
        conn {:remote? true
              :send! (fn [_command]
                       {:type :response :command :compact :success true
                        :data {:value :started}})
              :subscribe! (fn [id f]
                            (reset! listener-id id)
                            (reset! listener f))
              :unsubscribe! (fn [id] (reset! unsubscribed id))}
        engine {:tui-client conn
                :tui-state (atom nil)
                :tui-session (atom nil)}]
    (is (= :started (ui-client/request-compaction!
                     engine "keep the API"
                     {:keep-user-turns 2
                      :on-complete #(reset! completed %)})))
    (is (string? @listener-id))
    (@listener {:type :compaction-end :reason :manual :result {:summary "s"}})
    (is (true? @completed) "a completed remote compaction reports true")
    (is (= @listener-id @unsubscribed)
        "the one-shot listener removes itself after reporting")))

(deftest test-remote-compaction-does-not-bridge-a-refusal
  (let [listener (atom nil)
        unsubscribed (atom nil)
        completed (atom nil)
        conn {:remote? true
              :send! (fn [_command]
                       {:type :response :command :compact :success true
                        :data {:value :compacting}})
              :subscribe! (fn [_id f] (reset! listener f))
              :unsubscribe! (fn [id] (reset! unsubscribed id))}
        engine {:tui-client conn
                :tui-state (atom nil)
                :tui-session (atom nil)}]
    (is (= :compacting (ui-client/request-compaction!
                        engine nil {:on-complete #(reset! completed %)})))
    (is (some? @listener) "the listener is registered before the command")
    (is (some? @unsubscribed) "a refusal removes it again")
    (is (nil? @completed))))

(deftest test-a-remote-move-marks-the-initiator
  (let [move (atom nil)
        engine {:tui-client {:remote? true
                             :send! (fn [_]
                                      {:success true
                                       :data {:value
                                              {:session {:id "new"}}}})}
                :tui-state (atom nil)
                :tui-session (atom nil)
                :session-move move}]
    (is (= {:session {:id "new"}}
           (ui-client/switch-session! engine "/s/new.ednl")))
    (is (= "new" @move)
        "the initiator's gap must not replay the move again")))

(deftest test-remote-session-loaders-are-the-servers-list
  (let [sessions [{:id "a" :path "/s/a.ednl" :cwd "/p/one"}
                  {:id "b" :path "/s/b.ednl" :cwd "/p/two"}]
        calls (atom [])
        conn {:remote? true
              :send! (fn [command]
                       (swap! calls conj command)
                       (case (:type command)
                         :list-sessions {:success true
                                         :data {:sessions
                                                (if-let [cwd (:cwd command)]
                                                  (filterv #(= cwd (:cwd %)) sessions)
                                                  sessions)}}
                         :rename-session {:success true
                                          :data {:value "renamed"}}
                         :delete-session {:success true
                                          :data {:ok true :method :unlink}}
                         {}))}
        engine {:tui-client conn
                :tui-session (atom {:dirty? false})}
        loaders (ui-client/session-loaders engine "/p/one")]
    (is (= ["/s/a.ednl"]
           (mapv :path ((:current loaders) nil nil)))
        "the current scope returns the hub's cwd-filtered listing")
    (is (= ["/s/a.ednl" "/s/b.ednl"]
           (mapv :path ((:all loaders) nil nil))))
    (is (= [{:type :list-sessions :cwd "/p/one"}
            {:type :list-sessions}]
           (take 2 @calls))
        "the current scope sends its cwd; the all scope lists the session root")
    (is (= "renamed" ((:rename loaders) "/s/a.ednl" "renamed")))
    (is (true? (:dirty? @(:tui-session engine)))
        "a rename invalidates the cached session view")
    (is (= {:ok true :method :unlink}
           ((:delete loaders) "/s/a.ednl")))
    (is (= [{:type :rename-session :path "/s/a.ednl" :name "renamed"}
            {:type :delete-session :path "/s/a.ednl"}]
           (take-last 2 @calls)))))

(deftest test-remote-path-preflights-are-protocol-commands
  (let [commands (atom [])
        conn {:send! (fn [command]
                       (swap! commands conj command)
                       (case (:type command)
                         :read-session-header
                         {:success true
                          :data {:header {:type :session :cwd "/gone"}
                                 :missing-cwd "/gone"}}
                         :plan-session-import
                         {:success true
                          :data {:plan {:source "/s/a.ednl"
                                        :path "/s/b.ednl"
                                        :missing-cwd "/gone"}}}
                         :fork-from
                         {:success true
                          :data {:value {:session {:id "forked"}}}}
                         :folder-completions
                         {:success true :data {:items [{:value "alpha/"
                                                        :label "alpha/"}]}}
                         {:success true :data {:value {}}}))}
        engine {:tui-client conn
                :tui-state (atom nil)
                :tui-session (atom nil)
                :session-move (atom nil)}]
    (is (= "/gone" (ui-client/missing-session-cwd engine "/s/a.ednl")))
    (is (= {:source "/s/a.ednl" :path "/s/b.ednl"
            :missing-cwd "/gone"}
           (ui-client/plan-session-import engine "/s/a.ednl")))
    (is (= {:session {:id "forked"}}
           (ui-client/fork-from! engine "/s/a.ednl")))
    (is (= [{:value "alpha/" :label "alpha/"}]
           (ui-client/folder-completions engine "al")))
    (is (= #{:read-session-header :plan-session-import :fork-from
             :folder-completions}
           (set (map :type @commands))))))

(deftest test-remote-session-loaders-return-empty-on-list-failure
  (let [conn {:remote? true
              :send! (fn [_] {:success false :error "listing failed"})}
        loaders (ui-client/session-loaders {:tui-client conn} "/p")]
    (is (some? loaders))
    (is (= [] ((:current loaders) nil nil)))
    (is (= [] ((:all loaders) nil nil)))))

(deftest test-local-session-loaders-keep-the-local-default
  (is (nil? (ui-client/session-loaders {} "/p"))))

(deftest test-attached-client-compaction-bridges-completion-callbacks
  (testing "an attached client bridges compaction callbacks from the session
            stream in every transport, so the reply is ordered after the
            context rebuild"
    (let [listener-id (atom nil)
          listener (atom nil)
          unsubscribed (atom nil)
          completed (atom nil)
          commands (atom [])
          conn {:send! (fn [command]
                         (swap! commands conj command)
                         {:type :response :command :compact :success true
                          :data {:value :started}})
                :subscribe! (fn [id f]
                              (reset! listener-id id)
                              (reset! listener f))
                :unsubscribe! (fn [id] (reset! unsubscribed id))}
          engine {:tui-client conn
                  :tui-state (atom nil)
                  :tui-session (atom nil)}
          callback #(reset! completed %)]
      (is (= :started (ui-client/request-compaction!
                       engine "focus"
                       {:keep-user-turns 2 :on-complete callback})))
      (is (= [{:type :compact :custom-instructions "focus"
               :keep-user-turns 2}]
             @commands))
      (is (fn? @listener) "the completion listener is subscribed")
      (@listener {:type :context-replaced :messages []})
      (is (nil? @completed)
          "the context rebuild alone does not complete the request")
      (@listener {:type :compaction-end :reason :manual
                  :result {:summary "s"}})
      (is (true? @completed))
      (is (= @listener-id @unsubscribed)
          "the one-shot listener removes itself after reporting"))))

(deftest test-no-attached-client-has-no-local-engine-fallback
  (let [engine {:tui-state (atom {:config {:theme "local"} :model "m1"})
                :tui-session (atom {:record {:id "cached"} :dirty? false})
                :config (atom {:theme "local"})
                :model (atom "m1")
                :turn-running? (atom true)
                :request-compaction! (fn [_ _] :started)}]
    (is (nil? (ui-client/config engine)))
    (is (nil? (ui-client/model engine)))
    (is (false? (ui-client/turn-running? engine)))
    (is (false? (ui-client/compacting? engine)))
    (is (nil? (ui-client/session engine)))
    (is (thrown? Exception (ui-client/set-thinking-level! engine :low))
        "a mutation without a connection fails instead of touching the engine")
    (is (thrown? Exception
                 (ui-client/request-compaction! engine "cut" {}))
        "compaction is a protocol command, never a local engine call")))
