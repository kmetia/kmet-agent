(ns kmet.app.test-client
  "The in-process protocol client's conformance: commands are EDN maps,
   responses and event records are EDN maps, attach replays, a truncation gap
   precedes the replay, and a detached client owns no session."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.test :refer [deftest is]]
            [kmet.app.client :as client]
            [kmet.app.client.stream :as stream]
            [kmet.app.client.world :as world]
            [kmet.app.protocol :as protocol]
            [kmet.app.session.core :as session]
            [kmet.test-tmp :as test-tmp]))

(defn- fake-session
  "A session-shaped map with the atoms the EDN summary reads."
  [id file cwd]
  {:id id :file file :cwd cwd
   :leaf-id (atom nil) :entries (atom []) :lock (Object.)})

(defn- fake-registry
  "A registry-shaped value for the client's protocol test: sessions are maps,
   attaches send their replay immediately, and submit! emits one event to every
   subscriber of the session."
  []
  (let [sessions (atom {"gap" (assoc (fake-session "gap" "gap.ednl" "/tmp/gap")
                                     :first-seq 5
                                     :records [{:type :message-start
                                                :session "gap"
                                                :seq 5}])})
        subscribers (atom {})
        next-id (atom 0)
        last-create (atom nil)
        last-resolve (atom nil)
        last-request (atom nil)
        last-new-session (atom nil)
        last-list (atom nil)
        emit! (fn [session record]
                (doseq [[_ subscriber] (get @subscribers session)]
                  ((:send! subscriber) record)))]
    {:create! (fn [opts]
                (reset! last-create opts)
                (let [id (str "s" (swap! next-id inc))
                      cwd (:cwd opts)
                      session (fake-session id (str id ".ednl") cwd)]
                  (swap! sessions assoc id session)
                  session))
     :last-create last-create
     :last-resolve last-resolve
     :last-new-session last-new-session
     :last-list last-list
     :attach! (fn [id subscriber {:keys [since]}]
                (when-not (get @sessions id)
                  (throw (ex-info "unknown session" {:session id})))
                (swap! subscribers assoc-in [id (:id subscriber)] subscriber)
                (let [session (get @sessions id)
                      records (filter #(> (:seq %) (or since 0))
                                      (:records session))
                      first-seq (:first-seq session 1)]
                  (doseq [record records] ((:send! subscriber) record))
                  {:session (assoc (select-keys session [:id :file :cwd])
                                   :leaf-id (some-> (:leaf-id session) deref))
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
     :send! (fn [_id message _opts] (if message :sent :continued))
     :steer! (fn [_id _text] :queued)
     :follow-up! (fn [_id _text] :queued)
     :cancel! (fn [_id _opts] nil)
     :state (fn [id] {:session (select-keys (get @sessions id) [:id :file :cwd])
                      :live? false :status :idle :attached 1
                      :model "m1" :thinking-level :off})
     :entries (fn [_id] [])
     :list (fn [dir]
             (reset! last-list dir)
             (mapv #(select-keys % [:id :file :cwd]) (vals @sessions)))
     :load! (fn [path & [_opts]]
              (let [id (str "load-" path)
                    session (fake-session id path "/tmp/loaded")]
                (swap! sessions assoc id session)
                session))
     :resolve! (fn [path base-dir & [opts]]
                 (reset! last-resolve {:path path :base-dir base-dir :create-opts opts})
                 (let [id (str "resolved-" path)
                       session (fake-session id path "/tmp/resolved")]
                   (swap! sessions assoc id session)
                   session))
     :commands (fn [_id frontend] [{:name "help" :source :builtin :frontend frontend}])
     :tools (fn [_id] {:tools [{:name "read" :enabled? true}] :enabled ["read"]})
     :resources (fn [_id] {:available [{:kind :resource :type :tool :name "read"}]
                           :unavailable {:global [] :project []}})
     :set-resource! (fn [_id _change] nil)
     :set-active-tools (fn [_id _names] nil)
     :add-context-message! (fn [_id message] message)
     :add-bash-result! (fn [_id command result exclude?] [command result exclude?])
     :start-bash! (fn [_id command _exclude?]
                    {:started true :bash-id (str "bash-" command)})
     :abort-bash! (fn [_id] false)
     :refresh-resources! (fn [_id kinds] kinds)
     :handle (fn [_id] nil)
     :get-active-tools (fn [_id] nil)
     :session (fn [id] (get @sessions id))
     :set-model! (fn [_id model] model)
     :set-model-by-id! (fn [_id provider model] [provider model])
     :switch-model! (fn [_id model level] [model level])
     :switch-model-by-id! (fn [_id provider model level] [provider model level])
     :set-auto-compaction! (fn [_id enabled?] enabled?)
     :refresh-loop-stages! (fn [_id] :refreshed)
     :apply-run-tools! (fn [_id entries] entries)
     :queue-compaction-message! (fn [_id message mode] [message mode])
     :abort-compaction! (fn [_id] :aborted)
     :clear-compaction-queue! (fn [_id] :cleared)
     :branch-summary! (fn [_id entries _custom signal _replace]
                        (swap! signal (constantly false))
                        {:summary (str (count entries))})
     :cycle-model! (fn [_id & _] "m2")
     :set-thinking-level! (fn [_id level] level)
     :cycle-thinking-level! (fn [_id] :low)
     :set-config! (fn [_id config] config)
     :set-scoped-models! (fn [_id models] models)
     :set-run-options! (fn [_id options] options)
     :set-session-name! (fn [_id name] name)
     :rename-session! (fn [_path name _base-dir] name)
     :delete-session! (fn [_path _base-dir] {:ok true})
     :export! (fn [_id {:keys [format path]}]
                (str "exported-" (name format) "-" path))
     :render-html! (fn [_id] "<!DOCTYPE html>")
     :resume-info (fn [_id] {:session-id "s1"
                             :session-file "s1.ednl"
                             :session-dir "/tmp/sessions"
                             :argv ["kmet" "--session" "s1"]
                             :cwd "/tmp/project"})
     :read-session-header (fn [_path _base-dir] nil)
     :rebuild-system-prompt! (fn [_id opts] (str "prompt:" (:cwd opts)))
     :rekey! (fn [old-id session]
               (swap! sessions (fn [m] (-> m (dissoc old-id) (assoc (:id session) session))))
               (:id session))
     :new-session! (fn [_id & [opts]]
                     (reset! last-new-session opts)
                     (let [id (str "s" (swap! next-id inc))
                           session (fake-session id (str id ".ednl") "/tmp/new")]
                       (swap! sessions assoc id session)
                       {:session session}))
     :fork! (fn [_id entry-id]
              (let [id (str "s" (swap! next-id inc))
                    session (fake-session id (str id ".ednl") "/tmp/fork")]
                (swap! sessions assoc id session)
                {:session session :entry entry-id}))
     :clone! (fn [_id]
               (let [id (str "s" (swap! next-id inc))
                     session (fake-session id (str id ".ednl") "/tmp/clone")]
                 (swap! sessions assoc id session)
                 {:session session}))
     :branch-session! (fn [_id opts]
                        {:role :branch_summary :summary "moved"
                         :target-leaf (:target-leaf opts)})
     :resume-session! (fn [_id path]
                        (let [id (str "resumed-" (swap! next-id inc))
                              session (fake-session id path "/tmp/resumed")]
                          (swap! sessions assoc id session)
                          {:session session}))
     :switch-session! (fn [_id path] {:cancelled false :path path})
     :import-session! (fn [_id path]
                        (let [id (str "imported-" (swap! next-id inc))
                              session (fake-session id (str id ".ednl") "/tmp/imported")]
                          (swap! sessions assoc id session)
                          {:session session :source path :path (:file session)}))
     :request-compaction! (fn [_id _instructions _opts] :scheduled)
     :tree (fn [_id] [{:id "root" :children []}])
     :last-request last-request
     :request! (fn [_id request _opts]
                 (reset! last-request request)
                 (doto (promise)
                   (deliver (case (:kind request)
                              :confirm {:confirmed false}
                              :select {:value "picked"}
                              {:cancelled true}))))
     :respond! (fn [_id _record _origin] true)
     :ui! (fn [id record]
            (let [record (assoc record :type :ui-request :id "ui-1" :session id :seq 7)]
              (emit! id record)
              record))}))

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

(deftest test-in-process-connection-applies-the-auth-world
  (let [registry (fake-registry)
        cwd (str (fs/cwd))
        service (client/service registry {:settings {:session-dir "/tmp/sessions"}})
        c ((:connect! service)
           {:cwd cwd
            :model "m"
            :create-opts {:presets [:bundle/gated]}})
        response ((:send! c) {:type :create-session :id "c1"})]
    (is (true? (:success response)))
    (let [opts @(:last-create registry)]
      (is (= cwd (:cwd opts)))
      (is (= (session/session-dir-for-cwd "/tmp/sessions" cwd) (:dir opts))
          "the in-process client shares the hub's process session root")
      (is (= {:model "m"}
             (select-keys (:create-opts opts) [:model :session-dir]))
          "the connection's run overrides ride the creation options")
      (is (= [:bundle/gated] (get-in opts [:create-opts :presets]))))
    (let [resolved ((:send! c) {:type :resolve-session :id "r1" :path "abc"})
          call @(:last-resolve registry)]
      (is (true? (:success resolved)))
      (is (= "/tmp/sessions" (:base-dir call)))
      (is (= {:model "m"}
             (select-keys (:create-opts call) [:model :session-dir])))
      (is (= [:bundle/gated] (get-in call [:create-opts :presets]))))
    (is (= :kmet.app/forbidden-create-option
           (try ((:connect! service) {:cwd cwd :session-dir "/tmp/other"})
                nil
                (catch Exception e (:type (ex-data e)))))
        "even an in-process connection cannot send :session-dir")))

(deftest test-auth-config-is-retired
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"\:config is retired"
                        ((:connect! (client/service (fake-registry)))
                         {:cwd (str (fs/cwd)) :config {:model "m"}}))
      "a connection's full loaded config is refused by name"))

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
    (is (false? (:success ((:send! c) {:type :attach :id "a2"
                                       :session "missing"}))))
    (is (= "s1" ((:session c)))
        "a failed attach leaves the current attachment alone")
    ((:send! c) {:type :detach :id "d1" :session "s1"})
    (is (nil? ((:session c))))
    (is (= :get-state (:command ((:send! c) {:type :get-state :id "g1"}))))
    (is (= :list-sessions
           (:command ((:send! c) {:type :list-sessions :id "l1" :dir "d"}))))))

(deftest test-list-sessions-scopes-by-cwd-and-bounds-transcripts
  (let [registry (fake-registry)
        c ((:connect! (client/service registry)))]
    ((:send! c) {:type :list-sessions :id "l1" :dir "/sessions" :cwd "/p/one"})
    (is (= (str (fs/path "/sessions" (session/encode-cwd "/p/one")))
           @(:last-list registry))
        "a :cwd scopes the listing to its cwd-encoded directory"))
  (with-redefs [protocol/max-record-bytes 200]
    (let [sessions [{:id "s1" :path "/s/a.ednl" :cwd "/p"
                     :all-messages-text (apply str (repeat 1000 "x"))}]
          registry (assoc (fake-registry)
                          :list (fn [_] sessions))
          c ((:connect! (client/service registry)))
          response ((:send! c) {:type :list-sessions :id "l2" :dir "/s"})]
      (is (true? (:success response)))
      (is (= [{:id "s1" :path "/s/a.ednl" :cwd "/p"}]
             (get-in response [:data :sessions]))
          "a listing over the record bound drops transcript text instead of failing"))))

(deftest test-list-sessions-includes-the-legacy-cwd-directory
  (let [calls (atom [])
        cwd "/p/foo-bar"
        registry (assoc (fake-registry)
                        :list (fn [dir]
                                (swap! calls conj dir)
                                [{:id "s" :path (str dir "/s.ednl")
                                  :cwd cwd :modified 1}]))
        c ((:connect! (client/service registry)))
        response ((:send! c) {:type :list-sessions :id "l3" :dir "/sessions"
                              :cwd cwd})]
    (is (= #{(session/session-dir-for-cwd "/sessions" cwd)
             (session/legacy-session-dir-for-cwd "/sessions" cwd)}
           (set @calls)))
    (is (= 2 (count (get-in response [:data :sessions])))
        "both the cwd-encoded and legacy directories are listed")))

(deftest test-list-sessions-bounds-first-message-and-name
  (with-redefs [protocol/max-record-bytes 300]
    (let [session {:id "s1" :path "/s/a.ednl" :cwd "/p"
                   :name "n"
                   :first-message (apply str (repeat 1000 "f"))
                   :all-messages-text "ok"}
          registry (assoc (fake-registry)
                          :list (fn [_] [session]))
          c ((:connect! (client/service registry)))
          response ((:send! c) {:type :list-sessions :id "l4"
                                :dir "/s"})]
      (is (true? (:success response)))
      (is (= [(dissoc session :first-message)]
             (get-in response [:data :sessions]))
          "an oversized first message is dropped before smaller fields")))
  (with-redefs [protocol/max-record-bytes 300]
    (let [session {:id "s1" :path "/s/a.ednl" :cwd "/p"
                   :name (apply str (repeat 1000 "n"))
                   :first-message "short"
                   :all-messages-text "ok"}
          registry (assoc (fake-registry)
                          :list (fn [_] [session]))
          c ((:connect! (client/service registry)))
          response ((:send! c) {:type :list-sessions :id "l5"
                                :dir "/s"})]
      (is (true? (:success response)))
      (is (= [(dissoc session :name)]
             (get-in response [:data :sessions]))
          "an oversized name is dropped without losing message text"))))

(deftest test-list-sessions-lists-a-shared-cwd-directory-once
  (let [calls (atom [])
        cwd "/p/plain"
        registry (assoc (fake-registry)
                        :list (fn [dir]
                                (swap! calls conj dir)
                                [{:id "s" :path (str dir "/s.ednl")
                                  :cwd cwd :modified 1}]))
        c ((:connect! (client/service registry)))
        response ((:send! c) {:type :list-sessions :id "l6"
                              :dir "/sessions" :cwd cwd})]
    (is (= (session/session-dir-for-cwd "/sessions" cwd)
           (session/legacy-session-dir-for-cwd "/sessions" cwd)))
    (is (= [(session/session-dir-for-cwd "/sessions" cwd)] @calls)
        "matching legacy and current dirs are listed once")
    (is (= 1 (count (get-in response [:data :sessions]))))))

(deftest test-the-client-carries-settings-resources-and-tree
  (let [registry (fake-registry)
        c ((:connect! (client/service registry)))]
    ((:send! c) {:type :create-session :id "c1" :dir "dir" :cwd "/tmp/project"})
    (is (= "m1" (get-in ((:send! c) {:type :get-state :id "s1"})
                        [:data :model])))
    (is (= "m2" (get-in ((:send! c) {:type :cycle-model :id "m1"})
                        [:data :value])))
    (is (= :low (get-in ((:send! c) {:type :cycle-thinking-level :id "m2"})
                        [:data :value])))
    (is (= {:auto-compact true}
           (get-in ((:send! c) {:type :set-run-options :id "o1"
                                :options {:auto-compact true}})
                   [:data :value])))
    (is (= "help" (get-in ((:send! c) {:type :get-commands :id "g1"
                                       :frontend :interactive})
                          [:data :commands 0 :name])))
    (is (= ["read"] (get-in ((:send! c) {:type :get-tools :id "t1"})
                            [:data :enabled])))
    (is (= "read" (get-in ((:send! c) {:type :get-resources :id "r1"})
                          [:data :available 0 :name])))
    (is (true? (get-in ((:send! c) {:type :respond :id "req-1"
                                    :decision :allow})
                       [:data :answered])))
    (is (= [{:id "root" :children []}]
           (get-in ((:send! c) {:type :get-tree :id "tr1"}) [:data :tree])))))

(deftest test-session-admin-and-export-commands
  (let [registry (fake-registry)
        c ((:connect! (client/service registry)))]
    ((:send! c) {:type :create-session :id "c1" :dir "dir" :cwd "/tmp/project"})
    (is (= "renamed"
           (get-in ((:send! c) {:type :rename-session :id "r1"
                                :path "/s/a.ednl" :name "renamed"})
                   [:data :value])))
    (is (= {:ok true}
           (get-in ((:send! c) {:type :delete-session :id "d1"
                                :path "/s/b.ednl"})
                   [:data])))
    (is (= "exported-html-/tmp/out.html"
           (get-in ((:send! c) {:type :export-session :id "e1"
                                :format :html :path "/tmp/out.html"})
                   [:data :path])))))

(deftest test-a-client-refuses-non-edn-commands
  (let [c ((:connect! (client/service (fake-registry))))
        bad-event ((:send! c) {:type :emit-event :id "bad-1" :session "s1"
                               :event {:type :session-before-tree
                                       :signal (atom false)}})
        bad-ui ((:send! c) {:type :ui :id "bad-2" :session "s1"
                            :record {:method :notify
                                     :message (fn [] "no")}})
        bad-meta ((:send! c) {:type :prompt :id (atom :id)
                              :session (atom :s1)
                              :message (atom :hi)})]
    (is (false? (:success bad-event)))
    (is (= "bad-1" (:id bad-event)))
    (is (re-find #"not EDN-safe" (:error bad-event))
        "an atom in a client-to-hub payload is refused before dispatch")
    (is (false? (:success bad-ui)))
    (is (= "bad-2" (:id bad-ui)))
    (is (re-find #"not EDN-safe" (:error bad-ui))
        "a function in a UI record is refused too")
    (is (false? (:success bad-meta)))
    (is (nil? (:id bad-meta)))
    (is (nil? (:session bad-meta)))
    (is (= bad-meta (edn/read-string (pr-str bad-meta)))
        "a refusal never echoes non-EDN command metadata")))

(deftest test-extension-ui-records-travel-the-client
  (let [registry (fake-registry)
        c ((:connect! (client/service registry)))]
    ((:send! c) {:type :create-session :id "c1" :dir "dir" :cwd "/tmp/project"})
    ((:ui! c) {:method :notify :message "hi"})
    (let [record (last ((:records c)))]
      (is (= :ui-request (:type record)))
      (is (= "hi" (:message record)))
      (is (= record (edn/read-string (pr-str record)))
          "an extension UI record round-trips as EDN"))))

(deftest test-a-session-move-rekeys-and-reattaches-the-client
  (let [registry (fake-registry)
        c ((:connect! (client/service registry)))]
    ((:send! c) {:type :create-session :id "c1" :dir "dir" :cwd "/tmp/project"})
    (let [old-id ((:session c))
          moved ((:send! c) {:type :new-session :id "n1"})
          new-id ((:session c))]
      (is (= :new-session (:command moved)))
      (is (= moved (edn/read-string (pr-str moved)))
          "a session-move response round-trips as EDN")
      (is (not= old-id new-id)
          "the client follows the runtime's new session")
      (is (= "s2" (get-in moved [:data :value :session :id]))
          "the answer carries the op's own result, not the client session")
      ((:ui! c) {:method :notify :message "after move"})
      (is (= :ui-request (:type (last ((:records c)))))
          "the client is subscribed to the moved session"))))

(deftest test-new-session-carries-cwd-and-defaults-to-client-folder
  (let [registry (fake-registry)
        cwd (test-tmp/temp-dir! "test-client-folder-")
        c ((:connect! (client/service registry)) {:cwd cwd})]
    ((:send! c) {:type :create-session :id "c1" :dir "dir"})
    ((:send! c) {:type :new-session :id "n1"})
    (is (= {:cwd cwd} @(:last-new-session registry))
        "new-session without :cwd defaults to the connection's client folder")
    ((:send! c) {:type :new-session :id "n2" :cwd cwd
                 :create-opts {:model "m"}})
    (is (= {:cwd cwd :create-opts {:model "m"}}
           @(:last-new-session registry))
        "explicit cwd and create-opts reach the session move")
    (is (= {:type :new-session :cwd "/client"}
           (world/apply-world {:cwd "/client"} {:type :new-session})))
    (is (= {:type :new-session :cwd "/explicit"}
           (world/apply-world {:cwd "/client"}
                              {:type :new-session :cwd "/explicit"})))))

(deftest test-switch-session-loads-the-path-and-follows-it
  (let [registry (fake-registry)
        c ((:connect! (client/service registry)))]
    ((:send! c) {:type :create-session :id "c1" :dir "dir" :cwd "/tmp/project"})
    (let [old-id ((:session c))
          switched ((:send! c) {:type :switch-session :id "w1" :path "/tmp/other.ednl"})]
      (is (= :switch-session (:command switched)))
      (is (= switched (edn/read-string (pr-str switched)))
          "a switch response round-trips as EDN")
      (is (not= old-id ((:session c))))
      (is (= "/tmp/other.ednl" (get-in switched [:data :value :session :file]))))))

(deftest test-clone-and-branch-are-session-commands
  (let [registry (fake-registry)
        c ((:connect! (client/service registry)))]
    ((:send! c) {:type :create-session :id "c1" :dir "dir" :cwd "/tmp/project"})
    (let [old-id ((:session c))
          cloned ((:send! c) {:type :clone :id "cl1"})]
      (is (= :clone (:command cloned)))
      (is (= cloned (edn/read-string (pr-str cloned)))
          "a clone response round-trips as EDN")
      (is (not= old-id ((:session c)))
          "the client follows the clone")
      (is (= "s2.ednl" (get-in cloned [:data :value :session :file]))))
    (let [branched ((:send! c) {:type :branch-session :id "b1"
                                :src-leaf "e2" :target-leaf "e1"})]
      (is (= :branch-session (:command branched)))
      (is (= {:role :branch_summary :summary "moved" :target-leaf "e1"}
             (get-in branched [:data :value]))
          "the branch entry is the EDN answer"))))

(deftest test-the-client-keeps-a-bounded-record-ring
  (let [registry (fake-registry)
        c ((:connect! (client/service registry)))]
    ((:send! c) {:type :create-session :id "c1" :dir "dir" :cwd "/tmp/project"})
    (dotimes [i 600]
      ((:send! c) {:type :prompt :id (str "p" i) :message "x"}))
    (is (= stream/max-records (count ((:records c))))
        "a long-lived client keeps a bounded receive ring")
    (is (not= "c1" (:id (first ((:records c)))))
        "and drops the oldest records first")))

(deftest test-the-client-serves-the-live-settings-and-reload-ops
  (let [registry (fake-registry)
        c ((:connect! (client/service registry)))]
    ((:send! c) {:type :create-session :id "c1" :dir "dir" :cwd "/tmp/project"})
    (is (= [:test "m1"]
           (get-in ((:send! c) {:type :set-model :id "s0"
                                :provider :test :model-id "m1"})
                   [:data :value])))
    (is (= [:test "m2" :low]
           (get-in ((:send! c) {:type :switch-model :id "s1"
                                :provider :test :model-id "m2"
                                :thinking-level :low})
                   [:data :value])))
    (is (true? (get-in ((:send! c) {:type :set-auto-compact :id "s2" :enabled true})
                       [:data :value])))
    (is (= :refreshed (get-in ((:send! c) {:type :refresh-loop-stages :id "s4"})
                              [:data :value])))
    (is (= [{:name "eval"}]
           (get-in ((:send! c) {:type :apply-run-tools :id "s5"
                                :entries [{:name "eval"}]})
                   [:data :value])))
    (is (false? (get-in ((:send! c) {:type :get-live-state :id "s6"})
                        [:data :turn-running?])))
    (is (= "note" (get-in ((:send! c) {:type :add-context-message :id "s7"
                                       :message "note"})
                          [:data :value])))
    (is (= ["ls" "out" true]
           (get-in ((:send! c) {:type :add-bash-result :id "s8"
                                :shell-command "ls" :result "out"
                                :exclude-from-context true})
                   [:data :value])))
    (is (= {:started true :bash-id "bash-echo hi"}
           (get-in ((:send! c) {:type :bash :id "s8b"
                                :command "echo hi"
                                :exclude-from-context? true})
                   [:data])))
    (is (false? (get-in ((:send! c) {:type :abort-bash :id "s8c"})
                        [:data :value])))
    (is (= [:tool] (get-in ((:send! c) {:type :refresh-resources :id "s9"
                                        :kinds [:tool]})
                           [:data :value])))
    (is (= "s1" (get-in ((:send! c) {:type :get-session :id "s10"})
                        [:data :session :id])))
    (is (= ["note" :follow-up]
           (get-in ((:send! c) {:type :queue-compaction-message :id "s11"
                                :message "note" :mode :follow-up})
                   [:data :value])))
    (is (= :aborted (get-in ((:send! c) {:type :abort-compaction :id "s12"})
                            [:data :value])))
    (is (= :cleared (get-in ((:send! c) {:type :clear-compaction-queue :id "s13"})
                            [:data :value])))
    (is (= :sent (get-in ((:send! c) {:type :send :id "s14"
                                      :message "hi" :target :next-turn})
                         [:data :disposition])))
    (is (= :continued (get-in ((:send! c) {:type :continue :id "s15"})
                              [:data :disposition])))
    (is (= {:idle true} (get-in ((:send! c) {:type :abort :id "s16"})
                                [:data])))
    (is (= {:summary "1"}
           (get-in ((:send! c) {:type :branch-summary :id "s17"
                                :entries [{:id "e1"}]
                                :custom-instructions nil
                                :replace-instructions? false})
                   [:data :value])))))

(deftest test-import-and-system-prompt-rebuild-are-commands
  (let [registry (fake-registry)
        c ((:connect! (client/service registry)))]
    ((:send! c) {:type :create-session :id "c1" :dir "dir" :cwd "/tmp/project"})
    (is (= "prompt:/tmp/project"
           (get-in ((:send! c) {:type :rebuild-system-prompt :id "r1"
                                :cwd "/tmp/project"
                                :context-files [{:path "AGENTS.md" :content "x"}]})
                   [:data :value]))
        "the engine rebuilds the prompt from EDN options")
    (let [old-id ((:session c))
          imported ((:send! c) {:type :import-session :id "i1"
                                :path "/tmp/foreign.ednl"})]
      (is (= :import-session (:command imported)))
      (is (= imported (edn/read-string (pr-str imported)))
          "an import response round-trips as EDN")
      (is (= "/tmp/foreign.ednl" (get-in imported [:data :value :source]))
          "the answer names the source")
      (is (string? (get-in imported [:data :value :path])))
      (is (not= old-id ((:session c))) "the client follows the imported session"))))

(deftest test-ui-requests-travel-the-client
  (let [registry (fake-registry)
        c ((:connect! (client/service registry)))]
    ((:send! c) {:type :create-session :id "c1" :dir "dir" :cwd "/tmp/project"})
    ((:subscribe! c) "bench-ui" (fn [_] nil))
    (is (= "picked" ((:request! c) {:kind :select :title "Pick"
                                    :options ["a" "b"]})))
    (is (= {:kind :select :title "Pick" :options ["a" "b"]}
           (dissoc @(:last-request registry) :id))
        "the request reaches the session registry as EDN")
    (is (string? (:id @(:last-request registry)))
        "the request carries the id the timeout can cancel")
    (is (false? ((:request! c) {:kind :confirm :title "Sure?"}))
        "a confirm answer is a boolean")
    (is (nil? ((:request! c) {:kind :input :title "Name?"}))
        "a cancelled request answers nil")))

(deftest test-a-ui-request-mints-a-fresh-id
  (let [registry (fake-registry)
        c ((:connect! (client/service registry)))]
    ((:send! c) {:type :create-session :id "c1" :dir "dir" :cwd "/tmp/project"})
    ((:subscribe! c) "ui" (fn [_] nil))
    (is (= "picked" ((:request! c) {:kind :select :title "Pick"
                                    :id "req-forged"})))
    (is (not= "req-forged" (:id @(:last-request registry)))
        "a caller-supplied id cannot address another pending request")
    (is (string? (:id @(:last-request registry)))
        "the client mints the pending request id")))

(deftest test-a-dialog-request-times-out
  (let [answered (atom nil)
        registry (assoc (fake-registry)
                        :request! (fn [_ _ _opts] (promise))
                        :respond! (fn [session record _origin]
                                    (is (= "s1" session))
                                    (reset! answered record)
                                    true))
        c ((:connect! (client/service registry)))]
    ((:send! c) {:type :create-session :id "c1" :dir "dir" :cwd "/tmp/project"})
    ((:subscribe! c) "bench-ui" (fn [_] nil))
    (with-redefs [client/ui-request-timeout-ms 20]
      (is (nil? ((:request! c) {:kind :input :title "Name?"}))
          "a listener that never answers releases the caller")
      (is (true? (get-in @answered [:answer :cancelled]))
          "the pending request is answered with the cancel default")
      (is (string? (:id @answered))
          "by the id the client minted"))))

(deftest test-a-slow-listener-does-not-block-the-publisher
  (let [entered (promise)
        release (promise)
        c ((:connect! (client/service (fake-registry))))]
    ((:send! c) {:type :create-session :id "c1" :dir "dir" :cwd "/tmp/project"})
    ((:subscribe! c) "slow"
                     (fn [_] (deliver entered true) (deref release 1000 nil)))
    (let [result (future ((:send! c) {:type :get-state :id "g"}))]
      (is (deref entered 1000 ::timeout)
          "the listener runs on its own lane")
      (is (not= ::timeout (deref result 200 ::timeout))
          "the response is not parked behind the listener")
      (deliver release true)
      ((:close! c)))))

(deftest test-every-protocol-command-has-a-handler
  (is (= protocol/client-commands
         (set (keys (#'client/command-handlers (atom {}) {}))))
      "the client dispatch table covers the documented vocabulary"))

(deftest test-html-render-and-resume-helpers
  (let [c ((:connect! (client/service (fake-registry))))]
    ((:send! c) {:type :create-session :id "c1" :dir "dir" :cwd "/tmp/project"})
    (is (= "<!DOCTYPE html>"
           (get-in ((:send! c) {:type :render-session-html :id "h1"})
                   [:data :html]))
        "the hub renders HTML as EDN string data")
    (is (= "kmet --session s1"
           (get-in ((:send! c) {:type :resume-command :id "r1" :tty? true})
                   [:data :value]))
        "a TTY client gets the formatted shell command")
    (is (= {:session-id "s1" :session-file "s1.ednl"
            :session-dir "/tmp/sessions"
            :argv ["kmet" "--session" "s1"] :cwd "/tmp/project"}
           (get-in ((:send! c) {:type :resume-command :id "r2" :tty? false})
                   [:data :resume]))
        "the hub also supplies the complete resume identity/argv/cwd/session-dir")
    (is (nil? (get-in ((:send! c) {:type :resume-command :id "r3" :tty? false})
                      [:data :value]))
        "a non-TTY client gets no shell hint")
    (is (nil? (get-in ((:send! c) {:type :read-session-header :id "s1"
                                   :path "one.ednl" :base-dir "/tmp"})
                      [:data :header]))
        "the header lookup is scoped and nil when absent")
    ((:close! c))))

(deftest test-a-non-edn-response-becomes-a-failure-and-keeps-the-client-alive
  (let [registry (assoc (fake-registry)
                        :tree (fn [_id] (atom 1)))
        c ((:connect! (client/service registry)))]
    ((:send! c) {:type :create-session :id "c1" :dir "dir" :cwd "/tmp/project"})
    (let [response ((:send! c) {:type :get-tree :id "t1"})
          projected (edn/read-string (pr-str response))]
      (is (false? (:success response)))
      (is (= :get-tree (:command response)))
      (is (= "t1" (:id response)))
      (is (string? (:error response)))
      (is (= response projected)
          "an outbound non-EDN response becomes a round-tripping EDN failure"))
    (let [next-response ((:send! c) {:type :get-state :id "g1"})]
      (is (true? (:success next-response))
          "the client stays usable after sanitizing a bad response"))))

(deftest test-respond-requires-an-attached-session-and-its-own-session
  (let [seen (atom nil)
        registry (assoc (fake-registry)
                        :respond! (fn [id record origin]
                                    (reset! seen [id record origin])
                                    true))
        c ((:connect! (client/service registry)))]
    (let [unattached ((:send! c) {:type :respond :id "r0"
                                  :data {:decision :allow}})]
      (is (false? (:success unattached)))
      (is (re-find #"requires an attached session" (:error unattached)))
      (is (nil? @seen) "nothing is answered without an attachment"))
    ((:send! c) {:type :create-session :id "c1" :dir "dir" :cwd "/tmp/project"})
    (let [cross ((:send! c) {:type :respond :id "r1" :session "other"
                             :data {:decision :allow}})]
      (is (false? (:success cross)))
      (is (re-find #"not attached" (:error cross)))
      (is (nil? @seen) "a command naming another session is refused"))
    (let [response ((:send! c) {:type :respond :id "r2"
                                :data {:decision :allow}})]
      (is (true? (get-in response [:data :answered])))
      (is (= "s1" (first @seen)) "the registry is scoped to the attached session")
      (is (= "r2" (:id (second @seen)))))))

(deftest test-attach-and-move-reset-the-replay-ring
  (let [registry (fake-registry)
        c ((:connect! (client/service registry)))
        message-start? (fn [records]
                         (some #(= :message-start (:type %)) records))
        replay (fn [id]
                 (let [seen (atom [])]
                   ((:subscribe! c) id #(swap! seen conj %) {:replay? true})
                   @seen))]
    ((:send! c) {:type :create-session :id "c1" :dir "dir" :cwd "/tmp/project"})
    ((:send! c) {:type :prompt :id "p1" :message "first"})
    (is (message-start? ((:records c))))
    ((:send! c) {:type :create-session :id "c2" :dir "dir" :cwd "/tmp/project"})
    (is (not (message-start? ((:records c))))
        "an attachment change clears the receive ring")
    (is (not (message-start? (replay "after-attach")))
        "replay-on-subscribe does not show the previous session")
    ((:send! c) {:type :prompt :id "p2" :message "second"})
    ((:send! c) {:type :new-session :id "n1"})
    (is (not (message-start? ((:records c))))
        "a session move clears the receive ring")
    (is (not (message-start? (replay "after-move")))
        "a later replay listener sees no old-session records")))

(deftest ^:slow test-close-cancels-a-running-branch-summary
  (let [started (promise)
        registry (assoc (fake-registry)
                        :branch-summary! (fn [_id _entries _custom signal _replace]
                                           (deliver started true)
                                           (while (not @signal)
                                             (Thread/sleep 5))
                                           {:aborted true}))
        c ((:connect! (client/service registry)))]
    ((:send! c) {:type :create-session :id "c1" :dir "dir" :cwd "/tmp/project"})
    (let [result (future ((:send! c) {:type :branch-summary :id "bs1"
                                      :entries [{:id "e1"}]}))]
      (is (true? (deref started 2000 false)))
      ((:close! c))
      (let [response (deref result 2000 ::timeout)]
        (is (map? response) "a disconnected client cancels its blocking work")
        (is (= :branch-summary (:command response)))
        (is (= {:aborted true} (get-in response [:data :value])))))))

(deftest test-hub-owned-session-events-are-typed-commands
  (let [calls (atom [])
        base (fake-registry)
        registry (assoc base
                        :session-start! (fn [id event]
                                          (swap! calls conj [:start id event])
                                          :started)
                        :session-shutdown! (fn [id event]
                                             (swap! calls conj [:shutdown id event])
                                             :stopped)
                        :session-before-tree! (fn [id event]
                                                (swap! calls conj [:tree id event])
                                                {:label "L"})
                        :user-bash! (fn [id event]
                                      (swap! calls conj [:bash id event])
                                      nil))
        c ((:connect! (client/service registry)))]
    ((:send! c) {:type :create-session :id "c" :cwd "/tmp"})
    (let [sid ((:session c))
          start ((:send! c) {:type :session-start :id "s1" :reason :startup})
          stop ((:send! c) {:type :session-shutdown :id "s2" :reason :reload})
          tree ((:send! c) {:type :session-before-tree :id "s3"
                            :preparation {:target-id "e1"}})
          bash ((:send! c) {:type :user-bash :id "s4"
                            :command "ls" :cwd "/tmp" :exclude-from-context? true})
          old ((:send! c) {:type :emit-event :id "s5"
                           :event {:type :session-start}})]
      (is (= {:reason :startup} (nth (nth @calls 0) 2)))
      (is (= :started (get-in start [:data :value])))
      (is (= :stopped (get-in stop [:data :value])))
      (is (= "/tmp" (:cwd (nth (nth @calls 3) 2))))
      (is (= {:label "L"} (get-in tree [:data :value])))
      (is (= {:command "ls" :cwd "/tmp" :exclude-from-context? true}
             (nth (nth @calls 3) 2)))
      (is (true? (:success bash)) "user-bash is a hub operation")
      (is (every? #(= sid (nth % 1)) @calls)
          "each operation targets the attached session")
      (is (false? (:success old)) "the raw emit-event command is retired"))))

(deftest test-dialog-accepts-interaction-descriptors-and-answer-maps
  (let [pending (atom nil)
        registry (assoc (fake-registry)
                        :request! (fn [_request-id request _opts]
                                    (reset! pending request)
                                    (doto (promise)
                                      (deliver {:values {:name "Ada"}
                                                :action :submit})))
                        :respond! (fn [_session _record _origin] true))
        c ((:connect! (client/service registry)))]
    ((:send! c) {:type :create-session :id "c1" :dir "dir"
                 :cwd "/tmp/project"})
    ((:subscribe! c) "ui" (fn [_] nil))
    (let [response ((:send! c)
                    {:type :dialog :id "d1"
                     :request {:kind :form :title "Fill"
                               :fields [{:id :name :kind :input}]
                               :actions [:submit]
                               :default {:cancelled true}
                               :timeout-ms 5000}})]
      (is (true? (:success response)))
      (is (= {:values {:name "Ada"} :action :submit}
             (get-in response [:data :answer])))
      (is (= {:name "Ada"} (get-in response [:data :value]))))
    (is (= :form (:kind @pending)))
    (is (= 5000 (:timeout-ms @pending)))
    (is (false? (:success ((:send! c)
                           {:type :dialog :id "d2"
                            :request {:kind :bogus :title "No"}}))))
    (is (false? (:success ((:send! c)
                           {:type :respond :id "missing"
                            :answer "not-a-map"}))))))
