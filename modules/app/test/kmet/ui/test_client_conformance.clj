(ns kmet.ui.test-client-conformance
  "The TUI client seam's protocol conformance across transports: the same
   flows run against a fake connection, the in-process client and the socket
   client. The two production transports are interchangeable behind `:client`;
   every read, mutation, stream record and session-admin operation answers the
   same way."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [kmet.app.client :as client]
            [kmet.app.client.socket :as socket-client]
            [kmet.app.client.stream :as stream]
            [kmet.app.protocol :as protocol]
            [kmet.app.version :as version]
            [kmet.app.test-support :as support]
            [kmet.host.concurrent :as concurrent]
            [kmet.ui.client :as ui-client])
  (:import [java.net ServerSocket]))

(def ^:private cwd
  (str (fs/absolutize ".")))

(def ^:private auth
  {:cwd cwd})

(def ^:private fake-tools
  {:tools [{:name "read" :description "Read a file"
            :active? true :enabled? true}]
   :enabled ["read"]})

(def ^:private live-view
  {:turn-running? false
   :queues {:steering [] :follow-up []}})

(def ^:private idle-live-state
  (merge live-view
         {:compacting? false
          :compaction-queued []
          :has-queued-messages? false
          :cancel-signal false}))

(def ^:private connection-methods
  [:send! :records :session :subscribe! :unsubscribe! :ui! :request! :close!])

(def ^:private connection-contract
  (zipmap connection-methods (repeat true)))

;; ─── a registry-shaped backend for the production transports ─────────────

(defn- session-summary
  [id file cwd]
  {:id id :path file :file file :cwd cwd :name nil})

(defn- session-state
  [config cwd thinking-level]
  {:config config
   :cwd cwd
   :model "fake-model"
   :thinking-level thinking-level
   :run-options {}
   :scoped-models []
   :shell "bash"})

(defn- fake-session
  [id cwd create-opts]
  {:id id
   :file (str id ".ednl")
   :cwd cwd
   :header {:cwd cwd}
   :create-opts create-opts
   :leaf-id (atom nil)
   :entries (atom [])})

(defn- fake-bash-records
  "The stream records a fake interactive bash command emits."
  [command exclude? cwd]
  [{:type :bash-start :bash-id "bash-1" :command command
    :exclude-from-context? exclude? :pending? false :cwd cwd}
   {:type :bash-output :bash-id "bash-1" :chunk "hi"}
   {:type :bash-end :bash-id "bash-1" :command command
    :exclude-from-context? exclude?
    :result {:output "hi" :exit-code 0 :cancelled false :truncated false
             :truncation nil :full-output-path nil}}])

(defn- fake-registry
  "The session-registry surface the TUI flows touch. Both production clients
   run against it: the in-process client directly and the socket client through
   a loopback server."
  []
  (let [sessions (atom {})
        subscribers (atom {})
        seqs (atom {})
        thinking-level (atom :off)
        emit! (fn [id record]
                (let [record (protocol/stamp record seqs id)]
                  (doseq [[_ subscriber] (get @subscribers id)]
                    ((:send! subscriber) record))
                  record))]
    {:create! (fn [{:keys [cwd create-opts]}]
                (let [sess (fake-session "s1" cwd create-opts)]
                  (swap! sessions assoc "s1" sess)
                  sess))
     :attach! (fn [id subscriber {:keys [since]}]
                (let [sess (get @sessions id)]
                  (when-not sess
                    (throw (ex-info "unknown session" {:session id})))
                  (swap! subscribers assoc-in [id (:id subscriber)] subscriber)
                  {:session {:id (:id sess) :file (:file sess) :cwd (:cwd sess)
                             :leaf-id (some-> (:leaf-id sess) deref)}
                   :seq (or since 0)
                   :replayed 0
                   :truncated? false}))
     :detach! (fn [id subscriber-id]
                (swap! subscribers update id dissoc subscriber-id))
     :submit! (fn [id _message _opts]
                (emit! id {:type :message-start})
                :started)
     :state (fn [id]
              (let [sess (get @sessions id)]
                (merge {:session (select-keys sess [:id :file :cwd])
                        :live? false
                        :status :idle
                        :attached (count (get @subscribers id))}
                       (session-state (get-in sess [:create-opts :config])
                                      (:cwd sess)
                                      @thinking-level))))
     :tools (fn [_id] fake-tools)
     :list (fn [_dir]
             (mapv #(session-summary (:id %) (:file %) (:cwd %))
                   (vals @sessions)))
     :rename-session! (fn [_path name _base-dir] name)
     :delete-session! (fn [_path _base-dir] {:ok true :method :unlink})
     :session (fn [id] (get @sessions id))
     :read-session-header (fn [_path _base-dir] nil)
     :render-html! (fn [_id] "<!DOCTYPE html>")
     :resume-args (fn [_id] nil)
     :handle (fn [_id] nil)
     :set-thinking-level! (fn [_id level]
                            (reset! thinking-level level)
                            level)
     :respond! (fn [_id _record _origin] false)
     :ui! (fn [id record]
            (emit! id (protocol/ui-request record))
            nil)
     :start-bash! (fn [id command exclude?]
                    (doseq [record (fake-bash-records command exclude? cwd)]
                      (emit! id record))
                    {:started true :bash-id "bash-1"})
     :abort-bash! (fn [_id] false)}))

;; ─── a fake protocol connection ──────────────────────────────────────────

(defn- fake-connection
  [auth]
  (let [cwd (:cwd auth)
        config (get-in auth [:create-opts :config])
        seqs (atom {})
        state (stream/state {:id "fake-client"
                             :thinking-level :off})
        deliver! (fn [record]
                   (let [record (protocol/with-session record (:session @state))]
                     (stream/adopt-gap! state record)
                     (stream/deliver! state record)
                     record))
        emit! (fn [record]
                (deliver! (protocol/stamp record seqs (:session @state))))]
    (concurrent/spawn (fn [] (stream/listen! state)))
    {:id (:id @state)
     :replay-on-subscribe? true
     :send! (fn [command]
              (let [type (:type command)
                    ok (fn [data] (protocol/success type data))
                    session {:id "s1" :file "s1.ednl" :cwd cwd}
                    response (case type
                               :create-session
                               (do
                                 (swap! state assoc :session "s1")
                                 (ok {:session-id "s1"
                                      :session-file "s1.ednl"
                                      :leaf-id nil}))
                               :get-session
                               (ok {:session session
                                    :header {:cwd cwd}
                                    :entries []
                                    :leaf-id nil
                                    :count 0})
                               :get-state
                               (ok (session-state config cwd (:thinking-level @state)))
                               :get-live-state (ok idle-live-state)
                               :get-tools (ok fake-tools)
                               :set-thinking-level
                               (do
                                 (swap! state assoc :thinking-level (:level command))
                                 (ok {:value (:level command)}))
                               :list-sessions
                               (ok {:sessions [(session-summary "s1" "s1.ednl" cwd)]})
                               :read-session-header (ok {:header nil})
                               :render-session-html (ok {:html "<!DOCTYPE html>"})
                               :resume-command (ok {:value nil})
                               :rename-session
                               (ok {:value (:name command)})
                               :delete-session
                               (ok {:ok true :method :unlink})
                               :prompt (ok {:disposition :started})
                               :bash (do
                                       (doseq [record (fake-bash-records
                                                       (:command command)
                                                       (:exclude-from-context? command)
                                                       cwd)]
                                         (emit! record))
                                       (ok {:started true :bash-id "bash-1"}))
                               :abort-bash (ok {:value false})
                               :ui (ok {:value nil})
                               :respond (ok {:answered false})
                               (protocol/failure type (str "fake has no " type)))]
                (when (= :prompt type)
                  (emit! {:type :message-start}))
                (when (= :ui type)
                  (emit! (protocol/ui-request (:record command))))
                (deliver! (protocol/correlated response (:id command)))))
     :request! (fn [_request] protocol/no-listener)
     :records (fn [] (:records @state))
     :session (fn [] (:session @state))
     :subscribe! (fn
                   ([id listener] (stream/subscribe! state id listener false))
                   ([id listener {:keys [replay?]}]
                    (stream/subscribe! state id listener replay?)))
     :unsubscribe! (fn [id] (stream/unsubscribe! state id))
     :ui! (fn [record]
            (emit! (protocol/ui-request record))
            nil)
     :close! (fn []
               (stream/close! state)
               (swap! state assoc :session nil)
               nil)}))

;; ─── a loopback server bridging the socket client to the fake registry ───

(defn- serve-connection!
  [socket registry & [opts]]
  (let [protocol-version (get opts :protocol-version protocol/protocol-version)
        kmet-version (if (contains? opts :kmet-version)
                       (:kmet-version opts)
                       (version/kmet-version))
        reader (io/reader (.getInputStream socket))
        writer (io/writer (.getOutputStream socket))
        write-lock (Object.)
        write! (fn [record]
                 (locking write-lock
                   (.write writer (str (pr-str record) "\n"))
                   (.flush writer)))]
    (try
      (with-open [reader reader]
        (when-let [line (.readLine reader)]
          (let [auth-record (edn/read-string line)]
            (if (= :auth (:type auth-record))
              (let [conn ((:connect! (client/service registry))
                          (dissoc auth-record :type :token))]
                (try
                  ((:subscribe! conn) "wire" write!)
                  (write! {:type :ready
                           :client-id (:id conn)
                           :protocol-version protocol-version
                           :kmet-version kmet-version
                           :capabilities protocol/protocol-capabilities
                           :client-capabilities protocol/protocol-capabilities
                           :limits (protocol/limits {})})
                  (loop []
                    (when-let [line (.readLine reader)]
                      ((:send! conn) (edn/read-string line))
                      (recur)))
                  (finally
                    (try ((:close! conn)) (catch Throwable _ nil)))))
              (write! {:type :error :error "authenticate first"})))))
      (catch Throwable _ nil)
      (finally
        (try (.close socket) (catch Throwable _ nil))))
    nil))

(defn- start-server!
  [registry & [opts]]
  (let [listener (ServerSocket. 0)]
    (concurrent/spawn
     (fn []
       (loop []
         (when-let [socket (try (.accept listener)
                                (catch Throwable _ nil))]
           (concurrent/spawn
            (fn [] (serve-connection! socket registry opts)))
           (recur)))))
    {:port (.getLocalPort listener)
     :stop! (fn []
              (try (.close listener) (catch Throwable _ nil))
              nil)}))

(defn- transport
  [kind]
  (case kind
    :fake
    {:service {:connect! (fn
                           ([] (fake-connection auth))
                           ([a] (fake-connection (merge auth a))))}
     :cleanup (fn [] nil)}

    :in-process
    {:service (client/service (fake-registry))
     :cleanup (fn [] nil)}

    :socket
    (let [registry (fake-registry)
          server (start-server! registry)]
      {:service (socket-client/service {:port (:port server)
                                        :token "test-token"
                                        :connect-timeout-ms 5000
                                        :command-timeout-ms 5000})
       :cleanup (:stop! server)})))

;; ─── the one TUI flow every transport runs ───────────────────────────────

(defn- run-flow
  [kind]
  (let [{:keys [service cleanup]} (transport kind)]
    (try
      (let [conn (ui-client/connect! service auth)]
        (try
          (let [session (ui-client/session-for-command! conn {:type :create-session})
                engine {:tui-client conn
                        :tui-state (atom nil)
                        :tui-session (atom nil)
                        :tui-resources (atom nil)
                        :session-move (atom nil)
                        :ctx nil}
                config (ui-client/config engine)
                cwd-read (ui-client/cwd engine)
                model (ui-client/model engine)
                level-before (ui-client/thinking-level engine)
                tools (ui-client/tools-view engine)
                live {:turn-running? (ui-client/turn-running? engine)
                      :queues (ui-client/queues engine)}
                set-level (ui-client/set-thinking-level! engine :high)
                level-after (ui-client/thinking-level engine)
                loaders (ui-client/session-loaders engine cwd)
                current-paths (mapv :path ((:current loaders) nil nil))
                all-paths (mapv :path ((:all loaders) nil nil))
                renamed ((:rename loaders) "s1.ednl" "renamed")
                deleted ((:delete loaders) "s1.ednl")
                seen (atom [])
                _ (ui-client/subscribe! conn "conformance" #(swap! seen conj %))
                replayed? (boolean (seq @seen))
                bash-started (ui-client/run-bash! engine "echo hi" true)
                _ (support/wait-until
                   #(some (fn [record]
                            (and (= :bash-end (:type record))
                                 (= (:bash-id bash-started) (:bash-id record))))
                          @seen)
                   5000)
                bash-end (first (filter
                                 #(and (= :bash-end (:type %))
                                       (= (:bash-id bash-started) (:bash-id %)))
                                 @seen))
                bash-aborted (ui-client/abort-bash! engine)
                submit-result (ui-client/submit! engine "hello" {})
                _ (support/wait-until
                   #(some (fn [record] (= :message-start (:type record)))
                          @seen)
                   5000)
                _ (ui-client/ui! conn {:method :notify :message "hi"})
                _ (support/wait-until
                   #(some (fn [record]
                            (and (= :ui-request (:type record))
                                 (= "hi" (:message record))))
                          @seen)
                   5000)
                ui-request (first (filter #(and (= :ui-request (:type %))
                                                (= "hi" (:message %)))
                                          @seen))
                respond-unknown (get-in (ui-client/send! conn
                                                         {:type :respond
                                                          :id "missing"
                                                          :data {}})
                                        [:data :answered])
                session-header (ui-client/read-session-header engine "s1.ednl")
                rendered-html (ui-client/render-session-html engine)
                resume-command (ui-client/resume-command engine false)
                event-types (->> @seen
                                 (map :type)
                                 (filter #{:message-start :ui-request})
                                 vec)
                snapshot {:session-id (:id session)
                          :session-file (:file session)
                          :header-cwd (get-in session [:header :cwd])
                          :config config
                          :cwd cwd-read
                          :model model
                          :level-before level-before
                          :level-after level-after
                          :set-level set-level
                          :tools tools
                          :live live
                          :current-paths current-paths
                          :all-paths all-paths
                          :renamed renamed
                          :deleted deleted
                          :replayed? replayed?
                          :submit-result submit-result
                          :bash-started (boolean (:started bash-started))
                          :bash-end-output (get-in bash-end [:result :output])
                          :bash-end-exit (get-in bash-end [:result :exit-code])
                          :bash-record-types (->> @seen
                                                  (keep :type)
                                                  (filter #(re-find #"^bash-" (name %)))
                                                  vec)
                          :bash-aborted bash-aborted
                          :event-types event-types
                          :ui-request-session (:session ui-request)
                          :ui-request-sequenced? (pos? (or (:seq ui-request) 0))
                          :respond-unknown respond-unknown
                          :session-header session-header
                          :rendered-html rendered-html
                          :resume-command resume-command
                          :contract (zipmap connection-methods
                                            (map #(some? (get conn %))
                                                 connection-methods))
                          :replay-on-subscribe? (:replay-on-subscribe? conn)}]
            (ui-client/close! conn)
            (assoc snapshot :detached? (nil? ((:session conn)))))
          (catch Throwable t
            (try (ui-client/close! conn) (catch Throwable _ nil))
            (throw t))))
      (finally
        (cleanup)))))

(deftest ^:slow test-the-same-tui-flow-conforms-across-transports
  (let [snapshots (into {}
                        (map (fn [kind] [kind (run-flow kind)]))
                        [:fake :in-process :socket])
        expected {:session-id "s1"
                  :session-file "s1.ednl"
                  :header-cwd cwd
                  :config nil
                  :cwd cwd
                  :model "fake-model"
                  :level-before :off
                  :level-after :high
                  :set-level :high
                  :tools {:table {"read" {:name "read"
                                          :description "Read a file"
                                          :active? true
                                          :enabled? true}}
                          :enabled #{"read"}}
                  :live live-view
                  :current-paths ["s1.ednl"]
                  :all-paths ["s1.ednl"]
                  :renamed "renamed"
                  :deleted {:ok true :method :unlink}
                  :replayed? true
                  :submit-result :started
                  :bash-started true
                  :bash-end-output "hi"
                  :bash-end-exit 0
                  :bash-record-types [:bash-start :bash-output :bash-end]
                  :bash-aborted false
                  :event-types [:message-start :ui-request]
                  :ui-request-session "s1"
                  :ui-request-sequenced? true
                  :respond-unknown false
                  :session-header nil
                  :rendered-html "<!DOCTYPE html>"
                  :resume-command nil
                  :contract connection-contract
                  :replay-on-subscribe? true
                  :detached? true}]
    (doseq [[kind snapshot] snapshots]
      (testing (name kind)
        (is (= expected snapshot)
            (str "the TUI flow sees the same protocol on " (name kind)))))
    (is (apply = (vals snapshots))
        "fake, in-process and socket connections behave interchangeably")))

(deftest ^:slow socket-client-rejects-an-incompatible-server-version
  (let [bad-version (inc protocol/protocol-version)
        server (start-server! (fake-registry)
                              {:protocol-version bad-version})]
    (try
      (let [err (try
                  (socket-client/connect!
                   {:port (:port server)
                    :token "test-token"
                    :connect-timeout-ms 2000})
                  nil
                  (catch Throwable t t))]
        (is (= :kmet.app/socket-incompatible-version
               (:type (ex-data err)))
            (str "an incompatible server version is refused: "
                 (ex-message err)))
        (is (= bad-version (:server-version (ex-data err)))))
      (finally ((:stop! server))))))

(deftest ^:slow socket-client-rejects-a-missing-or-mismatched-kmet-version
  (doseq [override [:missing "not-this-build"]]
    (let [opts (if (= :missing override)
                 {:kmet-version nil}
                 {:kmet-version override})
          server (start-server! (fake-registry) opts)]
      (try
        (let [err (try
                    (socket-client/connect!
                     {:port (:port server)
                      :token "test-token"
                      :connect-timeout-ms 2000})
                    nil
                    (catch Throwable t t))]
          (is (= :kmet.app/socket-incompatible-version
                 (:type (ex-data err)))
              (str "a missing/mismatched kmet version is refused: "
                   (ex-message err)))
          (is (= (get opts :kmet-version) (:server-version (ex-data err)))))
        (finally ((:stop! server)))))))
