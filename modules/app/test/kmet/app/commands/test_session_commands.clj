(ns kmet.app.commands.test-session-commands
  "Hub-owned session-affecting commands: registration, session moves,
   interaction flows and the hub catalog."
  (:require [clojure.string :as str]
            [clojure.test :as t :refer [deftest is]]
            [kmet.ai.models :as models]
            [kmet.app.commands :as commands]
            [kmet.app.commands.builtins :as builtins]
            [kmet.app.compaction :as agent-compact]
            [kmet.app.config :as cfg]
            [kmet.app.session.core :as session]
            [kmet.app.share :as share]
            [kmet.app.session.registry :as registry]
            [kmet.app.session.runtime :as runtime]
            [kmet.app.test-support :as support]
            [kmet.srce.core :as srce]
            [kmet.test-tmp :as test-tmp]
            [kmet.test-utils :as tu]))

(t/use-fixtures :once support/with-composition)
(t/use-fixtures :each tu/with-clean-app-registries)

(defn- make-registry [ctx]
  (or (srce/get ctx :sessionRegistry)
      (registry/service ctx
                        (srce/get ctx :agents)
                        (srce/get ctx :sessions)
                        {:projections (srce/get ctx :projections)})))

(defn- subscriber [id seen]
  {:id id :send! (fn [record] (swap! seen conj record))})

(defn- wait-for [pred]
  (support/wait-until pred 5000))

(defn- chat-info-content [seen]
  (->> @seen
       (filter #(and (= :ui-request (:type %)) (= :chat-info (:method %))))
       (mapv #(str (:label %) " " (:content %)))))

(deftest hub-session-commands-registered-with-hub-scope
  (builtins/register-hub-commands! (constantly (support/composition-ctx)))
  (doseq [name ["new" "resume" "fork" "clone" "tree" "import" "share"
                "session" "settings" "model" "thinking" "scoped-models"
                "tools" "config" "followup" "reload" "login" "logout"]]
    (let [cmd (commands/find-command name :interactive)]
      (is (some? cmd) (str "/" name " registered"))
      (is (= :hub (:scope cmd)) (str "/" name " is hub-owned"))))
  (doseq [name ["help" "hotkeys" "quit" "copy" "theme"]]
    (let [cmd (commands/find-command name :interactive)]
      (is (or (nil? cmd) (= :frontend (:scope cmd)))
          (str "/" name " stays client-side")))))

(deftest session-command-reports-session-info
  (let [ctx (support/composition-ctx)
        reg (make-registry ctx)
        dir (test-tmp/temp-dir! "hub-cmd-session-")
        s ((:create! reg) {:dir dir :cwd dir})
        seen (atom [])]
    (builtins/register-hub-commands! (constantly ctx))
    ((:attach! reg) (:id s) (subscriber "c1" seen) {:since 0})
    ((:execute-command! reg) (:id s) "/session" :interactive {} {:origin "c1"})
    (is (some #(str/includes? % "Session Info") (chat-info-content seen)))))

(deftest clone-moves-the-session-on-the-hub
  (let [ctx (support/composition-ctx)
        reg (make-registry ctx)
        dir (test-tmp/temp-dir! "hub-cmd-clone-")
        s ((:create! reg) {:dir dir :cwd dir})
        seen (atom [])]
    (session/append-entry s {:role :user :content "hello"})
    (session/append-entry s {:role :assistant :content "hi"})
    (builtins/register-hub-commands! (constantly ctx))
    ((:attach! reg) (:id s) (subscriber "c1" seen) {:since 0})
    ((:execute-command! reg) (:id s) "/clone" :interactive {} {:origin "c1"})
    (is (wait-for (fn []
                    (some (fn [r]
                            (and (= :ui-request (:type r))
                                 (= :chat-info (:method r))
                                 (str/includes? (str (:content r))
                                                "Cloned to new session")))
                          @seen)))
        "clone reports the new session")))

(deftest new-moves-the-session-on-the-hub
  (let [ctx (support/composition-ctx)
        reg (make-registry ctx)
        dir (test-tmp/temp-dir! "hub-cmd-new-")
        s ((:create! reg) {:dir dir :cwd dir})
        seen (atom [])]
    (builtins/register-hub-commands! (constantly ctx))
    ((:attach! reg) (:id s) (subscriber "c1" seen) {:since 0})
    ((:execute-command! reg) (:id s) "/new" :interactive {} {:origin "c1"})
    (is (wait-for (fn [] (some (fn [r] (and (= :stream-gap (:type r))
                                            (:reset? r)))
                               @seen)))
        "the move publishes a reset gap")))

(defn- new-session! [ctx dir & [seed?]]
  (let [reg (make-registry ctx)
        s ((:create! reg) {:dir dir :cwd dir})]
    (when seed?
      (session/append-entry s {:role :user :content "hello"})
      (session/append-entry s {:role :assistant :content "hi"}))
    [reg s]))

(defn- attach! [reg s seen]
  ((:attach! reg) (:id s) (subscriber "c1" seen) {:since 0}))

(defn- respond! [reg session-id request answer]
  (let [answer (cond
                 (and (map? answer)
                      (or (contains? answer :value)
                          (contains? answer :values)
                          (contains? answer :confirmed)
                          (contains? answer :cancelled)))
                 answer
                 (= :select (:kind request)) {:value answer}
                 (= :form (:kind request)) {:values answer}
                 (= :confirm (:kind request)) {:value answer}
                 :else {:value answer})]
    ((:respond! reg) session-id {:id (:id request) :answer answer} "c1")))

(defn- interaction-request! [_reg _session-id seen]
  (when (support/wait-until
         (fn [] (some (fn [r]
                        (and (= :ui-request (:type r)) (:kind r)))
                      @seen)) 5000)
    (some (fn [r] (when (and (= :ui-request (:type r)) (:kind r)) r)) @seen)))

(deftest model-arg-switches-through-hub
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-model-")
        [reg s] (new-session! ctx dir)
        seen (atom [])
        m1 {:provider :test-prov :id "m1" :name "Model 1" :reasoning true}
        m2 {:provider :test-prov :id "m2" :name "Model 2" :reasoning true}
        saved (atom [])]
    (builtins/register-hub-commands! (constantly ctx))
    (attach! reg s seen)
    (with-redefs [models/get-available (constantly [m1 m2])
                  runtime/scoped-models (constantly [])
                  models/get-model (fn [p id]
                                     (when (= p :test-prov)
                                       (some #(when (= id (:id %)) %) [m1 m2])))
                  models/valid-thinking-level? (constantly true)
                  models/get-supported-thinking-levels (constantly [:off :high])
                  cfg/set-default-model! (fn [p id] (swap! saved conj [p id]))]
      ((:execute-command! reg) (:id s) "/model test-prov/m2" :interactive {} {:origin "c1"})
      (is (= "m2" (runtime/model ((:handle reg) (:id s)))))
      (is (= [[:test-prov "m2"]] @saved) "the hub persists the selected model"))))

(deftest model-bare-opens-a-hub-select
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-model-select-")
        [reg s] (new-session! ctx dir)
        seen (atom [])
        m1 {:provider :test-prov :id "m1" :name "Model 1" :reasoning true}
        m2 {:provider :test-prov :id "m2" :name "Model 2" :reasoning true}]
    (builtins/register-hub-commands! (constantly ctx))
    (attach! reg s seen)
    (with-redefs [models/get-available (constantly [m1 m2])
                  runtime/scoped-models (constantly [])
                  models/get-model (fn [p id] (when (= p :test-prov)
                                                (some #(when (= id (:id %)) %) [m1 m2])))
                  cfg/set-default-model! (fn [_ _] nil)]
      ((:execute-command! reg) (:id s) "/model" :interactive {} {:origin "c1"})
      (let [req (interaction-request! reg (:id s) seen)]
        (is (= :select (:kind req)))
        (respond! reg (:id s) req "test-prov/m2")
        (is (support/wait-until #(some (fn [r]
                                         (and (= :ui-request (:type r))
                                              (str/includes? (str (:content r)) "Switched to test-prov/m2")))
                                       @seen)))))))

(deftest thinking-arg-sets-level-and-persists
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-thinking-")
        [reg s] (new-session! ctx dir)
        seen (atom [])
        saved (atom [])]
    (builtins/register-hub-commands! (constantly ctx))
    (attach! reg s seen)
    (with-redefs [runtime/model-record (constantly {:provider :test-prov :id "m1" :reasoning true})
                  models/get-supported-thinking-levels (constantly [:off :high])
                  cfg/save-setting! (fn [path v] (swap! saved conj [path v]))]
      ((:execute-command! reg) (:id s) "/thinking high" :interactive {} {:origin "c1"})
      (is (= :high (runtime/thinking-level ((:handle reg) (:id s)))))
      (is (= [[[:thinking] :high]] @saved)))))

(deftest scoped-models-form-updates-session-models
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-scoped-")
        [reg s] (new-session! ctx dir)
        seen (atom [])
        m1 {:provider :test-prov :id "m1" :name "Model 1" :reasoning true}
        m2 {:provider :test-prov :id "m2" :name "Model 2" :reasoning true}]
    (builtins/register-hub-commands! (constantly ctx))
    (attach! reg s seen)
    (with-redefs [models/get-available (constantly [m1 m2])]
      ((:execute-command! reg) (:id s) "/scoped-models" :interactive {} {:origin "c1"})
      (let [req (interaction-request! reg (:id s) seen)]
        (is (= :form (:kind req)))
        (respond! reg (:id s) req
                  {:values {"test-prov/m1" true "test-prov/m2" false}
                   :action :apply})
        (is (support/wait-until #(= ["test-prov/m1"]
                                    (runtime/scoped-models ((:handle reg) (:id s))))))))))

(deftest tools-form-sets-active-tools
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-tools-")
        [reg s] (new-session! ctx dir)
        seen (atom [])
        table {:read {:name "read" :description "read"}
               :bash {:name "bash" :description "run"}}
        set-tools (atom nil)]
    (builtins/register-hub-commands! (constantly ctx))
    (attach! reg s seen)
    (with-redefs [runtime/tool-table (constantly table)
                  runtime/enabled-tool-names (constantly #{"read" "bash"})
                  runtime/set-active-tools! (fn [_ names] (reset! set-tools (vec names)))]
      ((:execute-command! reg) (:id s) "/tools" :interactive {} {:origin "c1"})
      (let [req (interaction-request! reg (:id s) seen)]
        (is (= :form (:kind req)))
        (respond! reg (:id s) req
                  {:values {"read" true "bash" false} :action :apply})
        (is (support/wait-until #(= ["read"] @set-tools)))))))

(deftest share-runs-on-the-hub-and-reports-the-url
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-share-")
        [reg s] (new-session! ctx dir true)
        seen (atom [])]
    (builtins/register-hub-commands! (constantly ctx))
    (attach! reg s seen)
    (with-redefs [share/share-html! (fn [_] {:url "https://gist.example/abc"})]
      ((:execute-command! reg) (:id s) "/share" :interactive {} {:origin "c1"})
      (is (support/wait-until
           (fn [] (some (fn [r]
                          (and (= :ui-request (:type r))
                               (str/includes? (str (:content r))
                                              "Share URL: https://gist.example/abc")))
                        @seen)))))))

(deftest resume-flow-switches-the-session
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-resume-")
        cwd (test-tmp/temp-dir! "hub-cmd-resume-cwd-")
        sessions-dir (session/session-dir-for-cwd dir cwd)
        target (session/create-session sessions-dir {:cwd cwd})]
    (session/append-entry target {:role :user :content "stored"})
    (session/append-entry target {:role :assistant :content "reply"})
    (let [reg (make-registry ctx)
          s ((:create! reg) {:dir dir :cwd cwd})
          seen (atom [])]
      (builtins/register-hub-commands! (constantly ctx))
      (attach! reg s seen)
      (with-redefs [cfg/get-session-dir (constantly dir)]
        ((:execute-command! reg) (:id s) "/resume" :interactive {} {:origin "c1"})
        (let [req (interaction-request! reg (:id s) seen)]
          (is (= :select (:kind req)))
          (respond! reg (:id s) req (:file target))
          (is (support/wait-until
               (fn [] (some (fn [r] (and (= :stream-gap (:type r)) (:reset? r)))
                            @seen))))
          (is (support/wait-until
               (fn [] (some (fn [r]
                              (and (= :ui-request (:type r))
                                   (str/includes? (str (:content r)) "Resumed session")))
                            @seen)))))))))

(deftest fork-flow-moves-to-the-fork
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-fork-")
        [reg s] (new-session! ctx dir true)
        seen (atom [])]
    (builtins/register-hub-commands! (constantly ctx))
    (attach! reg s seen)
    ((:execute-command! reg) (:id s) "/fork" :interactive {} {:origin "c1"})
    (let [req (interaction-request! reg (:id s) seen)]
      (is (= :select (:kind req)))
      (let [value (-> req :items first :value)]
        (respond! reg (:id s) req value)
        (is (support/wait-until
             (fn [] (some (fn [r] (and (= :stream-gap (:type r)) (:reset? r)))
                          @seen))))))))

(deftest tree-flow-branches-the-session
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-tree-")
        [reg s] (new-session! ctx dir true)
        seen (atom [])
        user-entry (first (filter #(= :user (:role %)) @(:entries s)))]
    (builtins/register-hub-commands! (constantly ctx))
    (attach! reg s seen)
    (with-redefs [cfg/get-branch-summary-settings-live (constantly {:skip-prompt true})]
      ((:execute-command! reg) (:id s) "/tree" :interactive {} {:origin "c1"})
      (let [req (interaction-request! reg (:id s) seen)]
        (is (= :select (:kind req)))
        (respond! reg (:id s) req (:id user-entry))
        (is (support/wait-until
             (fn [] (= (:parent-id user-entry) @(:leaf-id s)))))))))

(deftest import-confirms-and-switches-to-the-imported-session
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-import-")
        cwd (test-tmp/temp-dir! "hub-cmd-import-cwd-")
        src-dir (test-tmp/temp-dir! "hub-cmd-import-src-")
        source (session/create-session src-dir {:cwd cwd})]
    (session/append-entry source {:role :user :content "stored"})
    (session/append-entry source {:role :assistant :content "reply"})
    (let [reg (make-registry ctx)
          s ((:create! reg) {:dir dir :cwd dir})
          seen (atom [])]
      (builtins/register-hub-commands! (constantly ctx))
      (attach! reg s seen)
      ((:execute-command! reg) (:id s) (str "/import " (:file source))
                               :interactive {} {:origin "c1"})
      (let [req (interaction-request! reg (:id s) seen)]
        (is (= :confirm (:kind req)))
        (respond! reg (:id s) req true)
        (is (support/wait-until
             (fn [] (some (fn [r]
                            (and (= :stream-gap (:type r)) (:reset? r)
                                 (= (:id source) (:session r))))
                          @seen))))
        (is (support/wait-until
             (fn [] (some (fn [r]
                            (and (= :ui-request (:type r))
                                 (str/includes? (str (:content r))
                                                "Session imported from:")))
                          @seen))))))))

(deftest thinking-bare-opens-a-select-and-applies-session-only
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-thinking-select-")
        [reg s] (new-session! ctx dir)
        seen (atom [])]
    (builtins/register-hub-commands! (constantly ctx))
    (attach! reg s seen)
    (with-redefs [runtime/model-record (constantly {:provider :test-prov :id "m1" :reasoning true})
                  models/get-supported-thinking-levels (constantly [:off :high])
                  cfg/save-setting! (fn [& _] (throw (ex-info "must not persist" {})))]
      ((:execute-command! reg) (:id s) "/thinking" :interactive {} {:origin "c1"})
      (let [req (interaction-request! reg (:id s) seen)]
        (is (= :select (:kind req)))
        (respond! reg (:id s) req :high)
        (is (support/wait-until #(= :high (runtime/thinking-level ((:handle reg) (:id s))))))))))

(deftest followup-routes-through-the-hub
  (builtins/register-hub-commands! (constantly (support/composition-ctx)))
  (let [cmd (:handler (commands/find-command "followup"))
        calls (atom [])
        ui (atom [])
        ctx {:runtime :rt
             :ui {:info (fn [l c] (swap! ui conj [:info l c]))
                  :warning (fn [m] (swap! ui conj [:warning m]))
                  :status (fn [m] (swap! ui conj [:status m]))}
             :hub {:call (fn [op & args] (swap! calls conj (into [op] args)))}}]
    (with-redefs [runtime/compacting? (constantly false)
                  runtime/turn-running? (constantly true)]
      (cmd ctx "do it later"))
    (is (= [[:send! "do it later" {:target :next-turn}]] @calls))
    (is (= [[:status "Queued follow-up message"]] @ui))
    (reset! calls [])
    (reset! ui [])
    (cmd ctx "  ")
    (is (= [[:info "Follow-up" "Usage: /followup <message>"]] @ui))
    (reset! calls [])
    (with-redefs [runtime/compacting? (constantly false)
                  runtime/turn-running? (constantly false)]
      (cmd ctx "/skill:demo")
      (cmd ctx "plain text"))
    (is (= [[:submit! "/skill:demo" {:expand? true}]
            [:submit! "plain text" {}]]
           @calls))
    (reset! calls [])
    (reset! ui [])
    (with-redefs [runtime/compacting? (constantly false)
                  runtime/turn-running? (constantly false)]
      (cmd ctx "/copy"))
    (is (= [[:warning "/copy is a local view command and cannot run as a follow-up."]]
           @ui))
    (is (empty? @calls) "local view commands are not submitted to the hub")))

(deftest settings-form-applies-and-saves-hub-state
  (builtins/register-hub-commands! (constantly (support/composition-ctx)))
  (let [cmd (:handler (commands/find-command "settings"))
        calls (atom [])
        saved (atom [])
        values (atom nil)
        ctx {:runtime :rt
             :ui {:info (fn [& _] nil)
                  :warning (fn [& _] nil)}
             :interaction {:start! (fn [run]
                                     (run {:ask! (fn [_] {:reason :answered
                                                          :answer {:values @values
                                                                   :action :submit}
                                                          :value @values})}))}
             :hub {:session (constantly nil)
                   :config (fn [] {:thinking-mode :visible
                                   :auto-compact true})
                   :call (fn [op & args] (swap! calls conj (into [op] args)))
                   :save-setting! (fn [path value]
                                    (swap! saved conj [path value]))}}]
    (with-redefs [runtime/model-record (constantly {:provider :p :id "m" :reasoning true})
                  runtime/run-options (constantly {:auto-compact true
                                                   :block-images false
                                                   :eval-only false
                                                   :steering-mode :all
                                                   :follow-up-mode :one-at-a-time
                                                   :thinking-loop-guard-enabled false})
                  runtime/thinking-level (constantly :off)
                  cfg/get-retry-settings (constantly {:enabled true :max-retries 3
                                                      :base-delay-ms 1000
                                                      :max-agent-delay-ms 30000})
                  cfg/get-loop-guard-settings (constantly {:enabled true :threshold 3})]
      (reset! values {:auto-compact false :thinking-mode :hidden})
      (cmd ctx "")
      (is (= [[:set-auto-compaction! false]] @calls))
      (is (some #(= [[:auto-compact] false] %) @saved))
      (is (some #(= [[:thinking-mode] :hidden] %) @saved)))))

(deftest config-form-writes-resource-scope-changes
  (builtins/register-hub-commands! (constantly (support/composition-ctx)))
  (let [cmd (:handler (commands/find-command "config"))
        writes (atom [])
        values (atom nil)
        view {:available [{:type :skill :name "demo" :display-name "Demo"
                           :global? false :project-state :inherit}]
              :unavailable {:global [{:type :prompt :name "old"
                                      :display-name "Old"}]
                            :project []}}
        ctx {:ui {:info (fn [& _] nil)
                  :warning (fn [& _] nil)}
             :interaction {:start! (fn [run]
                                     (run {:ask! (fn [_] {:reason :answered
                                                          :answer {:values @values
                                                                   :action :submit}
                                                          :value @values})}))}
             :hub {:resources-view (constantly view)
                   :set-resource! (fn [spec] (swap! writes conj spec))}}]
    (reset! values {"global|skill|demo" true
                    "project|skill|demo" :enabled
                    "global|forget|prompt|old" true})
    (cmd ctx "")
    (is (= #{{:scope :global :kind :skill :name "demo" :value true}
             {:scope :project :kind :skill :name "demo" :value :enabled}
             {:scope :global :kind :prompt :name "old" :value :inherit}}
           (set @writes)))))

(deftest tree-flow-summarizes-the-abandoned-branch
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-tree-summary-")
        [reg s] (new-session! ctx dir true)
        seen (atom [])
        user-entry (first (filter #(= :user (:role %)) @(:entries s)))]
    (builtins/register-hub-commands! (constantly ctx))
    (attach! reg s seen)
    (with-redefs [cfg/get-branch-summary-settings-live (constantly {:skip-prompt false})
                  agent-compact/generate-branch-summary
                  (fn [_ _ _ _ _] {:summary "abandoned summary" :usage {}})]
      ((:execute-command! reg) (:id s) "/tree" :interactive {} {:origin "c1"})
      (let [req (interaction-request! reg (:id s) seen)]
        (is (= :select (:kind req)))
        (respond! reg (:id s) req (:id user-entry))
        (let [second-req (when (support/wait-until
                                (fn [] (some (fn [r]
                                               (when (and (= :ui-request (:type r))
                                                          (= :select (:kind r))
                                                          (not= (:id r) (:id req)))
                                                 r))
                                             @seen)))
                           (some (fn [r]
                                   (when (and (= :ui-request (:type r))
                                              (= :select (:kind r))
                                              (not= (:id r) (:id req)))
                                     r))
                                 @seen))]
          (is (some? second-req) "the summary prompt opens")
          (is (true? (respond! reg (:id s) second-req :summarize)))
          (is (support/wait-until
               (fn [] (some (fn [entry]
                              (and (= :branch-summary (:role entry))
                                   (= "abandoned summary" (:summary entry))))
                            @(:entries s))))))))))

(deftest share-maps-hub-results-to-messages
  (builtins/register-hub-commands! (constantly (support/composition-ctx)))
  (let [cmd (:handler (commands/find-command "share"))
        messages (atom [])]
    (doseq [[result expected]
            [[{:status :not-installed}
              "GitHub CLI (gh) is not installed. Install it from https://cli.github.com/"]
             [{:status :not-logged-in}
              "GitHub CLI is not logged in. Run 'gh auth login' first."]
             [{:status :timed-out}
              "GitHub CLI did not respond (timed out)."]
             [{:error "boom"} "Failed to create gist: boom"]
             [{:url "https://gist.example"} "Share URL: https://gist.example"]]]
      (reset! messages [])
      (with-redefs [share/share-html! (fn [_] result)]
        (cmd {:ui {:info (fn [_ content] (swap! messages conj content))
                   :warning (fn [& _] nil)}
              :interaction {:start! (fn [_opts run] (run {:signal (atom false)}))}
              :hub {:session (constantly {:id "s"})
                    :render-html! (constantly "<html></html>")}}
             ""))
      (is (= [expected] @messages) (str "result " result)))))

(deftest resume-refuses-a-recorded-cwd-outside-allowed-roots
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-resume-trust-")
        cwd (test-tmp/temp-dir! "hub-cmd-resume-trust-cwd-")
        sessions-dir (session/session-dir-for-cwd dir cwd)
        target (session/create-session sessions-dir {:cwd cwd})]
    (session/append-entry target {:role :user :content "stored"})
    (session/append-entry target {:role :assistant :content "reply"})
    (let [reg (make-registry ctx)
          s ((:create! reg) {:dir dir :cwd cwd})
          seen (atom [])]
      (builtins/register-hub-commands! (constantly ctx))
      (attach! reg s seen)
      (with-redefs [cfg/get-session-dir (constantly dir)]
        ((:execute-command! reg) (:id s) "/resume" :interactive
                                 {:trusted? false :dir dir :allowed-roots [dir] :cwd cwd}
                                 {:origin "c1"})
        (let [req (interaction-request! reg (:id s) seen)]
          (is (= :select (:kind req)))
          (respond! reg (:id s) req (:file target))
          (is (support/wait-until
               #(some (fn [r]
                        (and (= :ui-request (:type r))
                             (= :notify (:method r))
                             (str/includes? (str (:message r)) "outside")))
                      @seen))
              "the recorded cwd outside allowed roots is refused"))))))

(deftest tree-cancel-leaves-the-branch-unchanged
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-tree-cancel-")
        [reg s] (new-session! ctx dir true)
        seen (atom [])
        user-entry (first (filter #(= :user (:role %)) @(:entries s)))
        leaf-before @(:leaf-id s)]
    (builtins/register-hub-commands! (constantly ctx))
    (attach! reg s seen)
    (with-redefs [cfg/get-branch-summary-settings-live (constantly {:skip-prompt false})]
      ((:execute-command! reg) (:id s) "/tree" :interactive {} {:origin "c1"})
      (let [req (interaction-request! reg (:id s) seen)]
        (is (= :select (:kind req)))
        (respond! reg (:id s) req (:id user-entry))
        (let [second-req (when (support/wait-until
                                (fn [] (some (fn [r]
                                               (when (and (= :ui-request (:type r))
                                                          (= :select (:kind r))
                                                          (not= (:id r) (:id req)))
                                                 r))
                                             @seen)))
                           (some (fn [r]
                                   (when (and (= :ui-request (:type r))
                                              (= :select (:kind r))
                                              (not= (:id r) (:id req)))
                                     r))
                                 @seen))]
          (is (some? second-req))
          (is (true? (respond! reg (:id s) second-req
                               {:cancelled true :value nil})))
          (is (support/wait-until
               #(some (fn [r]
                        (and (= :request-resolved (:type r))
                             (= (:id second-req) (:id r))))
                      @seen)))
          (is (= leaf-before @(:leaf-id s))
              "cancelling the summary prompt leaves the branch alone"))))))

(deftest share-refuses-while-a-share-flow-is-active
  (builtins/register-hub-commands! (constantly (support/composition-ctx)))
  (let [cmd (:handler (commands/find-command "share"))
        messages (atom [])
        started (atom false)]
    (cmd {:ui {:info (fn [_ content] (swap! messages conj content))
               :warning (fn [& _] nil)}
          :interaction {:flows (fn [] [{:kind :share}])
                        :start! (fn [& _] (reset! started true))}
          :hub {:session (constantly {:id "s"})
                :render-html! (constantly "<html></html>")}}
         "")
    (is (false? @started))
    (is (= ["A share is already in progress."] @messages))))

(deftest import-refuses-a-recorded-cwd-outside-allowed-roots
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-import-trust-")
        cwd (test-tmp/temp-dir! "hub-cmd-import-trust-cwd-")
        sessions-dir (session/session-dir-for-cwd dir cwd)
        target (session/create-session sessions-dir {:cwd cwd})]
    (session/append-entry target {:role :user :content "stored"})
    (session/append-entry target {:role :assistant :content "reply"})
    (let [reg (make-registry ctx)
          s ((:create! reg) {:dir dir :cwd dir})
          seen (atom [])]
      (builtins/register-hub-commands! (constantly ctx))
      (attach! reg s seen)
      ((:execute-command! reg) (:id s) (str "/import " (:file target)) :interactive
                               {:trusted? false :dir dir :allowed-roots [dir] :cwd cwd}
                               {:origin "c1"})
      (is (support/wait-until
           #(some (fn [r]
                    (and (= :ui-request (:type r))
                         (= :notify (:method r))
                         (str/includes? (str (:message r)) "outside")))
                  @seen))
          "the recorded cwd outside allowed roots is refused"))))

(deftest new-refuses-a-folder-outside-allowed-roots
  (let [ctx (support/composition-ctx)
        reg (make-registry ctx)
        dir (test-tmp/temp-dir! "hub-cmd-new-trust-")
        outside (test-tmp/temp-dir! "hub-cmd-new-trust-out-")
        s ((:create! reg) {:dir dir :cwd dir})
        old-id (:id s)
        seen (atom [])]
    (builtins/register-hub-commands! (constantly ctx))
    (attach! reg s seen)
    ((:execute-command! reg) (:id s) (str "/new " outside) :interactive
                             {:trusted? false :dir dir :allowed-roots [dir] :cwd dir}
                             {:origin "c1"})
    (is (support/wait-until
         #(some (fn [r]
                  (and (= :ui-request (:type r))
                       (= :notify (:method r))
                       (str/includes? (str (:message r)) "outside")))
                @seen))
        "the folder outside allowed roots is refused")
    (is (= old-id (:id ((:session reg) old-id)))
        "the active session is unchanged")
    (is (not (some #(str/includes? % "Started a new session")
                   (chat-info-content seen)))
        "no success message follows the refused folder")))

(deftest tree-filter-mode-filters-hub-select-items
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-tree-filter-")
        [reg s] (new-session! ctx dir true)
        seen (atom [])
        user-entry (first (filter #(= :user (:role %)) @(:entries s)))]
    (builtins/register-hub-commands! (constantly ctx))
    (attach! reg s seen)
    (with-redefs [cfg/get-tree-filter-mode (constantly :user-only)]
      ((:execute-command! reg) (:id s) "/tree" :interactive {} {:origin "c1"})
      (let [req (interaction-request! reg (:id s) seen)]
        (is (= :select (:kind req)))
        (is (= [(:id user-entry)] (mapv :value (:items req)))
            "user-only hides the assistant and bookkeeping rows")))))

(deftest import-with-missing-cwd-confirms-then-prompts
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-import-missing-")
        missing (str (test-tmp/temp-dir! "hub-cmd-import-missing-cwd-") "/gone")
        sessions-dir (session/session-dir-for-cwd dir dir)
        target (session/create-session sessions-dir {:cwd missing})]
    (session/append-entry target {:role :user :content "stored"})
    (session/append-entry target {:role :assistant :content "reply"})
    (let [reg (make-registry ctx)
          s ((:create! reg) {:dir dir :cwd dir})
          seen (atom [])]
      (builtins/register-hub-commands! (constantly ctx))
      (attach! reg s seen)
      ((:execute-command! reg) (:id s) (str "/import " (:file target)) :interactive
                               {:cwd dir} {:origin "c1"})
      (let [confirm-req (interaction-request! reg (:id s) seen)]
        (is (= :confirm (:kind confirm-req)))
        (respond! reg (:id s) confirm-req true))
      (let [missing-req (when (support/wait-until
                               (fn [] (some (fn [r]
                                              (when (and (= :ui-request (:type r))
                                                         (= :select (:kind r)))
                                                r))
                                            @seen)))
                          (some (fn [r]
                                  (when (and (= :ui-request (:type r))
                                             (= :select (:kind r)))
                                    r))
                                @seen))]
        (is (some? missing-req) "confirming opens the missing-cwd choice")
        (when missing-req
          (respond! reg (:id s) missing-req {:cancelled true :value nil})
          (is (support/wait-until
               #(some (fn [r]
                        (and (= :ui-request (:type r))
                             (= :chat-info (:method r))
                             (str/includes? (str (:content r)) "Import cancelled")))
                      @seen))))))))

(deftest tree-selecting-current-leaf-reports-already-there
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-tree-current-")
        [reg s] (new-session! ctx dir true)
        seen (atom [])
        current (:id (last @(:entries s)))]
    (builtins/register-hub-commands! (constantly ctx))
    (attach! reg s seen)
    (with-redefs [cfg/get-branch-summary-settings-live (constantly {:skip-prompt false})]
      ((:execute-command! reg) (:id s) "/tree" :interactive {} {:origin "c1"})
      (let [req (interaction-request! reg (:id s) seen)]
        (respond! reg (:id s) req current)
        (is (support/wait-until
             #(some (fn [r]
                      (and (= :ui-request (:type r))
                           (= :chat-info (:method r))
                           (str/includes? (str (:content r)) "Already at this point.")))
                    @seen)))
        (is (not-any? #(= "Summarize branch?" (:title %)) @seen)
            "no summary prompt opens for the current leaf")))))

(deftest tree-summary-escape-reopens-tree-with-selection
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-tree-back-")
        [reg s] (new-session! ctx dir true)
        seen (atom [])
        user-entry (first (filter #(= :user (:role %)) @(:entries s)))
        leaf-before @(:leaf-id s)]
    (builtins/register-hub-commands! (constantly ctx))
    (attach! reg s seen)
    (with-redefs [cfg/get-branch-summary-settings-live (constantly {:skip-prompt false})]
      ((:execute-command! reg) (:id s) "/tree" :interactive {} {:origin "c1"})
      (let [req (interaction-request! reg (:id s) seen)]
        (respond! reg (:id s) req (:id user-entry))
        (let [summary-req (when (support/wait-until
                                 (fn [] (some #(when (= "Summarize branch?" (:title %)) %)
                                              @seen)))
                            (some #(when (= "Summarize branch?" (:title %)) %)
                                  @seen))]
          (is (some? summary-req))
          (is (= :back (:cancel-value summary-req)))
          (respond! reg (:id s) summary-req :back)
          (let [reopened (when (support/wait-until
                                (fn [] (some #(when (and (= "Session Tree" (:title %))
                                                         (:default %))
                                                %)
                                             @seen)))
                           (some #(when (and (= "Session Tree" (:title %))
                                             (:default %))
                                    %)
                                 @seen))]
            (is (some? reopened) "escape returns to the tree selector")
            (is (= :tree (:view reopened)))
            (is (= (:id user-entry) (:default reopened))
                "the previously selected entry stays highlighted")
            (is (= leaf-before @(:leaf-id s)))))))))

(deftest tree-empty-session-reports-empty
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-tree-empty-")
        [reg s] (new-session! ctx dir false)
        seen (atom [])]
    (builtins/register-hub-commands! (constantly ctx))
    (attach! reg s seen)
    ((:execute-command! reg) (:id s) "/tree" :interactive {} {:origin "c1"})
    (is (support/wait-until
         #(some (fn [r]
                  (and (= :ui-request (:type r))
                       (= :chat-info (:method r))
                       (str/includes? (str (:content r)) "Session is empty.")))
                @seen)))
    (is (not-any? #(and (= :ui-request (:type %)) (:kind %)) @seen)
        "no selector opens for an empty session")))

(deftest tree-custom-instructions-escape-returns-to-summary-and-submits
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-tree-custom-")
        [reg s] (new-session! ctx dir true)
        seen (atom [])
        user-entry (first (filter #(= :user (:role %)) @(:entries s)))
        captured (atom nil)]
    (builtins/register-hub-commands! (constantly ctx))
    (attach! reg s seen)
    (with-redefs [cfg/get-branch-summary-settings-live (constantly {:skip-prompt false})
                  agent-compact/generate-branch-summary
                  (fn [_ _ custom _ _]
                    (reset! captured custom)
                    {:summary "custom summary" :usage {}})]
      ((:execute-command! reg) (:id s) "/tree" :interactive {} {:origin "c1"})
      (let [tree-req (interaction-request! reg (:id s) seen)]
        (respond! reg (:id s) tree-req (:id user-entry)))
      (let [summary-req (when (support/wait-until
                               (fn [] (some #(when (= "Summarize branch?" (:title %)) %)
                                            @seen)))
                          (some #(when (= "Summarize branch?" (:title %)) %)
                                @seen))]
        (respond! reg (:id s) summary-req :custom)
        (let [input-req (when (support/wait-until
                               (fn [] (some #(when (and (= :input (:kind %))
                                                        (= (:title %) "Custom branch summarization instructions"))
                                               %)
                                            @seen)))
                          (some #(when (and (= :input (:kind %))
                                            (= (:title %) "Custom branch summarization instructions"))
                                   %)
                                @seen))
              sentinel (:cancel-value input-req)]
          (is (string? sentinel))
          (respond! reg (:id s) input-req {:value sentinel :cancelled false})
          (is (support/wait-until
               (fn [] (some #(when (and (= "Summarize branch?" (:title %))
                                        (not= (:id %) (:id summary-req)))
                               %)
                            @seen)))
              "escape loops back to the summary prompt")
          (let [summary-again (some #(when (and (= "Summarize branch?" (:title %))
                                                (not= (:id %) (:id summary-req)))
                                       %)
                                    @seen)]
            (respond! reg (:id s) summary-again :custom))
          (let [input-again (when (support/wait-until
                                   (fn [] (> (count (filter #(and (= :input (:kind %))
                                                                  (= (:title %) "Custom branch summarization instructions"))
                                                            @seen))
                                             1)))
                              (last (filter #(and (= :input (:kind %))
                                                  (= (:title %) "Custom branch summarization instructions"))
                                            @seen)))]
            (respond! reg (:id s) input-again "focus on tests"))
          (is (support/wait-until #(= "focus on tests" @captured)))
          (is (support/wait-until
               #(some (fn [entry]
                        (and (= :branch-summary (:role entry))
                             (= "custom summary" (:summary entry))))
                      @(:entries s)))))))))

(deftest tree-branch-summary-shows-cancellable-progress
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-tree-progress-")
        [reg s] (new-session! ctx dir true)
        seen (atom [])
        user-entry (first (filter #(= :user (:role %)) @(:entries s)))
        leaf-before @(:leaf-id s)
        signal-seen (promise)]
    (builtins/register-hub-commands! (constantly ctx))
    (attach! reg s seen)
    (with-redefs [cfg/get-branch-summary-settings-live (constantly {:skip-prompt false})
                  agent-compact/generate-branch-summary
                  (fn [_ _ _ signal _]
                    (deliver signal-seen signal)
                    (loop []
                      (if @signal
                        {:aborted true}
                        (do (Thread/sleep 10) (recur)))))]
      ((:execute-command! reg) (:id s) "/tree" :interactive {} {:origin "c1"})
      (respond! reg (:id s) (interaction-request! reg (:id s) seen)
                (:id user-entry))
      (let [summary-req (when (support/wait-until
                               (fn [] (some #(when (= "Summarize branch?" (:title %)) %)
                                            @seen)))
                          (some #(when (= "Summarize branch?" (:title %)) %)
                                @seen))]
        (respond! reg (:id s) summary-req :summarize))
      (let [progress (when (support/wait-until
                            (fn [] (some #(when (and (= :ui-request (:type %))
                                                     (= :wait (:kind %))
                                                     (= :branch-summary (:view %)))
                                            %)
                                         @seen)))
                       (some #(when (and (= :ui-request (:type %))
                                         (= :wait (:kind %))
                                         (= :branch-summary (:view %)))
                                %)
                             @seen))]
        (is (some? progress) "the hub publishes a cancellable progress step")
        (is (= "Summarizing branch" (:title progress)))
        (is (some? (deref signal-seen 2000 nil)) "the summary call is running")
        (respond! reg (:id s) progress {:cancelled true :value nil})
        (is (support/wait-until
             #(some (fn [r]
                      (and (= :ui-request (:type r))
                           (= :chat-info (:method r))
                           (str/includes? (str (:content r))
                                          "Branch summarization cancelled — branch unchanged.")))
                    @seen)))
        (is (= leaf-before @(:leaf-id s)))))))

(deftest tree-default-view-keeps-non-leaf-assistant-text
  (let [ctx (support/composition-ctx)
        dir (test-tmp/temp-dir! "hub-cmd-tree-default-")
        [reg s] (new-session! ctx dir true)
        _ (session/append-entry s {:role :user :content "again"})
        seen (atom [])
        expected (mapv :id @(:entries s))]
    (builtins/register-hub-commands! (constantly ctx))
    (attach! reg s seen)
    ((:execute-command! reg) (:id s) "/tree" :interactive {} {:origin "c1"})
    (let [req (interaction-request! reg (:id s) seen)]
      (is (= :select (:kind req)))
      (is (= :tree (:view req)) "the TUI renders the full tree selector")
      (is (= expected (mapv :value (:items req)))
          "text-bearing assistant entries stay visible when not the leaf"))))
