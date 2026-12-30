(ns kmet.app.commands.test-auth
  "Hub-owned /login and /logout interaction flows: provider/method
   selection, secret API-key input, OAuth URL/device-code waits, account
   aliases, logout and the models-changed broadcast."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [kmet.test-tmp :as test-tmp]
            [kmet.ai.auth :as ai-auth]
            [kmet.ai.model-config :as model-config]
            [kmet.ai.models :as models]
            [kmet.app.commands :as commands]
            [kmet.app.commands.auth :as auth-commands]
            [kmet.app.config :as cfg]
            [kmet.app.events :as events]
            [kmet.app.protocol :as protocol]
            [kmet.app.session.registry :as registry]
            [kmet.app.session.runtime :as runtime]
            [kmet.app.sessions :as sessions]
            [kmet.app.test-support :as support]
            [kmet.srce.core :as srce]))

(defn- fake-agents []
  {:create! (fn [_ _] {:ctx ::agent-ctx :dispose! (fn [] nil)})
   :dispose! (fn [_] nil)})

(defn- subscriber [id seen]
  {:id id
   :send! (fn [record] (swap! seen conj record))})

(defn- record-in [seen pred]
  (some (fn [record] (when (pred record) record)) @seen))

(defn- interaction-request [seen kind]
  (record-in seen #(and (= :ui-request (:type %))
                        (= kind (:kind %)))))

(defn- models-changed? [record]
  (and (= :session-state-changed (:type record))
       (= :models (:field record))))

(defn- resolved-record [seen id]
  (record-in seen #(and (= :request-resolved (:type %))
                        (= id (:id %)))))

(defn- await-cancel! [interaction]
  (let [signal (:signal interaction)
        cancelled (promise)]
    (add-watch signal ::cancel
               (fn [_ _ _ value] (when value (deliver cancelled true))))
    (when @signal (deliver cancelled true))
    (when (= :timeout (deref cancelled 5000 :timeout))
      (throw (ex-info "Login cancellation was not signalled" {})))
    (throw (ex-info "Login cancelled" {:type :login-cancelled}))))

(defn- with-registry
  "Run F with a fresh session registry, subscribers on s1/s2 and the auth
   commands registered. Redefines the model/config/auth seam for each test."
  [f]
  (let [agent-dir (test-tmp/temp-dir! "test-auth-agent-")
        log (sessions/service (sessions/memory-backend))
        service (registry/service ::scope (fake-agents) log)
        s1 ((:create! service) {:dir "dir-a" :cwd "project-a"})
        s2 ((:create! service) {:dir "dir-b" :cwd "project-b"})
        seen1 (atom [])
        seen2 (atom [])
        _ ((:attach! service) (:id s1) (subscriber "c1" seen1) {:since 0})
        _ ((:attach! service) (:id s2) (subscriber "c2" seen2) {:since 0})]
    (with-redefs [events/on-every (fn [_ _] (fn []))
                  events/emit! (fn [_ _] nil)
                  runtime/turn-running? (constantly false)
                  runtime/compacting? (constantly false)
                  srce/inside? (fn [ctx ancestor] (= ctx ancestor))
                  cfg/get-agent-dir (constantly agent-dir)]
      (try
        (commands/clear-commands!)
        (auth-commands/register-commands!)
        (f {:registry service
            :agent-dir agent-dir
            :s1 s1 :s2 s2
            :seen1 seen1 :seen2 seen2})
        (finally
          (commands/clear-commands!))))))

(defn- execute! [registry session text origin]
  ((:execute-command! registry) (:id session) text :interactive {}
                                {:origin origin}))

(defn- respond! [registry session record answer origin]
  ((:respond! registry) (:id session)
                        {:id (:id record) :answer answer} origin))

(deftest test-api-key-login-uses-a-secret-input-and-broadcasts-models
  (with-registry
    (fn [{:keys [registry s1 seen1 seen2]}]
      (let [provider {:id :test-prov :name "Test Provider"
                      :env-vars ["TEST_PROVIDER_API_KEY"]}
            saved (atom [])
            reloaded (atom 0)]
        (with-redefs [models/get-providers (constantly [provider])
                      models/family-provider (fn [p] p)
                      ai-auth/provider-auth-status
                      (constantly {:configured? false})
                      ai-auth/set-credential!
                      (fn [id key] (swap! saved conj [id key]) {})
                      models/load-models-config!
                      (fn [_] (swap! reloaded inc))]
          (execute! registry s1 "/login test-prov" "c1")
          (is (support/wait-until
               #(some? (interaction-request seen1 :input))))
          (let [request (interaction-request seen1 :input)]
            (is (= true (:secret? request)) "the API key input is secret")
            (is (= :hub (:source request)))
            (is (nil? (protocol/interaction-descriptor-error request)))
            (is (nil? (interaction-request seen2 :input))
                "the initiator flow is not broadcast to another connection")
            (is (true? (respond! registry s1 request {:value "sk-test"} "c1"))))
          (is (support/wait-until #(= [[:test-prov "sk-test"]] @saved)))
          (is (support/wait-until #(pos? @reloaded)))
          (is (support/wait-until
               #(some? (record-in seen1 models-changed?)))
              "the initiating session sees the models state change")
          (is (support/wait-until
               #(some? (record-in seen2 models-changed?)))
              "every session receives the models state change"))))))

(deftest test-login-method-and-provider-selection-steps
  (with-registry
    (fn [{:keys [registry s1 seen1]}]
      (let [provider {:id :both-prov :name "Both Provider"
                      :env-vars ["BOTH_KEY"]
                      :oauth {:name "Both OAuth"
                              :login (fn [_] {:type :oauth :access "a"
                                              :refresh "r" :expires 1})}}
            saved (atom [])
            reloaded (atom 0)]
        (with-redefs [models/get-providers (constantly [provider])
                      models/family-provider (fn [p] p)
                      ai-auth/provider-auth-status
                      (constantly {:configured? false})
                      ai-auth/set-credential!
                      (fn [id key] (swap! saved conj [id key]) {})
                      models/load-models-config! (fn [_] (swap! reloaded inc))]
          (execute! registry s1 "/login" "c1")
          (is (support/wait-until
               #(some? (interaction-request seen1 :select))))
          (let [methods (interaction-request seen1 :select)]
            (is (= [:oauth :api-key]
                   (mapv #(if (map? %) (:value %) %) (:items methods)))
                "the method selector offers subscription and API key")
            (is (true? (respond! registry s1 methods {:value :api-key} "c1"))))
          (is (support/wait-until
               #(> (count (filter (fn [r]
                                    (and (= :ui-request (:type r))
                                         (= :select (:kind r))))
                                  @seen1))
                   1)))
          (let [providers (last (filter #(and (= :ui-request (:type %))
                                              (= :select (:kind %)))
                                        @seen1))]
            (is (some #(= ["both-prov" :api-key] (:value %))
                      (:items providers)))
            (is (true? (respond! registry s1 providers
                                 {:value ["both-prov" :api-key]} "c1"))))
          (is (support/wait-until
               #(some? (interaction-request seen1 :input))))
          (let [key-input (interaction-request seen1 :input)]
            (is (= true (:secret? key-input)))
            (is (true? (respond! registry s1 key-input
                                 {:value "sk-both"} "c1"))))
          (is (support/wait-until #(pos? @reloaded))))))))

(deftest test-oauth-auth-url-wait-and-manual-code-prompt
  (with-registry
    (fn [{:keys [registry s1 seen1]}]
      (let [provider {:id :oauth-prov :name "OAuth Provider"
                      :oauth {:name "OAuth Provider"
                              :login
                              (fn [interaction]
                                ((:notify interaction)
                                 {:type :auth-url
                                  :url "https://auth.example/login"
                                  :instructions "Open the URL"})
                                (let [code ((:prompt interaction)
                                            {:type :manual-code
                                             :message "Paste the code"
                                             :placeholder "http://localhost/cb"})]
                                  {:type :oauth
                                   :access (str "access-" code)
                                   :refresh "refresh"
                                   :expires 1}))}}
            saved (atom [])
            reloaded (atom 0)]
        (with-redefs [models/get-providers (constantly [provider])
                      models/family-provider (fn [p] p)
                      ai-auth/provider-auth-status
                      (constantly {:configured? false})
                      ai-auth/set-oauth-credential!
                      (fn [id cred] (swap! saved conj [id cred]) {})
                      models/load-models-config!
                      (fn [_] (swap! reloaded inc))]
          (execute! registry s1 "/login oauth-prov" "c1")
          (is (support/wait-until
               #(some? (interaction-request seen1 :wait))))
          (let [wait (interaction-request seen1 :wait)]
            (is (= "https://auth.example/login" (:url wait))
                "the browser URL is a cancellable wait descriptor")
            (is (= true (:cancellable? wait)))
            (is (nil? (protocol/interaction-descriptor-error wait)))
            (is (true? (respond! registry s1 wait
                                 {:value :paste-code} "c1"))))
          (is (support/wait-until
               #(some? (interaction-request seen1 :input))))
          (let [input (interaction-request seen1 :input)]
            (is (str/includes? (:message input) "https://auth.example/login"))
            (is (str/includes? (:message input) "Paste the code"))
            (is (true? (respond! registry s1 input
                                 {:value "code-123"} "c1"))))
          (is (support/wait-until
               #(= [[:oauth-prov {:type :oauth
                                  :access "access-code-123"
                                  :refresh "refresh" :expires 1}]]
                   @saved)))
          (is (support/wait-until #(pos? @reloaded))))))))

(deftest test-oauth-device-code-wait-is-dismissed-on-completion
  (with-registry
    (fn [{:keys [registry s1 seen1]}]
      (let [provider {:id :device-prov :name "Device Provider"
                      :oauth {:name "Device Provider"
                              :login
                              (fn [interaction]
                                ((:notify interaction)
                                 {:type :device-code
                                  :user-code "ABC-123"
                                  :verification-uri "https://device.example"
                                  :expires-in-seconds 900})
                                {:type :oauth :access "a"
                                 :refresh "r" :expires 1})}}
            saved (atom [])
            reloaded (atom 0)]
        (with-redefs [models/get-providers (constantly [provider])
                      models/family-provider (fn [p] p)
                      ai-auth/provider-auth-status
                      (constantly {:configured? false})
                      ai-auth/set-oauth-credential!
                      (fn [id cred] (swap! saved conj [id cred]) {})
                      models/load-models-config!
                      (fn [_] (swap! reloaded inc))]
          (execute! registry s1 "/login device-prov" "c1")
          (is (support/wait-until
               #(some? (interaction-request seen1 :wait))))
          (let [wait (interaction-request seen1 :wait)]
            (is (= "ABC-123" (:user-code wait)))
            (is (= "https://device.example" (:verification-url wait)))
            (is (nil? (protocol/interaction-descriptor-error wait)))
            (is (support/wait-until
                 #(some? (resolved-record seen1 (:id wait))))
                "the wait dialog is dismissed when login completes")
            (is (= :resolved (:reason (resolved-record seen1 (:id wait))))))
          (is (support/wait-until #(seq @saved)))
          (is (support/wait-until #(pos? @reloaded))))))))

(deftest test-oauth-wait-cancel-cancels-the-flow
  (with-registry
    (fn [{:keys [registry s1 seen1]}]
      (let [provider {:id :cancel-prov :name "Cancel Provider"
                      :oauth {:name "Cancel Provider"
                              :login
                              (fn [interaction]
                                ((:notify interaction)
                                 {:type :auth-url
                                  :url "https://auth.example/cancel"})
                                (await-cancel! interaction))}}
            saved (atom [])]
        (with-redefs [models/get-providers (constantly [provider])
                      models/family-provider (fn [p] p)
                      ai-auth/provider-auth-status
                      (constantly {:configured? false})
                      ai-auth/set-oauth-credential!
                      (fn [id cred] (swap! saved conj [id cred]) {})]
          (execute! registry s1 "/login cancel-prov" "c1")
          (is (support/wait-until
               #(some? (interaction-request seen1 :wait))))
          (let [wait (interaction-request seen1 :wait)]
            (is (true? (respond! registry s1 wait {:value :cancel} "c1"))))
          (is (support/wait-until #(empty? ((:flows registry) (:id s1)))))
          (is (empty? @saved) "cancelling the wait saves no credential"))))))

(deftest test-account-alias-declaration-then-login
  (with-registry
    (fn [{:keys [registry agent-dir s1 seen1]}]
      (let [base {:id :base-prov :name "Base Provider"
                  :env-vars ["BASE_API_KEY"]}
            alias-provider (atom nil)
            added (atom [])
            saved (atom [])
            reloaded (atom 0)]
        (with-redefs [models/get-providers
                      (fn [] (cond-> [base] @alias-provider (conj @alias-provider)))
                      models/family-provider (fn [p] p)
                      models/get-provider
                      (fn [id]
                        (cond
                          (= id :base-prov) base
                          (and @alias-provider
                               (= id (:id @alias-provider))) @alias-provider))
                      model-config/get-account (constantly nil)
                      model-config/add-account!
                      (fn [id account dir]
                        (swap! added conj [id account dir])
                        (reset! alias-provider
                                {:id id :name "Base Provider (work)"
                                 :base-provider :base-prov
                                 :env-vars ["BASE_API_KEY"]})
                        (str agent-dir "/models.edn"))
                      models/get-model-config-error (constantly nil)
                      ai-auth/provider-auth-status
                      (constantly {:configured? false})
                      ai-auth/set-credential!
                      (fn [id key] (swap! saved conj [id key]) {})
                      models/load-models-config!
                      (fn [_] (swap! reloaded inc))]
          (execute! registry s1 "/login base-prov#work" "c1")
          (is (support/wait-until
               #(= [[:base-prov#work {:provider :base-prov} agent-dir]]
                   @added))
              "the alias is declared in the hub models.edn")
          (is (support/wait-until
               #(some? (interaction-request seen1 :input))))
          (let [input (interaction-request seen1 :input)]
            (is (= true (:secret? input)))
            (is (true? (respond! registry s1 input
                                 {:value "sk-work"} "c1"))))
          (is (support/wait-until
               #(= [[:base-prov#work "sk-work"]] @saved)))
          (is (support/wait-until #(pos? @reloaded))))))))

(deftest test-logout-selects-a-stored-credential-and-broadcasts
  (with-registry
    (fn [{:keys [registry s1 seen1 seen2]}]
      (let [removed (atom [])
            reloaded (atom 0)]
        (with-redefs [ai-auth/get-credentials
                      (constantly {:oauth-prov {:type :oauth
                                                :access "a" :refresh "r"
                                                :expires 1}
                                   :key-prov {:key "k"}})
                      models/get-provider
                      (fn [id]
                        (case id
                          :oauth-prov {:id id :name "OAuth Provider"}
                          :key-prov {:id id :name "Key Provider"}
                          nil))
                      ai-auth/remove-credential!
                      (fn [id] (swap! removed conj id) {})
                      models/load-models-config!
                      (fn [_] (swap! reloaded inc))]
          (execute! registry s1 "/logout" "c1")
          (is (support/wait-until
               #(some? (interaction-request seen1 :select))))
          (let [select (interaction-request seen1 :select)]
            (is (= #{"oauth-prov" "key-prov"}
                   (set (map #(first (:value %)) (:items select)))))
            (is (true? (respond! registry s1 select
                                 {:value ["oauth-prov" :oauth]} "c1"))))
          (is (support/wait-until #(= [:oauth-prov] @removed)))
          (is (support/wait-until #(pos? @reloaded)))
          (is (support/wait-until
               #(some? (record-in seen1 models-changed?))))
          (is (support/wait-until
               #(some? (record-in seen2 models-changed?)))))))))

(deftest test-logout-with-an-explicit-provider-removes-it-directly
  (with-registry
    (fn [{:keys [registry s1 seen1]}]
      (let [removed (atom [])
            reloaded (atom 0)]
        (with-redefs [ai-auth/get-credentials
                      (constantly {:key-prov {:key "k"}})
                      models/get-provider
                      (fn [id] (when (= id :key-prov)
                                 {:id id :name "Key Provider"}))
                      ai-auth/remove-credential!
                      (fn [id] (swap! removed conj id) {})
                      models/load-models-config!
                      (fn [_] (swap! reloaded inc))]
          (execute! registry s1 "/logout key-prov" "c1")
          (is (support/wait-until #(= [:key-prov] @removed)))
          (is (support/wait-until #(pos? @reloaded)))
          (is (not-any? #(= :ui-request (:type %)) @seen1)
              "removing a named provider needs no interaction"))))))

(deftest test-login-cancel-cancels-the-active-flow
  (with-registry
    (fn [{:keys [registry s1 seen1]}]
      (let [provider {:id :cancel-cmd-prov :name "Cancel Cmd Provider"
                      :oauth {:name "Cancel Cmd Provider"
                              :login
                              (fn [interaction]
                                ((:notify interaction)
                                 {:type :auth-url
                                  :url "https://auth.example/cancel-cmd"})
                                (await-cancel! interaction))}}]
        (with-redefs [models/get-providers (constantly [provider])
                      models/family-provider (fn [p] p)
                      ai-auth/provider-auth-status
                      (constantly {:configured? false})
                      ai-auth/set-oauth-credential! (fn [_ _] {})]
          (execute! registry s1 "/login cancel-cmd-prov" "c1")
          (is (support/wait-until
               #(some? (interaction-request seen1 :wait))))
          (let [wait (interaction-request seen1 :wait)]
            (execute! registry s1 "/login cancel" "c1")
            (is (support/wait-until #(empty? ((:flows registry) (:id s1)))))
            (is (support/wait-until
                 #(some? (resolved-record seen1 (:id wait)))))
            (is (= :cancelled
                   (:reason (resolved-record seen1 (:id wait)))))))))))

(deftest oauth-progress-records-use-login-dialog-stream
  (with-registry
    (fn [{:keys [registry s1 seen1]}]
      (let [provider {:id :progress-prov :name "Progress Provider"
                      :oauth {:name "Progress Provider"
                              :login
                              (fn [interaction]
                                ((:notify interaction)
                                 {:type :info :message "Checking configuration..."})
                                ((:notify interaction)
                                 {:type :progress :message "Polling..."})
                                {:type :oauth :access "a"
                                 :refresh "r" :expires 1})}}]
        (with-redefs [models/get-providers (constantly [provider])
                      models/family-provider (fn [p] p)
                      ai-auth/provider-auth-status
                      (constantly {:configured? false})
                      ai-auth/set-oauth-credential! (fn [_ _] {})
                      models/load-models-config! (fn [_] nil)]
          (execute! registry s1 "/login progress-prov" "c1")
          (is (support/wait-until
               #(= 2 (count (filter (fn [r]
                                      (and (= :ui-request (:type r))
                                           (= :login-progress (:method r))))
                                    @seen1)))))
          (let [records (filterv (fn [r]
                                   (and (= :ui-request (:type r))
                                        (= :login-progress (:method r))))
                                 @seen1)]
            (is (= [[:info "Checking configuration..."]
                    [:progress "Polling..."]]
                   (mapv (juxt :login-kind :message) records)))
            (is (not-any? (fn [r]
                            (and (= :ui-request (:type r))
                                 (= :chat-info (:method r))
                                 (contains? #{"Checking configuration..."
                                              "Polling..."}
                                            (:content r))))
                          @seen1)
                "progress lines do not fall back to chat-info records")))))))
