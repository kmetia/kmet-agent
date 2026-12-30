(ns kmet.app.session.test-registry
  "The session-keyed runtime's contract: sessions in two directories, lazy
   agent creation, attach/detach and `:seq` replay, replay truncation, idle
   reaping, and first-approval-wins routing."
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is]]
            [babashka.fs :as fs]
            [kmet.app.commands :as commands]
            [kmet.app.events :as events]
            [kmet.app.extensions.core :as extensions]
            [kmet.app.session.backend :as backend]
            [kmet.app.session.core :as session]
            [kmet.app.session.registry :as registry]
            [kmet.app.session.runtime :as runtime]
            [kmet.app.tools.bash-executor :as bash-exec]
            [kmet.app.sessions :as sessions]
            [kmet.app.test-support :as support]
            [kmet.ai.models :as models]
            [kmet.test-tmp :as test-tmp]
            [kmet.host.concurrent :as concurrent]
            [kmet.srce.core :as srce]))

(defn- fake-agents
  "The two seams the registry uses: create! and dispose!. A created handle
   names the session it was built over and records every send op it receives."
  [created disposed sent]
  {:create! (fn [_scope opts]
              (let [id (str "agent-" (inc (count @created)))
                    handle {:id id
                            :ctx (keyword (str "ctx-" id))
                            :session (fn [] (:session opts))
                            :dispose! (fn [] (swap! disposed conj id))
                            :send! (fn [& args] (swap! sent conj (into [id :send] args)) :sent)
                            :submit! (fn [& args] (swap! sent conj (into [id :submit] args)) :submitted)
                            :steer! (fn [& args] (swap! sent conj (into [id :steer] args)) :steered)
                            :follow-up! (fn [& args] (swap! sent conj (into [id :follow-up] args)) :queued)
                            :cancel! (fn [& args] (swap! sent conj (into [id :cancel] args)) :cancelled)
                            :when-idle (fn [] nil)
                            :set-model! (fn [model] (swap! sent conj [id :set-model model]) model)
                            :cycle-model! (fn [& _] "next")
                            :add-bash-result! (fn [command result exclude?]
                                                (swap! sent conj [id :add-bash-result
                                                                  command result exclude?]))
                            :new-session! (fn [& opts]
                                            (swap! sent conj [id :new-session opts])
                                            {:cancelled false})}]
                (swap! created conj {:opts opts :handle handle})
                handle))
   :dispose! (fn [handle] ((:dispose! handle)))
   :send! (fn [handle & args] (apply (:send! handle) args))
   :submit! (fn [handle & args] (apply (:submit! handle) args))
   :steer! (fn [handle & args] (apply (:steer! handle) args))
   :follow-up! (fn [handle & args] (apply (:follow-up! handle) args))
   :cancel! (fn [handle & args] (apply (:cancel! handle) args))
   :when-idle (fn [handle & args] (apply (:when-idle handle) args))
   :set-model! (fn [handle model] ((:set-model! handle) model))
   :cycle-model! (fn [handle & args] (apply (:cycle-model! handle) args))
   :new-session! (fn [handle & args] (apply (:new-session! handle) args))
   :status (fn [_handle] :idle)})

(defn- with-registry
  ([f] (with-registry {} f))
  ([opts f]
   (let [created (atom [])
         disposed (atom [])
         sent (atom [])
         listeners (atom {})
         log (or (:log opts) (sessions/service (sessions/memory-backend)))
         service (registry/service ::scope
                                   (fake-agents created disposed sent)
                                   log
                                   (dissoc opts :log))]
     (with-redefs [events/on-every (fn [ctx listener]
                                     (swap! listeners assoc ctx listener)
                                     (fn []))
                   runtime/turn-running? (constantly false)
                   runtime/compacting? (constantly false)
                   srce/inside? (fn [ctx ancestor] (= ctx ancestor))]
       (f {:registry service
           :log log
           :created created
           :disposed disposed
           :sent sent
           :listeners listeners})))))

(deftest test-load-and-resolve-a-stored-session
  (with-registry
    (fn [{:keys [registry log created]}]
      (let [s ((:create! log) {:dir "dir" :cwd "/tmp/project"})
            loaded ((:load! registry) (:path s))
            resolved ((:resolve! registry) (:id s) "dir")]
        (is (= (:id s) (:id loaded)))
        (is (= (:id s) (:id resolved)))
        (is (empty? @created) "loading and resolving create no agent")
        (is (= [] ((:entries registry) (:id s))))))))

(deftest test-a-session-keeps-its-creation-options
  (with-registry
    (fn [{:keys [registry log]}]
      (let [opts {:config {:model "fake"}}
            s ((:create! log) {:dir "dir" :cwd "/tmp/project"
                               :create-opts opts})]
        (is (= opts (get-in s [:header :create-opts]))
            "the creation options are part of the session header")
        (let [loaded ((:load! registry) (:path s))]
          (is (= "fake" (get-in ((:state registry) (:id loaded))
                                [:config :model]))
              "loading the session restores them"))))))

(deftest test-only-edn-creation-options-are-persisted
  (with-registry
    (fn [{:keys [registry]}]
      (let [s ((:create! registry)
               {:dir "dir" :cwd "/tmp/project"
                :create-opts {:config {:model "fake"}
                              :session-dir "/tmp/other"
                              :session {:id "old"}
                              :setup (fn [])}})]
        (is (= {:config {:model "fake"}}
               (get-in s [:header :create-opts]))
            "the header keeps settings, not the hub session root, session record or setup fn")))))

(deftest test-pre-agent-state-projects-creation-config
  (with-registry
    (fn [{:keys [registry]}]
      (let [model {:id "m1" :provider :test-prov :reasoning true
                   :thinking-level-map {:high "high" :max "max"}}]
        (with-redefs [models/get-model (fn [provider id]
                                         (when (and (= provider :test-prov)
                                                    (= id "m1"))
                                           model))]
          (let [s ((:create! registry)
                   {:dir "dir" :cwd "/tmp/project"
                    :create-opts {:config {:provider :test-prov
                                           :model "m1"
                                           :thinking :max
                                           :auto-compact false
                                           :http-idle-timeout-ms 55000}}})
                state ((:state registry) (:id s))]
            (is (false? (:live? state)) "no agent is created to read the state")
            (is (= "m1" (:model state)))
            (is (= :test-prov (:provider state)))
            (is (= :max (:thinking-level state))
                "the saved thinking level is visible before the first prompt")
            (is (= "m1" (:id (:model-record state))))
            (is (= false (get-in state [:run-options :auto-compact])))
            (is (= 55000 (get-in state [:run-options :http-idle-timeout-ms])))))))))

(defn- subscriber
  [id seen]
  {:id id
   :send! (fn [record] (swap! seen conj record))})

(defn- publish!
  [listeners handle event]
  ((get @listeners (:ctx handle)) event))

(deftest test-list-and-resolve-over-the-ednl-backend
  (let [base (test-tmp/temp-dir! "registry-ednl")
        cwd (test-tmp/temp-dir! "registry-cwd")
        log (sessions/service (backend/ednl))
        registry (registry/service ::scope
                                   (fake-agents (atom []) (atom []) (atom []))
                                   log)
        s ((:create! registry) {:dir base :cwd cwd})]
    ((:append! log) s {:role :assistant
                       :content [{:type :text :text "persisted"}]})
    (is (= [(:id s)] (map :id ((:list registry) base)))
        "the listing sees the persisted session")
    (is (= (:id s) (:id ((:resolve! registry) (:id s) base))))
    (is (= (:id s) (:id ((:load! registry) (:file s))))
        "a stored file loads into the same session entry")))

(deftest test-two-sessions-in-two-directories
  (with-registry
    (fn [{:keys [registry created]}]
      (let [cwd-a (test-tmp/temp-dir! "registry-a")
            cwd-b (test-tmp/temp-dir! "registry-b")
            a ((:create! registry) {:dir "dir-a" :cwd cwd-a})
            b ((:create! registry) {:dir "dir-b" :cwd cwd-b})]
        (is (not= (:id a) (:id b)) "two sessions have two ids")
        (is (= cwd-a (session/session-cwd a)))
        (is (= cwd-b (session/session-cwd b)))
        (is (= a ((:session registry) (:id a))))
        (is (= b ((:session registry) (:id b))))
        (is (empty? @created)
            "sessions exist before any agent does")
        (let [state ((:state registry) (:id a))]
          (is (= state (edn/read-string (pr-str state)))
              "the state crossing the protocol is EDN"))))))

(deftest test-attach-is-lazy-and-replays
  (with-registry
    (fn [{:keys [registry created listeners]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            seen (atom [])
            other (atom [])]
        ((:attach! registry) id (subscriber "c1" seen) {:since 0})
        (is (empty? @created) "attach creates no agent")
        ((:send! registry) id "hi" {})
        (is (= 1 (count @created)) "the first send creates the agent")
        (let [handle (:handle (first @created))]
          (publish! listeners handle {:type :message-start
                                      :message {:role :assistant :content []}})
          (publish! listeners handle {:type :agent-settled
                                      :outcome :completed})
          (is (= [1 2] (map :seq @seen)))
          (is (every? #(= id (:session %)) @seen))
          ((:attach! registry) id (subscriber "c2" other) {:since 1})
          (is (= [2] (map :seq @other))
              "a second subscriber replays from its own :since cursor")
          ((:detach! registry) id "c1")
          (is (some? ((:handle registry) id))
              "detach leaves the agent alive")
          (publish! listeners handle {:type :message-start
                                      :message {:role :assistant :content []}})
          (is (= [1 2] (map :seq @seen))
              "the detached client sees no live record")
          (is (= [2 3] (map :seq @other))
              "the other client keeps receiving the session's broadcasts"))))))

(deftest test-read-ops-do-not-create-an-agent
  (with-registry
    (fn [{:keys [registry created]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)]
        (is (nil? ((:cancel! registry) id {:kind :user})))
        (is (nil? ((:when-idle registry) id)))
        (is (empty? @created)
            "cancel and when-idle do not create an agent just to read")))))

(deftest test-two-sessions-have-separate-streams-and-agents
  (with-registry
    (fn [{:keys [registry created listeners sent]}]
      (let [a ((:create! registry) {:dir "dir-a" :cwd "/tmp/project-a"})
            b ((:create! registry) {:dir "dir-b" :cwd "/tmp/project-b"})
            id-a (:id a)
            id-b (:id b)
            seen-a (atom [])
            seen-b (atom [])]
        ((:attach! registry) id-a (subscriber "a" seen-a) {:since 0})
        ((:attach! registry) id-b (subscriber "b" seen-b) {:since 0})
        ((:ensure! registry) id-a)
        ((:ensure! registry) id-b)
        (let [[handle-a handle-b] (map :handle @created)]
          (publish! listeners handle-a {:type :agent-settled :outcome :completed})
          (publish! listeners handle-b {:type :agent-settled :outcome :completed}))
        (is (= [1] (map :seq @seen-a)) "each session numbers its own stream")
        (is (= [1] (map :seq @seen-b)))
        (is (= [id-a] (map :session @seen-a)))
        (is (= [id-b] (map :session @seen-b)))
        ((:detach! registry) id-a "a")
        (is (some? ((:handle registry) id-a)) "detach leaves the run alive")
        (is (not-any? #(= :cancel (second %)) @sent)
            "and never cancels it")))))

(deftest test-replay-is-truncated-when-the-ring-lost-the-tail
  (with-registry
    {:max-records 1}
    (fn [{:keys [registry created listeners]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)]
        ((:ensure! registry) id)
        (let [handle (:handle (first @created))]
          (publish! listeners handle {:type :message-start
                                      :message {:role :assistant :content []}})
          (publish! listeners handle {:type :agent-settled
                                      :outcome :completed}))
        (let [seen (atom [])
              attached ((:attach! registry) id (subscriber "c1" seen) {:since 0})]
          (is (= [2] (map :seq @seen)) "only the retained record replays")
          (is (:truncated? attached)
              "the client learns that its cursor predates the ring"))))))

(deftest test-reap-disposes-an-idle-agent-and-keeps-the-session
  (let [now (atom 0)]
    (with-redefs [concurrent/monotonic-ms (fn [] @now)]
      (with-registry
        (fn [{:keys [registry disposed]}]
          (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
                id (:id s)]
            ((:ensure! registry) id)
            (is (some? ((:handle registry) id)))
            (reset! now 5000)
            (is (= [id] ((:reap! registry) 1000)))
            (is (nil? ((:handle registry) id)))
            (is (= 1 (count @disposed)))
            (is (= s ((:session registry) id))
                "the session log survives the agent")
            (is (= [] ((:reap! registry) 0))
                "a zero timeout disables reaping")))))))

(deftest test-reap-drops-an-unpersisted-idle-session
  (let [now (atom 0)]
    (with-redefs [concurrent/monotonic-ms (fn [] @now)]
      (with-registry
        (fn [{:keys [registry]}]
          (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
                id (:id s)]
            (reset! now 5000)
            (is (= [id] ((:reap! registry) 1000)))
            (is (thrown? clojure.lang.ExceptionInfo
                         ((:session registry) id))
                "an empty session with no log entry is dropped")))))))

(deftest ^:slow test-first-approval-wins
  (with-registry
    (fn [{:keys [registry created]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            _ ((:ensure! registry) id)
            ctx (:ctx (:handle (first @created)))
            seen-a (atom [])
            seen-b (atom [])
            requests (atom [])]
        ((:attach! registry) id
                             {:id "a" :send! (fn [record]
                                               (swap! seen-a conj record)
                                               (when (= :request (:type record))
                                                 (swap! requests conj record)))} {:since 0})
        ((:attach! registry) id
                             {:id "b" :send! (fn [record]
                                               (swap! seen-b conj record)
                                               (when (= :request (:type record))
                                                 (swap! requests conj record)))} {:since 0})
        (let [result (future ((:ask! registry) ctx {:tool-name "bash" :args {}}))]
          (is (support/wait-until #(= 2 (count @requests)) 5000)
              "both subscribers see the question")
          (let [request (first @requests)]
            (is (= id (:session request)))
            (is (true? ((:respond! registry) id {:id (:id request) :data {:decision :allow}}))
                "the first answer is accepted")
            (is (false? ((:respond! registry) id {:id (:id request) :data {:decision :deny}}))
                "a second answer changes nothing")
            (is (= :allow (:decision (deref result 5000 :timeout)))
                "the run sees the first answer, not the later denial")))))))

(deftest test-no-subscriber-is-a-deny
  (with-registry
    (fn [{:keys [registry created]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            _ ((:ensure! registry) (:id s))
            ctx (:ctx (:handle (first @created)))
            verdict ((:ask! registry) ctx {:tool-name "bash" :args {}})]
        (is (= :deny (:decision verdict)))
        (is (string? (:reason verdict)))))))

(deftest test-a-failing-subscriber-is-dropped-and-the-ask-denies
  (with-registry
    (fn [{:keys [registry created]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            _ ((:ensure! registry) (:id s))
            ctx (:ctx (:handle (first @created)))
            broken {:id "bad" :send! (fn [_] (throw (ex-info "closed" {})))}]
        ((:attach! registry) (:id s) broken {:since 0})
        (let [verdict ((:ask! registry) ctx {:tool-name "bash" :args {}})]
          (is (= :deny (:decision verdict))
              "with no reachable subscriber the question cannot wait for an answer")
          (is (string? (:reason verdict))))))))

(deftest test-state-and-command-projections-are-edn
  (with-registry
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"
                                    :create-opts {:config {:model "fake"}}})
            id (:id s)
            before ((:state registry) id)]
        (is (= before (edn/read-string (pr-str before)))
            "a session-only state round-trips as EDN")
        (is (= "fake" (get-in before [:config :model])))
        ((:ensure! registry) id)
        (let [after ((:state registry) id)]
          (is (= after (edn/read-string (pr-str after)))
              "a live state round-trips as EDN")
          (is (:live? after))
          (is (nil? (:status after))
              "a fake handle without agent state has no run status"))
        (is (= "next" ((:cycle-model! registry) id)))
        (is (= "next" ((:set-model! registry) id "next")))))))

(deftest test-rekey-moves-the-session-entry-and-resets-the-stream
  (with-registry
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            old-id (:id s)
            seen (atom [])]
        ((:ensure! registry) old-id)
        ((:attach! registry) old-id (subscriber "c1" seen) {:since 0})
        (let [new-session (assoc s :id "new-id")
              new-id ((:rekey! registry) old-id new-session)]
          (is (= "new-id" new-id))
          (is (thrown? clojure.lang.ExceptionInfo ((:session registry) old-id)))
          (is (= new-session ((:session registry) new-id)))
          (is (some? ((:handle registry) new-id))
              "the live agent stays with the moved session")
          (is (= [{:type :stream-gap :session "new-id" :reset? true}]
                 @seen)
              "an attached client learns that its cursor belongs to the old
               stream"))))))

(deftest test-rekey-keeps-the-only-live-agent
  (with-registry
    (fn [{:keys [registry disposed]}]
      (let [a ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            b ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            a-id (:id a)
            b-id (:id b)]
        ((:ensure! registry) b-id)
        (let [b-handle ((:handle registry) b-id)]
          ((:rekey! registry) a-id (assoc a :id b-id))
          (is (= b-handle ((:handle registry) b-id))
              "a source without an agent adopts the target's live agent")
          (is (empty? @disposed)
              "the only live agent is not disposed"))))))

(deftest test-rekey-rewires-agent-events-to-the-moved-entry
  (with-registry
    (fn [{:keys [registry created listeners]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)]
        ((:ensure! registry) id)
        (let [ctx (:ctx (:handle (first @created)))
              seen (atom [])]
          ((:attach! registry) id (subscriber "c1" seen) {:since 0})
          ((get @listeners ctx) {:type :message-start})
          ((:rekey! registry) id (assoc s :id "new-id"))
          ((get @listeners ctx) {:type :message-start})
          (let [record (last @seen)]
            (is (= "new-id" (:session record))
                "an agent event after a rekey carries the moved id")
            (is (= 1 (:seq record))
                "and the moved entry's stream, not the old one"))
          (let [replay (atom [])
                attached ((:attach! registry) "new-id"
                                              (subscriber "c2" replay) {:since 0})]
            (is (= 1 (:replayed attached))
                "the moved entry replays the event")
            (is (= "new-id" (:session (first @replay))))))))))

(deftest test-rekey-merges-into-an-existing-target
  (with-registry
    (fn [{:keys [registry disposed]}]
      (let [a ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            b ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            a-id (:id a)
            b-id (:id b)]
        ((:ensure! registry) a-id)
        ((:ensure! registry) b-id)
        (let [a-handle ((:handle registry) a-id)
              b-handle ((:handle registry) b-id)
              seen-a (atom [])
              seen-b (atom [])]
          ((:attach! registry) a-id (subscriber "ca" seen-a) {:since 0})
          ((:attach! registry) b-id (subscriber "cb" seen-b) {:since 0})
          (let [new-id ((:rekey! registry) a-id (assoc a :id b-id))]
            (is (= b-id new-id))
            (is (thrown? clojure.lang.ExceptionInfo
                         ((:session registry) a-id))
                "the source entry is gone")
            (is (= b-id (:id ((:session registry) b-id))))
            (is (= a-handle ((:handle registry) b-id))
                "the moving handle is the one live agent")
            (is (= [(:id b-handle)] @disposed)
                "the target's previous agent is disposed")
            (is (= [{:type :stream-gap :session b-id :reset? true}]
                   @seen-a)
                "the moving subscriber sees the stream reset")
            (is (= [{:type :stream-gap :session b-id :reset? true}]
                   @seen-b)
                "the target subscriber sees the stream reset too")
            ((:ui! registry) b-id {:method :notify :message "merged"})
            (is (= [:stream-gap :ui-request] (mapv :type @seen-a))
                "the moving session's subscriber follows the merge")
            (is (= [:stream-gap :ui-request] (mapv :type @seen-b))
                "the target's subscriber stays subscribed")
            (is (every? #(= b-id (:session %)) @seen-b)
                "both records name the merged session")
            (is (= 1 (:seq (last @seen-b)))
                "the merged stream starts at seq 1 after the reset")))))))

(deftest test-ui-records-are-broadcast-and-replayed
  (with-registry
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            seen-a (atom [])
            seen-b (atom [])]
        ((:attach! registry) id (subscriber "c1" seen-a) {:since 0})
        ((:attach! registry) id (subscriber "c2" seen-b) {:since 0})
        (let [record ((:ui! registry) id {:method :notify :message "hi"})]
          (is (= :ui-request (:type record)))
          (is (= id (:session record)))
          (is (string? (:id record)))
          (is (= 1 (:seq record)))
          (is (= [record] @seen-a)
              "an attached client renders the extension UI record")
          (is (= [record] @seen-b)
              "every attached client receives the broadcast"))
        (let [seen-again (atom [])
              attached ((:attach! registry) id (subscriber "c3" seen-again)
                                            {:since 0})]
          (is (= 1 (:replayed attached))
              "a UI record is in the replay ring")
          (is (= [:ui-request] (mapv :type @seen-again))
              "a late subscriber replays the UI record")
          (is (= 1 (:seq attached))
              "the cursor names the last minted stream number"))))))

(deftest test-ui-request-respond-round-trip
  (with-registry
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            seen (atom [])
            other (atom [])
            respond! (:respond! registry)]
        ((:attach! registry) id (subscriber "c1" seen) {:since 0})
        ((:attach! registry) id (subscriber "c2" other) {:since 0})
        (let [answer ((:request! registry) id {:kind :confirm
                                               :title "Proceed?"
                                               :message "run it"})
              record (first @seen)]
          (is (= [record] @other)
              "both clients receive the same pending request")
          (is (= :ui-request (:type record)))
          (is (= id (:session record)))
          (is (pos? (:seq record)) "the request is a stamped session record")
          (is (= :confirm (:kind record)))
          (is (= record (edn/read-string (pr-str record)))
              "a request record round-trips as EDN")
          (is (true? (respond! id {:id (:id record) :data {:confirmed true}}))
              "the first answer is accepted")
          (is (false? (respond! id {:id (:id record) :data {:confirmed false}}))
              "a second answer changes nothing")
          (is (= {:confirmed true} @answer)
              "the first answer resolves the request")
          (let [resolutions (filterv #(= :request-resolved (:type %)) @other)]
            (is (= 1 (count resolutions))
                "the resolution is published exactly once to every client")
            (is (= (:id record) (:id (first resolutions))))
            (is (= :answered (:reason (first resolutions))))
            (is (= id (:session (first resolutions))))
            (is (pos? (:seq (first resolutions))))))
        ((:detach! registry) id "c1")
        ((:detach! registry) id "c2")
        (is (nil? ((:request! registry) id {:kind :confirm}))
            "no subscriber means no request to wait for")))))

(deftest test-ui-output-state-snapshot-reaches-a-late-subscriber
  (with-registry
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)]
        ((:ui! registry) id {:method :set-status :status-key "k" :status-text "ready"})
        ((:ui! registry) id {:method :set-status :status-key "gone" :status-text "x"})
        ((:ui! registry) id {:method :set-status :status-key "gone" :status-text nil})
        ((:ui! registry) id {:method :set-widget :widget-key "old" :widget-lines ["o"]})
        ((:ui! registry) id {:method :set-widget :widget-key "old" :widget-lines nil})
        ((:ui! registry) id {:method :set-widget :widget-key "w"
                             :widget-lines ["a" "b"]
                             :widget-placement :below-editor})
        ((:ui! registry) id {:method :set-title :title "Title"})
        (let [seen (atom [])
              attached ((:attach! registry) id (subscriber "c1" seen) {:since 7})]
          (is (= 7 (:seq attached)))
          (is (= 0 (:replayed attached))
              "a cursor at the head replays no stream records")
          (is (= [{:type :ui-state :session id
                   :statuses {"k" "ready"}
                   :widgets {"w" {:lines ["a" "b"]
                                  :placement :below-editor}}
                   :title "Title"}]
                 @seen)
              "the late subscriber receives one snapshot of the stateful output")
          (is (= (first @seen) (edn/read-string (pr-str (first @seen))))
              "the snapshot is EDN"))
        (let [seen (atom [])
              attached ((:attach! registry) id (subscriber "c2" seen) {:since 0})]
          (is (= 7 (:replayed attached))
              "an old cursor replays the ring")
          (is (= :ui-state (:type (last @seen))))
          (is (= 8 (count @seen))
              "the snapshot follows the replayed records"))))))

(deftest test-a-pending-dialog-replays-to-a-late-subscriber
  (with-registry
    {:max-records 1}
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            seen (atom [])
            late (atom [])
            respond! (:respond! registry)]
        ((:attach! registry) id (subscriber "c1" seen) {:since 0})
        (let [answer ((:request! registry) id {:kind :confirm
                                               :title "Proceed?"
                                               :message "run it"})]
          (is (some? answer))
          ((:ui! registry) id {:method :notify :message "evicts the request"})
          (let [attached ((:attach! registry) id (subscriber "c2" late) {:since 0})
                request (first (filter #(= :ui-request (:type %)) @late))]
            (is (= 2 (:replayed attached))
                "the evicted pending request is replayed beside the retained record")
            (is (= [1 2] (mapv :seq @late))
                "the pending request keeps its stream position before the ring")
            (is (some? request) "a late subscriber can answer the pending dialog")
            (is (= "Proceed?" (:title request)))
            (is (true? (respond! id {:id (:id request) :data {:confirmed true}})))
            (is (= {:confirmed true} (deref answer 1000 :timeout)))))))))

(deftest ^:slow test-a-pending-ask-replays-and-survives-one-client-detaching
  (with-registry
    {:max-records 1}
    (fn [{:keys [registry created]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            _ ((:ensure! registry) id)
            ctx (:ctx (:handle (first @created)))
            seen-a (atom [])
            seen-b (atom [])]
        ((:attach! registry) id (subscriber "a" seen-a) {:since 0})
        (let [result (future ((:ask! registry) ctx {:tool-name "bash" :args {}}))]
          (is (support/wait-until
               (fn [] (some (fn [record] (= :request (:type record))) @seen-a))
               5000)
              "the first client sees the approval question")
          ((:ui! registry) id {:method :notify :message "evicts the ask"})
          (let [attached ((:attach! registry) id (subscriber "b" seen-b) {:since 0})]
            (is (= 2 (:replayed attached)))
            ((:detach! registry) id "a")
            (let [request (first (filter (fn [record]
                                           (= :request (:type record)))
                                         @seen-b))]
              (is (some? request)
                  "a late-attaching client has the pending ask")
              (is (= :ask (:method request)))
              (is (true? ((:respond! registry) id {:id (:id request) :data {:decision :allow}})))
              (is (= :allow (:decision (deref result 5000 :timeout))))
              (is (some (fn [record]
                          (and (= :request-resolved (:type record))
                               (= (:id request) (:id record))
                               (= :answered (:reason record))))
                        @seen-b)
                  "the remaining client receives the resolution"))))))))

(deftest test-detaching-the-last-client-dismisses-pending-questions
  (with-registry
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            seen (atom [])]
        ((:attach! registry) id (subscriber "c1" seen) {:since 0})
        (let [answer ((:request! registry) id {:kind :confirm :title "Proceed?"})
              request (first @seen)]
          ((:detach! registry) id "c1")
          (is (realized? answer)
              "the detach answers the pending request with a cancellation")
          (is (true? (:cancelled @answer)))
          (is (= {:cancelled true :value nil} @answer))
          (let [late (atom [])
                attached ((:attach! registry) id (subscriber "c2" late) {:since 0})
                resolution (first (filter (fn [record]
                                            (= :request-resolved (:type record)))
                                          @late))]
            (is (= 2 (:replayed attached))
                "replay holds both the question and its dismissal")
            (is (= (:id request) (:id resolution)))
            (is (= :detached (:reason resolution)))
            (is (false? ((:respond! registry) id {:id (:id request) :data {:confirmed true}}))
                "a dismissed question cannot be answered later")))))))

(deftest test-respond-cause-marks-timeout-and-cancel-resolutions
  (with-registry
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            seen (atom [])
            other (atom [])]
        ((:attach! registry) id (subscriber "c1" seen) {:since 0})
        ((:attach! registry) id (subscriber "c2" other) {:since 0})
        (let [answer ((:request! registry) id {:kind :input :title "Name?"})
              request (first @seen)]
          (is (true? ((:respond! registry) id {:id (:id request) :cause :timeout :data {:cancelled true :value nil}})))
          (is (= {:cancelled true :value nil} (deref answer 1000 :timeout)))
          (is (some (fn [record]
                      (and (= :request-resolved (:type record))
                           (= :timeout (:reason record))))
                    @seen)))
        (let [answer ((:request! registry) id {:kind :confirm :title "Again?"})
              request (last (filter (fn [record]
                                      (= :ui-request (:type record)))
                                    @other))]
          (is (true? ((:respond! registry) id {:id (:id request) :data {:confirmed false :cancelled true}})))
          (is (= {:confirmed false :cancelled true}
                 (deref answer 1000 :timeout)))
          (is (some (fn [record]
                      (and (= :request-resolved (:type record))
                           (= (:id request) (:id record))
                           (= :cancelled (:reason record))))
                    @other)))))))

(deftest ^:slow test-a-cancelled-ask-publishes-its-dismissal
  (with-registry
    (fn [{:keys [registry created]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            _ ((:ensure! registry) id)
            ctx (:ctx (:handle (first @created)))
            signal (atom false)
            seen (atom [])]
        ((:attach! registry) id (subscriber "c1" seen) {:since 0})
        (let [result (future ((:ask! registry) ctx {:tool-name "bash"
                                                    :args {}
                                                    :signal signal}))]
          (is (support/wait-until
               (fn [] (some (fn [record] (= :request (:type record))) @seen))
               5000))
          (reset! signal true)
          (is (= :deny (:decision (deref result 5000 :timeout))))
          (let [request (first (filter (fn [record]
                                         (= :request (:type record)))
                                       @seen))
                resolution (first (filter (fn [record]
                                            (= :request-resolved (:type record)))
                                          @seen))]
            (is (= (:id request) (:id resolution)))
            (is (= :cancelled (:reason resolution))
                "a cancelled run dismisses the pending question on every client")))))))

(deftest test-reap-releases-a-persisted-session-and-reloads-it
  (let [base (test-tmp/temp-dir! "registry-release")
        cwd (test-tmp/temp-dir! "registry-release-cwd")
        now (atom 0)
        forgotten (atom [])
        log (sessions/service (backend/ednl))]
    (with-redefs [concurrent/monotonic-ms (fn [] @now)]
      (with-registry
        {:log log
         :projections {:forget! (fn [s]
                                  (swap! forgotten conj (:id s))
                                  nil)}}
        (fn [{:keys [registry]}]
          (let [s ((:create! registry) {:dir base :cwd cwd})
                id (:id s)]
            ((:append! log) s {:role :assistant
                               :content [{:type :text :text "persisted"}]})
            ((:ensure! registry) id)
            (is (identical? s ((:get log) id)))
            (reset! now 5000)
            (is (= [id] ((:reap! registry) 1000)))
            (is (nil? ((:handle registry) id)))
            (is (nil? ((:get log) id))
                "a reaped persisted session leaves the in-memory index")
            (is (= [id] @forgotten)
                "and its projection cache is dropped")
            (let [reloaded ((:session registry) id)]
              (is (= id (:id reloaded)))
              (is (= 1 (count @(:entries reloaded)))
                  "the next access reloads the persisted log")
              (is (identical? reloaded ((:get log) id))
                  "and tracks it in the log index again"))
            (let [seen (atom [])
                  attached ((:attach! registry) id
                                                (subscriber "c1" seen) {:since 0})]
              (is (= 0 (:replayed attached))
                  "a reloaded session attaches with a fresh stream"))))))))

(deftest test-delete-forgets-the-projection-cache
  (let [base (test-tmp/temp-dir! "registry-delete-proj")
        cwd (test-tmp/temp-dir! "registry-delete-cwd")
        log (sessions/service (backend/ednl))
        forgotten (atom [])
        registry (registry/service ::scope
                                   (fake-agents (atom []) (atom []) (atom []))
                                   log
                                   {:projections
                                    {:forget! (fn [s]
                                                (swap! forgotten conj (:id s))
                                                nil)}})
        s ((:create! registry) {:dir base :cwd cwd})]
    ((:append! log) s {:role :assistant
                       :content [{:type :text :text "persisted"}]})
    (let [result ((:delete-session! registry) (:file s) base)]
      (is (true? (:ok result)) "the session file is deleted")
      (is (= [(:id s)] @forgotten)
          "deleting a session drops its projection cache"))))

(deftest test-read-session-header-is-scoped-to-the-session-root
  (let [root (test-tmp/temp-dir! "registry-header-root-")
        inside (str (fs/path root "one.ednl"))
        outside (str (fs/create-temp-file {:dir "target"
                                           :prefix "outside-session-"
                                           :suffix ".ednl"}))]
    (try
      (spit inside "{:type :session :version 1 :id \"one\" :cwd \"/tmp\"}\n")
      (spit outside "{:type :session :version 1 :id \"out\" :cwd \"/tmp\"}\n")
      (with-registry
        (fn [{:keys [registry]}]
          (is (= "one" (:id ((:read-session-header registry) inside root))))
          (is (nil? ((:read-session-header registry)
                     (str (fs/path root "missing.ednl")) root)))
          (let [e (try
                    ((:read-session-header registry) outside root)
                    nil
                    (catch Exception e e))]
            (is (= :kmet.app/outside-session-root (:type (ex-data e)))))))
      (finally
        (fs/delete-tree root)
        (fs/delete-if-exists outside)))))

(deftest test-render-html-and-resume-info-on-a-stored-session
  (let [base (test-tmp/temp-dir! "registry-render-")
        cwd (test-tmp/temp-dir! "registry-render-cwd-")
        log (sessions/service (backend/ednl))
        registry (registry/service ::scope
                                   (fake-agents (atom []) (atom []) (atom []))
                                   log)
        s ((:create! registry) {:dir base :cwd cwd})]
    ((:append! log) s {:role :assistant
                       :content [{:type :text :text "rendered body"}]})
    (let [html ((:render-html! registry) (:id s))]
      (is (string? html))
      (is (re-find #"rendered body" html)
          "the registry renders the session's HTML without writing a file"))
    (let [info ((:resume-info registry) (:id s))]
      (is (map? info))
      (is (= (:id s) (:session-id info)))
      (is (= (:file s) (:session-file info)))
      (is (= cwd (:cwd info)))
      (is (string? (:session-dir info)))
      (is (vector? (:argv info)))
      (is (= "kmet" (first (:argv info))))
      (is (= (:id s) (last (:argv info)))
          "the resume argv names the stored session"))))

(deftest test-respond-is-scoped-to-its-session
  (with-registry
    (fn [{:keys [registry]}]
      (let [a ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            b ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            a-id (:id a)
            b-id (:id b)
            seen (atom [])]
        ((:attach! registry) a-id (subscriber "c1" seen) {:since 0})
        (let [answer ((:request! registry) a-id {:kind :confirm :title "Proceed?"})
              request (first @seen)]
          (is (false? ((:respond! registry) b-id
                                            {:id (:id request) :data {:confirmed true}}))
              "a client attached to another session cannot answer the request")
          (is (not (realized? answer))
              "the pending request stays open for its own session")
          (is (true? ((:respond! registry) a-id
                                           {:id (:id request) :data {:confirmed true}}))
              "the session that owns the request can answer it")
          (is (= {:confirmed true} (deref answer 1000 :timeout)))
          (is (false? ((:respond! registry) "unknown-session"
                                            {:id (:id request) :data {:confirmed false}}))
              "an unknown session answers false rather than scanning every session"))))))

(deftest test-a-non-edn-public-event-is-dropped
  (with-registry
    (fn [{:keys [registry created listeners]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            _ ((:ensure! registry) id)
            ctx (:ctx (:handle (first @created)))
            seen (atom [])]
        ((:attach! registry) id (subscriber "c1" seen) {:since 0})
        ((get @listeners ctx) {:type :message-start
                               :message {:bad (atom 1)}})
        (is (empty? @seen)
            "a public event with a live object never reaches the session stream")
        ((get @listeners ctx) {:type :message-start
                               :message {:ok true}})
        (let [record (first @seen)]
          (is (= {:ok true} (:message record)))
          (is (= record (edn/read-string (pr-str record)))))))))

(deftest test-session-events-and-context-bind-the-session
  (with-registry
    (fn [{:keys [registry created]}]
      (let [a ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            b ((:create! registry) {:dir "dir" :cwd "/tmp/other"})
            seen (atom [])]
        (with-redefs [events/emit!
                      (fn [_ctx event]
                        (swap! seen conj
                               (assoc event
                                      :bound-session (:id (extensions/get-session))
                                      :bound-mode (extensions/extension-mode)
                                      :bound-has-ui (extensions/extension-has-ui?))))
                      extensions/discover-resources!
                      (fn [ctx reason]
                        (swap! seen conj
                               {:type :resources-discover
                                :ctx ctx :reason reason
                                :bound-session (:id (extensions/get-session))})
                        {})]
          ((:session-start! registry) (:id a) {:reason :startup})
          ((:session-shutdown! registry) (:id b) {:reason :reload})
          ((:user-bash! registry) (:id a) {:command "ls"})
          ((:session-before-tree! registry) (:id b) {:preparation {:target-id "e"}})
          (is (empty? @created) "session events need no live agent")
          (is (= [(:id a) (:id b) (:id a) (:id b)]
                 (mapv :bound-session
                       (remove #(= :resources-discover (:type %)) @seen)))
              "each event ran with its own session bound")
          (is (every? #(= :rpc (:bound-mode %)) (filter :bound-mode @seen)))
          (is (not-any? true? (map :bound-has-ui @seen)))
          (let [disc (first (filter #(= :resources-discover (:type %)) @seen))]
            (is (= :startup (:reason disc)))
            (is (= (:id a) (:bound-session disc))
                "resource discovery sees the startup session"))
          (let [x (atom nil)]
            ((:with-context registry) (:id a)
                                      (fn [] (reset! x (:id (extensions/get-session)))))
            (is (= (:id a) @x)
                "an extension command's with-context binding reads its session")))))))

(deftest test-local-ui-capabilities-join-the-session-front-end
  (with-registry
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            custom (fn [_factory _opts] :local-panel)]
        (is (false? ((:with-context registry) id
                                              #(extensions/extension-has-ui?))))
        ((:set-local-ui! registry) {:custom custom})
        ((:with-context registry) id
                                  (fn []
                                    (is (true? (extensions/extension-has-ui?)))
                                    (is (identical? custom (extensions/ui-capability :custom)))
                                    (is (= :local-panel (extensions/ui-custom custom {})))))
        ((:set-local-ui! registry) nil)
        (is (false? ((:with-context registry) id
                                              #(extensions/extension-has-ui?))))))))

(deftest test-pending-requests-are-bounded
  (with-registry
    {:max-pending 1}
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            seen (atom [])]
        ((:attach! registry) id (subscriber "c1" seen) {:since 0})
        (let [answer ((:request! registry) id {:kind :confirm})
              request (first (filter #(= :ui-request (:type %)) @seen))]
          (is (some? answer) "the first request is pending")
          (is (nil? ((:request! registry) id {:kind :confirm}))
              "a request past max-pending is refused without broadcasting")
          (is (= 1 (count (filter #(= :ui-request (:type %)) @seen))))
          (is (true? ((:respond! registry) id {:id (:id request)
                                               :data {:confirmed true}})))
          (is (= {:confirmed true} (deref answer 1000 :timeout)))
          (is (some? ((:request! registry) id {:kind :confirm}))
              "the slot is free again after resolution"))))))

(deftest test-interaction-descriptor-and-answer-map-round-trip
  (with-registry
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            seen (atom [])
            respond! (:respond! registry)]
        ((:attach! registry) id (subscriber "c1" seen) {:since 0})
        (let [descriptor {:kind :form :title "Settings" :message "Fill"
                          :items [{:id :a :label "A"}]
                          :fields [{:id :name :kind :input :label "Name"
                                    :default "Ada"}]
                          :actions [{:id :submit :label "Save"}
                                    {:id :cancel :label "Cancel"}]
                          :default {:cancelled true}
                          :timeout-ms 5000}
              answer ((:request! registry) id descriptor)
              record (first (filter #(= :ui-request (:type %)) @seen))]
          (is (= :hub (:source record)))
          (is (= :form (:kind record)))
          (is (= (:fields descriptor) (:fields record)))
          (is (= (:actions descriptor) (:actions record)))
          (is (= (:default descriptor) (:default record)))
          (is (= 5000 (:timeout-ms record)))
          (is (= record (edn/read-string (pr-str record))))
          (is (thrown? clojure.lang.ExceptionInfo
                       (respond! id {:id (:id record)
                                     :answer {:values "bad"}})))
          (is (true? (respond! id {:id (:id record)
                                   :answer {:values {:name "Grace"}
                                            :action :submit}})))
          (is (= {:values {:name "Grace"} :action :submit}
                 (deref answer 1000 :timeout))))
        (let [before (count (filter #(= :ui-request (:type %)) @seen))]
          (is (thrown? clojure.lang.ExceptionInfo
                       ((:request! registry) id {:kind :bogus :title "x"})))
          (is (= before (count (filter #(= :ui-request (:type %)) @seen)))
              "an unknown interaction kind is refused, not broadcast"))
        (let [answer ((:request! registry) id {:kind :wait :title "Waiting"
                                               :source :extension
                                               :timeout-ms 10})
              record (last (filter #(= :ui-request (:type %)) @seen))]
          (is (= :extension (:source record)))
          (is (= :wait (:kind record)))
          (is (true? (respond! id {:id (:id record)
                                   :answer {:cancelled true}})))
          (is (= {:cancelled true} (deref answer 1000 :timeout))))))))

(deftest test-an-invalid-interaction-answer-keeps-the-pending-request-open
  (with-registry
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            seen (atom [])
            respond! (:respond! registry)]
        ((:attach! registry) id (subscriber "c1" seen) {:since 0})
        (let [answer ((:request! registry) id {:kind :confirm :title "Go?"})
              record (first @seen)]
          (is (thrown? clojure.lang.ExceptionInfo
                       (respond! id {:id (:id record)
                                     :answer {:value "yes"}})))
          (is (not (realized? answer)))
          (is (true? (respond! id {:id (:id record)
                                   :answer {:value true}})))
          (is (= {:value true} (deref answer 1000 :timeout))))))))

(defn- record-in
  [seen pred]
  (first (filter pred @seen)))

(defn- wait-record
  [seen pred]
  (support/wait-until #(some? (record-in seen pred)) 5000))

(defn- await-value
  [a]
  (support/wait-until #(some? @a) 5000)
  @a)

(defn- ui-request-of
  [kind title]
  (fn [record]
    (and (= :ui-request (:type record))
         (or (nil? kind) (= kind (:kind record)))
         (or (nil? title) (= title (:title record))))))

(defn- resolution-of
  [reason]
  (fn [record]
    (and (= :request-resolved (:type record))
         (= reason (:reason record)))))

(defn- start-asking!
  "Start a flow on session ID that asks DESCRIPTOR once, stores its step result
   in RESULT and returns the flow id."
  [registry id opts descriptor result]
  ((:start-flow! registry) id opts
                           (fn [flow]
                             (reset! result ((:ask! flow) descriptor)))))

(deftest test-a-hub-flow-runs-one-shot-steps-on-a-worker
  (with-registry
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            seen (atom [])
            caller (Thread/currentThread)
            worker (atom nil)
            bound (atom nil)
            finished (promise)
            start! (:start-flow! registry)]
        ((:attach! registry) id (subscriber "c1" seen) {:since 0})
        (let [flow-id (start! id
                              {:origin "c1" :scope :initiator}
                              (fn [flow]
                                (reset! worker (Thread/currentThread))
                                (reset! bound (:id (extensions/get-session)))
                                (let [ask! (:ask! flow)
                                      r1 (ask! {:kind :input :title "Name?"})
                                      r2 (ask! {:kind :confirm :title "Proceed?"})]
                                  (deliver finished
                                           {:r1 r1 :r2 r2
                                            :final {:name (:value r1)
                                                    :confirmed (:value r2)}}))))]
          (is (some? flow-id))
          (is (wait-record seen (ui-request-of :input nil))
              "the first step is published")
          (let [flows ((:flows registry) id)]
            (is (= [flow-id] (mapv :id flows)))
            (is (= "c1" (:origin (first flows))))
            (is (= :initiator (:scope (first flows)))))
          (let [first-request (record-in seen (ui-request-of :input nil))]
            (is (= first-request (edn/read-string (pr-str first-request))))
            (is (true? ((:respond! registry)
                        id {:id (:id first-request)
                            :answer {:value "Ada"}}
                        "c1"))))
          (is (wait-record seen (ui-request-of :confirm nil))
              "the second step starts only after the first answer")
          (let [first-request (record-in seen (ui-request-of :input nil))
                second-request (record-in seen (ui-request-of :confirm nil))]
            (is (not= (:id first-request) (:id second-request))
                "each step is a fresh one-shot request")
            (is (false? ((:respond! registry)
                         id {:id (:id first-request)
                             :answer {:value "late"}}
                         "c1"))
                "a stale answer to the previous step is rejected")
            (is (false? ((:respond! registry)
                         id {:id "ui-future"
                             :answer {:value true}}
                         "c1"))
                "an out-of-order answer is rejected")
            (is (true? ((:respond! registry)
                        id {:id (:id second-request)
                            :answer {:value true}}
                        "c1"))))
          (let [{:keys [r1 r2 final]} (deref finished 5000 ::timeout)]
            (is (= :answered (:reason r1)))
            (is (= "Ada" (:value r1)))
            (is (= :answered (:reason r2)))
            (is (true? (:value r2)))
            (is (= {:name "Ada" :confirmed true} final)
                "the hub flow computes the final result from its steps"))
          (is (support/wait-until #(empty? ((:flows registry) id)) 5000))
          (is (not (identical? caller @worker))
              "the flow runs on a hub worker, not the calling thread")
          (is (= id @bound) "session context is bound inside the flow"))))))

(deftest test-a-flow-cancels-on-explicit-cancel-and-timeout
  (with-registry
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            seen (atom [])
            result (atom nil)]
        ((:attach! registry) id (subscriber "c1" seen) {:since 0})
        (let [flow-id (start-asking! registry id
                                     {:origin "c1" :scope :initiator}
                                     {:kind :input :title "Cancel?"
                                      :timeout-ms 5000}
                                     result)]
          (is (wait-record seen (ui-request-of nil nil)))
          (is (true? ((:cancel-flow! registry) id flow-id :cancelled))))
        (let [r (await-value result)]
          (is (= :cancelled (:reason r)))
          (is (= {:cancelled true :value nil} (:answer r))))
        (is (empty? ((:flows registry) id)))
        (is (wait-record seen (resolution-of :cancelled)))
        (reset! result nil)
        (start-asking! registry id {:origin "c1"}
                       {:kind :input :title "Quick?" :timeout-ms 30}
                       result)
        (let [r (await-value result)]
          (is (= :timeout (:reason r)))
          (is (= {:cancelled true :value nil} (:answer r))))
        (is (support/wait-until #(empty? ((:flows registry) id)) 5000))
        (is (wait-record seen (resolution-of :timeout))
            "a step timeout resolves the question and cleans up the flow")))))

(deftest test-a-flow-cancels-on-disconnect-move-and-dispose
  (with-registry
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            seen (atom [])
            result (atom nil)]
        ((:attach! registry) id (subscriber "c1" seen) {:since 0})
        (start-asking! registry id {:origin "c1"}
                       {:kind :confirm :title "Away?"}
                       result)
        (is (wait-record seen (ui-request-of :confirm "Away?")))
        ((:detach! registry) id "c1")
        (is (= :detached (:reason (await-value result))))
        (is (empty? ((:flows registry) id)))
        ((:attach! registry) id (subscriber "c2" seen) {:since 0})
        (is (= "flow-moved" ((:rekey! registry) id (assoc s :id "flow-moved"))))
        ((:attach! registry) "flow-moved" (subscriber "c3" seen) {:since 0})
        (let [moved-result (atom nil)]
          (start-asking! registry "flow-moved" {:origin "c3"}
                         {:kind :confirm :title "Move?"}
                         moved-result)
          (is (wait-record seen (ui-request-of :confirm "Move?")))
          ((:rekey! registry) "flow-moved"
                              (assoc ((:session registry) "flow-moved")
                                     :id "flow-moved-again"))
          (is (= :detached (:reason (await-value moved-result))))
          (is (empty? ((:flows registry) "flow-moved-again"))))
        (reset! result nil)
        ((:attach! registry) "flow-moved-again"
                             (subscriber "c4" seen) {:since 0})
        (start-asking! registry "flow-moved-again" {:origin "c4"}
                       {:kind :confirm :title "Dispose?"}
                       result)
        (is (wait-record seen (ui-request-of :confirm "Dispose?")))
        ((:dispose! registry) "flow-moved-again")
        (is (= :cancelled (:reason (await-value result))))
        (is (empty? ((:flows registry) "flow-moved-again")))))))

(deftest test-the-command-context-carries-the-flow-helper
  (with-registry
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            seen (atom [])
            helper (atom nil)
            result (atom nil)]
        (commands/register-command!
         {:name "flowtest"
          :description "start a hub flow"
          :handler (fn [{:keys [interaction]} _]
                     (reset! helper interaction)
                     ((:start! interaction)
                      (fn [flow]
                        (reset! result ((:ask! flow)
                                        {:kind :input :title "Helper?"}))))
                     nil)})
        (try
          ((:attach! registry) id (subscriber "c1" seen) {:since 0})
          ((:attach! registry) id (subscriber "c2" seen) {:since 0})
          ((:execute-command! registry) id "/flowtest" :interactive {}
                                        {:origin "c1"})
          (is (= id (:session @helper)))
          (is (= "c1" (:origin @helper)))
          (is (every? (fn [k] (fn? (get @helper k)))
                      [:start! :cancel! :cancel-all!]))
          (is (= ["c1"] (mapv :origin ((:flows @helper)))))
          (is (wait-record seen (ui-request-of :input "Helper?")))
          ((:detach! registry) id "c1")
          (is (= :cancelled (:reason (await-value result)))
              "detaching the command's client cancels its flow while another client remains")
          (is (support/wait-until #(empty? ((:flows @helper))) 5000))
          (finally
            (commands/unregister-command! "flowtest")))))))

(defn- interaction-traffic?
  "True for a pending interaction request descriptor or its resolution, not
   for extension output records."
  [record]
  (or (and (= :ui-request (:type record))
           (some? (:kind record)))
      (= :request-resolved (:type record))))

(deftest test-client-command-flows-default-to-initiator-delivery
  (with-registry
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            seen-c1 (atom [])
            seen-c2 (atom [])
            result (atom nil)
            respond! (:respond! registry)]
        ((:attach! registry) id (subscriber "c1" seen-c1) {:since 0})
        ((:attach! registry) id (subscriber "c2" seen-c2) {:since 0})
        (let [flow-id (start-asking! registry id {:origin "c1"}
                                     {:kind :input :title "Private?"}
                                     result)]
          (is (wait-record seen-c1 (ui-request-of :input "Private?")))
          (let [request (record-in seen-c1 (ui-request-of :input "Private?"))
                flow (first (filter #(= flow-id (:id %))
                                    ((:flows registry) id)))]
            (is (= :initiator (:scope flow)))
            (is (empty? @seen-c2)
                "a client-command flow defaults to initiator-only delivery")
            (is (false? (respond! id {:id (:id request)
                                      :answer {:value "no"}} "c2")))
            (is (false? (respond! id {:id (:id request)
                                      :answer {:value "no"}}))
                "an unnamed caller cannot answer an initiator request")
            (is (true? (respond! id {:id (:id request)
                                     :answer {:value "Ada"}} "c1")))
            (is (= :answered (:reason (await-value result))))
            (is (= "Ada" (:value @result)))
            (is (wait-record seen-c1 (resolution-of :answered)))
            (is (not-any? interaction-traffic? @seen-c2)
                "non-origin clients receive neither the request nor its resolution")
            (let [late (atom [])
                  attached ((:attach! registry) id
                                                (subscriber "c3" late)
                                                {:since 0})]
              (is (zero? (:replayed attached)))
              (is (empty? @late)
                  "a late subscriber does not replay another connection's request"))))))))

(deftest test-session-scoped-flows-broadcast-and-override
  (with-registry
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            seen-c1 (atom [])
            seen-c2 (atom [])
            result (atom nil)]
        ((:attach! registry) id (subscriber "c1" seen-c1) {:since 0})
        ((:attach! registry) id (subscriber "c2" seen-c2) {:since 0})
        (start-asking! registry id {} {:kind :confirm :title "Hub?"} result)
        (is (= :session (:scope (first ((:flows registry) id))))
            "a hub-run flow defaults to session broadcast")
        (is (wait-record seen-c1 (ui-request-of :confirm "Hub?")))
        (is (wait-record seen-c2 (ui-request-of :confirm "Hub?")))
        (let [seen-c3 (atom [])
              attached ((:attach! registry) id (subscriber "c3" seen-c3)
                                            {:since 0})]
          (is (= 1 (:replayed attached))
              "a late subscriber replays the pending session request")
          (is (some (ui-request-of :confirm "Hub?") @seen-c3)))
        (let [request (record-in seen-c2 (ui-request-of :confirm "Hub?"))]
          (is (true? ((:respond! registry)
                      id {:id (:id request) :answer {:value true}} "c2")))
          (is (false? ((:respond! registry)
                       id {:id (:id request) :answer {:value false}} "c3"))
              "the first answer wins"))
        (is (= :answered (:reason (await-value result))))
        (is (wait-record seen-c1 (resolution-of :answered)))
        (let [seen-a (atom [])
              seen-b (atom [])
              override-result (atom nil)]
          ((:attach! registry) id (subscriber "c4" seen-a) {:since 0})
          ((:attach! registry) id (subscriber "c5" seen-b) {:since 0})
          (start-asking! registry id {:origin "c4" :scope :session}
                         {:kind :select :title "All pick?"
                          :items ["a" "b"]}
                         override-result)
          (is (wait-record seen-a (ui-request-of :select "All pick?")))
          (is (wait-record seen-b (ui-request-of :select "All pick?"))
              "an explicit :scope :session overrides the initiator default")
          (is (= :session
                 (:scope (first (filter #(= "c4" (:origin %))
                                        ((:flows registry) id))))))
          (let [request (record-in seen-b (ui-request-of :select "All pick?"))]
            (is (true? ((:respond! registry)
                        id {:id (:id request) :answer {:value "b"}} "c5")))
            (is (false? ((:respond! registry)
                         id {:id (:id request) :answer {:value "a"}} "c4"))))
          (is (= :answered (:reason (await-value override-result))))
          (is (wait-record seen-a (resolution-of :answered))))))))

(deftest test-secret-interactions-force-initiator-delivery
  (with-registry
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            seen-c1 (atom [])
            seen-c2 (atom [])]
        ((:attach! registry) id (subscriber "c1" seen-c1) {:since 0})
        ((:attach! registry) id (subscriber "c2" seen-c2) {:since 0})
        (let [answer ((:request! registry) id
                                           {:kind :input :title "Token?"
                                            :secret? true :scope :session}
                                           {:origin "c1"})]
          (is (some? answer))
          (is (wait-record seen-c1 (ui-request-of :input "Token?")))
          (is (empty? @seen-c2)
              "a secret descriptor forces initiator delivery over :scope :session")
          (let [request (record-in seen-c1 (ui-request-of :input "Token?"))]
            (is (false? ((:respond! registry)
                         id {:id (:id request) :answer {:value "x"}} "c2")))
            (is (true? ((:respond! registry)
                        id {:id (:id request) :answer {:value "tok"}} "c1"))))
          (is (= "tok" (:value (deref answer 1000 :timeout)))))
        (let [before-a (count @seen-c1)
              before-b (count @seen-c2)
              answer ((:request! registry) id
                                           {:kind :input :title "Lonely?" :secret? true})]
          (is (nil? answer)
              "a secret request with no originating connection is not delivered")
          (is (= before-a (count @seen-c1)))
          (is (= before-b (count @seen-c2))))
        (let [result (atom nil)
              flow-id (start-asking! registry id
                                     {:origin "c1" :scope :session}
                                     {:kind :form
                                      :title "Credentials"
                                      :fields [{:id :key :kind :input :secret? true}]
                                      :actions [:submit]}
                                     result)]
          (is (some? flow-id))
          (is (wait-record seen-c1 (ui-request-of :form "Credentials")))
          (is (empty? @seen-c2)
              "a secret field in one flow step forces that step to the initiator")
          (let [request (record-in seen-c1 (ui-request-of :form "Credentials"))]
            (is (true? ((:respond! registry)
                        id {:id (:id request)
                            :answer {:values {:key "k"} :action :submit}}
                        "c1"))))
          (is (= :answered (:reason (await-value result))))
          (is (= {:key "k"} (:value @result))))))))

(deftest test-initiator-request-is-private-replayed-to-origin-and-cancelled-on-detach
  (with-registry
    {:max-records 1}
    (fn [{:keys [registry]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            seen-c1 (atom [])
            seen-c2 (atom [])]
        ((:attach! registry) id (subscriber "c1" seen-c1) {:since 0})
        ((:attach! registry) id (subscriber "c2" seen-c2) {:since 0})
        (let [answer ((:request! registry) id
                                           {:kind :confirm :title "Private?"}
                                           {:origin "c1"})]
          (is (some? answer))
          (is (wait-record seen-c1 (ui-request-of :confirm "Private?")))
          (is (empty? @seen-c2))
          (let [request (record-in seen-c1 (ui-request-of :confirm "Private?"))]
            (is (false? ((:respond! registry)
                         id {:id (:id request) :answer {:value true}} "c2"))
                "only the initiating connection may answer")
            ((:ui! registry) id {:method :notify :message "evicts the request"})
            (is (wait-record seen-c2 (fn [record]
                                       (= :notify (:method record))))
                "the broadcast output record reaches every subscriber")
            (let [late2 (atom [])
                  attached2 ((:attach! registry) id
                                                 (subscriber "c2-late" late2)
                                                 {:since 0})]
              (is (= 1 (:replayed attached2)))
              (is (not-any? interaction-traffic? @late2)
                  "a non-origin late subscriber does not replay the private request"))
            (let [before (count @seen-c1)
                  attached1 ((:attach! registry) id
                                                 (subscriber "c1" seen-c1)
                                                 {:since 0})]
              (is (= 2 (:replayed attached1))
                  "the origin's replay gets the evicted pending request and the ring")
              (is (some #(and (= :ui-request (:type %))
                              (= (:id request) (:id %)))
                        (drop before @seen-c1))
                  "pending-records supplies the evicted request to its origin"))
            (is (true? ((:respond! registry)
                        id {:id (:id request) :answer {:value true}} "c1")))
            (is (= {:value true} (deref answer 1000 :timeout)))))
        (let [answer ((:request! registry) id
                                           {:kind :confirm :title "Detach?"}
                                           {:origin "c1"})]
          (is (some? answer))
          (is (wait-record seen-c1 (ui-request-of :confirm "Detach?")))
          (let [request (record-in seen-c1 (ui-request-of :confirm "Detach?"))]
            ((:detach! registry) id "c1")
            (is (= {:cancelled true :value nil} (deref answer 1000 :timeout))
                "detaching the initiator cancels its pending request")
            (is (not-any? interaction-traffic? @seen-c2)
                "other subscribers never see the private request or cancellation")
            (let [late (atom [])]
              ((:attach! registry) id (subscriber "c3" late) {:since 0})
              (is (not-any? #(= (:id request) (:id %)) @late)
                  "late replay hides the cancelled private interaction"))))))))

(defn- bash-record
  [seen type]
  (first (filter #(= type (:type %)) @seen)))

(defn- signalling-bash
  "A fake executor that announces ENTERED, waits for the job's cancel signal,
   and returns a cancelled result (with OUTPUT streamed when given)."
  [entered output]
  (fn [opts]
    (deliver entered true)
    (support/wait-until #(boolean @(:signal opts)) 5000)
    (when output ((:on-chunk opts) output))
    {:output (or output "") :exit-code nil :cancelled true
     :truncated false :truncation nil :full-output-path nil}))

(deftest test-interactive-bash-streams-records-and-records-the-result
  (with-registry
    (fn [{:keys [registry sent]}]
      (let [cwd (str (fs/cwd))
            s ((:create! registry) {:dir "dir" :cwd cwd})
            id (:id s)
            seen (atom [])
            calls (atom [])
            started (promise)
            release (promise)]
        ((:attach! registry) id (subscriber "c1" seen) {:since 0})
        (with-redefs [events/emit! (fn [_ctx _event] nil)
                      runtime/shell (constantly {:shell-path "/bin/zsh"
                                                 :command-prefix "USER_SHELL=one"})
                      bash-exec/execute-bash
                      (fn [opts]
                        (swap! calls conj opts)
                        (deliver started true)
                        (deref release 5000 :timeout)
                        ((:on-chunk opts) "hi\n")
                        {:output "hi\n" :exit-code 0 :cancelled false
                         :truncated false :truncation nil :full-output-path nil})]
          (let [res ((:start-bash! registry) id "echo hi" false)]
            (is (true? (:started res)))
            (is (string? (:bash-id res)))
            (is (= {:started false :reason :busy}
                   ((:start-bash! registry) id "echo again" false))
                "one interactive bash command per session")
            (is (deref started 2000 false))
            (is (support/wait-until
                 #(some (fn [r] (= :bash-start (:type r))) @seen)
                 2000))
            (deliver release true)
            (is (support/wait-until
                 #(some (fn [r] (= :bash-end (:type r))) @seen)
                 5000))
            (let [start (bash-record seen :bash-start)
                  out (bash-record seen :bash-output)
                  end (bash-record seen :bash-end)
                  opts (first @calls)
                  recorded (first (filter #(= :add-bash-result (second %)) @sent))]
              (is (= #{(:bash-id res)}
                     (set (map :bash-id
                               (filter #(#{:bash-start :bash-output :bash-end}
                                         (:type %))
                                       @seen)))))
              (is (= "echo hi" (:command start)))
              (is (false? (:exclude-from-context? start)))
              (is (= cwd (:cwd start)))
              (is (= "hi\n" (:chunk out)))
              (is (= 0 (get-in end [:result :exit-code])))
              (is (= (:bash-id res) (:bash-id start) (:bash-id out) (:bash-id end)))
              (is (= "echo hi" (:command opts)))
              (is (= cwd (:cwd opts)))
              (is (= "/bin/zsh" (:shell-path opts)))
              (is (= "USER_SHELL=one" (:command-prefix opts)))
              (is (= id (get-in opts [:env "KMET_SESSION_ID"])))
              (is (= 300 (:timeout opts)))
              (is (some? recorded) "the hub records the result through the agent")
              (is (= "echo hi" (nth recorded 2)))
              (is (= "hi\n" (get-in recorded [3 :output])))
              (is (false? (nth recorded 4))))))))))

(deftest test-abort-bash-cancels-and-records-the-cancelled-result
  (with-registry
    (fn [{:keys [registry sent]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            seen (atom [])
            entered (promise)]
        ((:attach! registry) id (subscriber "c1" seen) {:since 0})
        (with-redefs [events/emit! (fn [_ctx _event] nil)
                      bash-exec/execute-bash (signalling-bash entered "partial")]
          (is (true? (:started ((:start-bash! registry) id "sleep 5" false))))
          (is (deref entered 2000 false))
          (is (true? ((:abort-bash! registry) id)))
          (is (false? ((:abort-bash! registry) id))
              "a duplicate cancel reports no new action")
          (is (support/wait-until #(some? (bash-record seen :bash-end)) 5000))
          (is (some? (bash-record seen :bash-cancel)))
          (is (true? (get-in (bash-record seen :bash-end) [:result :cancelled])))
          (is (some #(= :add-bash-result (second %)) @sent))
          (is (false? ((:abort-bash! registry) id))
              "an idle session has nothing to cancel"))))))

(deftest test-a-session-move-settles-bash-before-moving
  (with-registry
    (fn [{:keys [registry sent]}]
      (let [s ((:create! registry) {:dir "dir" :cwd "/tmp/project"})
            id (:id s)
            seen (atom [])
            entered (promise)]
        ((:attach! registry) id (subscriber "c1" seen) {:since 0})
        (with-redefs [events/emit! (fn [_ctx _event] nil)
                      bash-exec/execute-bash (signalling-bash entered nil)]
          (is (true? (:started ((:start-bash! registry) id "sleep 5" false))))
          (is (deref entered 2000 false))
          (is (= {:cancelled false} ((:new-session! registry) id)))
          (let [recorded (first (filter #(= :add-bash-result (second %)) @sent))
                moved (first (filter #(= :new-session (second %)) @sent))]
            (is (some? recorded))
            (is (some? moved))
            (is (< (.indexOf ^java.util.List @sent recorded)
                   (.indexOf ^java.util.List @sent moved))
                "the cancelled result is recorded before the session moves")
            (is (= true (get-in recorded [3 :cancelled])))))))))
