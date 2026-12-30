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
        records (atom {})
        thinking-level (atom :off)
        pending (atom {})
        emit! (fn [id record & [origin]]
                (let [record (protocol/stamp record seqs id)]
                  (swap! records update id (fnil conj []) record)
                  (doseq [[sid subscriber] (get @subscribers id)
                          :when (or (nil? origin) (= sid origin))]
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
                  (let [replay (filterv #(> (or (:seq %) 0) (or since 0))
                                        (get @records id))]
                    (doseq [record replay]
                      ((:send! subscriber) record))
                    {:session {:id (:id sess) :file (:file sess) :cwd (:cwd sess)
                               :leaf-id (some-> (:leaf-id sess) deref)}
                     :seq (or (some-> replay last :seq) since 0)
                     :replayed (count replay)
                     :truncated? false})))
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
     :resume-info (fn [_id]
                    {:session-id "s1" :session-file "s1.ednl"
                     :session-dir "/tmp/sessions"
                     :argv ["kmet" "--session" "s1"] :cwd cwd})
     :system-prompt-options (fn [_id]
                              {:custom-prompt "custom"
                               :append-prompt "append"
                               :cwd cwd
                               :context-files ["/p/AGENTS.md"]})
     :handle (fn [_id] nil)
     :set-thinking-level! (fn [_id level]
                            (reset! thinking-level level)
                            level)
     :request! (fn [session request opts]
                 (let [request (assoc request :id (or (:id request)
                                                      (str "ui-" (random-uuid))))
                       origin (:origin opts)
                       scope (cond
                               (protocol/interaction-secret? request) :initiator
                               (:scope request) (:scope request)
                               origin :initiator
                               :else :session)
                       origin (when (= :initiator scope) origin)
                       record (protocol/ui-request request (:id request))]
                   (when-let [error (protocol/shape-error record)]
                     (throw (ex-info error
                                     {:type :kmet.app/invalid-interaction
                                      :request request})))
                   (let [answer (promise)]
                     (swap! pending assoc (:id request)
                            {:promise answer :session session :origin origin})
                     (emit! session
                            (cond-> record
                              (contains? request :scope) (assoc :scope scope))
                            origin)
                     answer)))
     :respond! (fn [session record origin]
                 (let [id (:id record)
                       answer (protocol/respond-answer record)
                       cause (:cause record)
                       entry (get @pending id)]
                   (if-not (and entry
                                (= session (:session entry))
                                (or (nil? (:origin entry))
                                    (= origin (:origin entry)))
                                (or (nil? answer) (map? answer)))
                     false
                     (let [[old _] (swap-vals! pending dissoc id)
                           entry (get old id)]
                       (boolean
                        (when entry
                          (deliver (:promise entry)
                                   (if cause
                                     {:cancelled true :value nil}
                                     (or answer {})))
                          (emit! session
                                 {:type :request-resolved
                                  :id id
                                  :reason (or cause
                                              (if (and (map? answer)
                                                       (true? (:cancelled answer)))
                                                :cancelled
                                                :answered))}
                                 (:origin entry))
                          true))))))
     :ui! (fn [id record]
            (emit! id (protocol/ui-request record))
            nil)
     :start-bash! (fn [id command exclude?]
                    (doseq [record (fake-bash-records command exclude? cwd)]
                      (emit! id record))
                    {:started true :bash-id "bash-1"})
     :abort-bash! (fn [_id] false)}))

;; ─── a fake protocol connection ──────────────────────────────────────────

(defn- fake-hub
  "Shared state for fake protocol connections: stamped records, subscribers,
   sessions and pending interactions."
  []
  {:seqs (atom {})
   :state (atom {:records {} :subscribers {} :sessions {}})
   :pending (atom {})})

(defn- fake-connection
  ([auth] (fake-connection auth (fake-hub)))
  ([auth hub]
   (let [cwd (:cwd auth)
         config (get-in auth [:create-opts :config])
         hub-seqs (:seqs hub)
         hub-state (:state hub)
         pending (:pending hub)
         conn-id (str "fake-" (random-uuid))
         stream-state (stream/state {:id conn-id
                                     :thinking-level :off})
         deliver! (fn [record]
                    (let [record (protocol/with-session record (:session @stream-state))]
                      (stream/adopt-gap! stream-state record)
                      (stream/deliver! stream-state record)
                      record))
         emit! (fn [record & [origin]]
                 (let [session (:session @stream-state)
                       record (protocol/stamp record hub-seqs session)]
                   (when session
                     (swap! hub-state update-in [:records session] (fnil conj []) record))
                   (doseq [[id notify!] (get-in @hub-state [:subscribers session])
                           :when (or (nil? origin) (= id origin))]
                     (notify! record))
                   record))
         attach! (fn [session since]
                   (swap! stream-state assoc :session session)
                   (swap! hub-state assoc-in [:subscribers session conn-id]
                          (fn [record] (deliver! record)))
                   (let [replay (filterv #(> (or (:seq %) 0) (or since 0))
                                         (get-in @hub-state [:records session]))]
                     (doseq [record replay] (deliver! record))
                     replay))]
     (concurrent/spawn (fn [] (stream/listen! stream-state)))
     {:id (:id @stream-state)
      :replay-on-subscribe? true
      :send! (fn [command]
               (let [type (:type command)
                     ok (fn [data] (protocol/success type data))
                     session-id (:session @stream-state)
                     session {:id (or session-id "s1")
                              :file "s1.ednl" :cwd cwd}
                     response
                     (case type
                       :create-session
                       (do
                         (swap! hub-state assoc-in [:sessions "s1"]
                                (select-keys session [:id :file :cwd]))
                         (attach! "s1" 0)
                         (ok {:session-id "s1"
                              :session-file "s1.ednl"
                              :leaf-id nil}))
                       :attach
                       (if (get-in @hub-state [:sessions (:session command)])
                         (let [replay (attach! (:session command) (:since command 0))]
                           (ok {:session-id (:session command)
                                :session-file "s1.ednl"
                                :leaf-id nil
                                :seq (or (some-> replay last :seq) 0)
                                :replayed (count replay)
                                :truncated? false}))
                         (protocol/failure type "unknown session"))
                       :get-session
                       (ok {:session session
                            :header {:cwd cwd}
                            :entries []
                            :leaf-id nil
                            :count 0})
                       :get-state
                       (ok (session-state config cwd (:thinking-level @stream-state)))
                       :get-live-state (ok idle-live-state)
                       :get-tools (ok fake-tools)
                       :set-thinking-level
                       (do
                         (swap! stream-state assoc :thinking-level (:level command))
                         (ok {:value (:level command)}))
                       :list-sessions
                       (ok {:sessions [(session-summary "s1" "s1.ednl" cwd)]})
                       :read-session-header (ok {:header nil})
                       :render-session-html (ok {:html "<!DOCTYPE html>"})
                       :get-system-prompt-options
                       (ok {:custom-prompt "custom"
                            :append-prompt "append"
                            :cwd cwd
                            :context-files ["/p/AGENTS.md"]})
                       :resume-command
                       (ok {:resume {:session-id "s1"
                                     :session-file "s1.ednl"
                                     :session-dir "/tmp/sessions"
                                     :argv ["kmet" "--session" "s1"]
                                     :cwd cwd}
                            :value (when (:tty? command)
                                     "kmet --session s1")})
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
                       :dialog
                       (let [request (:request command)]
                         (cond
                           (nil? session-id)
                           (protocol/failure
                            type "request targets a session this client is not attached to")

                           (not (map? request))
                           (protocol/failure type ":dialog requires a :request map")

                           (not (contains? protocol/interaction-kinds (:kind request)))
                           (protocol/failure type ":dialog :kind is not a known interaction kind")

                           :else
                           (let [request-id (or (:id request)
                                                (str "ui-" (random-uuid)))
                                 request (assoc request :id request-id)
                                 scope (if (protocol/interaction-secret? request)
                                         :initiator
                                         (or (:scope request) :initiator))
                                 origin (when (= :initiator scope) conn-id)
                                 record (protocol/ui-request request request-id)]
                             (when-let [error (protocol/shape-error record)]
                               (throw (ex-info error
                                               {:type :kmet.app/invalid-interaction})))
                             (let [answer-promise (promise)]
                               (swap! pending assoc request-id
                                      {:promise answer-promise
                                       :session session-id
                                       :origin origin})
                               (emit! (cond-> record
                                        (contains? request :scope)
                                        (assoc :scope scope))
                                      origin)
                               (let [answer (deref answer-promise 5000
                                                   {:cancelled true :value nil})]
                                 (swap! pending dissoc request-id)
                                 (ok {:request-id request-id
                                      :answer answer
                                      :value (protocol/ui-request-answer
                                              answer request)}))))))
                       :respond
                       (let [answer (protocol/respond-answer command)
                             id (:id command)
                             entry (get @pending id)]
                         (if-not (map? answer)
                           (protocol/failure type "respond :answer must be an EDN map")
                           (if-not (and entry
                                        (= session-id (:session entry))
                                        (or (nil? (:origin entry))
                                            (= conn-id (:origin entry))))
                             (ok {:answered false})
                             (do
                               (swap! pending dissoc id)
                               (deliver (:promise entry)
                                        (if (:cause command)
                                          {:cancelled true :value nil}
                                          answer))
                               (emit! {:type :request-resolved
                                       :id id
                                       :reason (or (:cause command)
                                                   (if (true? (:cancelled answer))
                                                     :cancelled
                                                     :answered))}
                                      (:origin entry))
                               (ok {:answered true})))))
                       (protocol/failure type (str "fake has no " type)))]
                 (when (= :prompt type)
                   (emit! {:type :message-start}))
                 (when (= :ui type)
                   (emit! (protocol/ui-request (:record command))))
                 (deliver! (protocol/correlated response (:id command)))))
      :request! (fn [_request] protocol/no-listener)
      :records (fn [] (:records @stream-state))
      :session (fn [] (:session @stream-state))
      :subscribe! (fn
                    ([id listener]
                     (stream/subscribe! stream-state id listener false))
                    ([id listener {:keys [replay?]}]
                     (stream/subscribe! stream-state id listener replay?)))
      :unsubscribe! (fn [id] (stream/unsubscribe! stream-state id))
      :ui! (fn [record]
             (emit! (protocol/ui-request record))
             nil)
      :close! (fn []
                (when-let [session-id (:session @stream-state)]
                  (swap! hub-state update-in [:subscribers session-id] dissoc conn-id))
                (stream/close! stream-state)
                (swap! stream-state assoc :session nil)
                nil)})))

(defn- fake-service
  [auth hub]
  {:connect! (fn
               ([] (fake-connection auth hub))
               ([a] (fake-connection (merge auth a) hub)))})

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
                      (let [command (edn/read-string line)]
                        (if (= :dialog (:type command))
                          (concurrent/spawn (fn [] ((:send! conn) command)))
                          ((:send! conn) command)))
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
    {:service (fake-service auth (fake-hub))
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

;; ─── shared flow helpers ─────────────────────────────────────────────────

(defn- wait-for-record
  [seen pred timeout-ms]
  (support/wait-until #(some pred @seen) timeout-ms)
  (first (filter pred @seen)))

(defn- request-record
  "Wait for a `:ui-request` titled TITLE in SEEN."
  [seen title]
  (wait-for-record seen #(and (= :ui-request (:type %))
                              (= title (:title %)))
                   5000))

(defn- respond!
  "Send an answer map and return the hub's `:answered` value."
  [conn id answer]
  (get-in (ui-client/send! conn {:type :respond :id id :answer answer})
          [:data :answered]))

(defn- dialog!
  "Send a `:dialog` command asynchronously and return its response future."
  [conn request]
  (future (ui-client/send! conn {:type :dialog :request request})))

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
                bad-dialog (ui-client/send! conn
                                            {:type :dialog :id "bad-dlg"
                                             :request {:kind :not-a-kind}})
                bad-respond (ui-client/send! conn
                                             {:type :respond :id "bad-resp"
                                              :answer "not-a-map"})
                dialog-future (dialog! conn {:kind :confirm
                                             :title "Proceed?"})
                dialog-request (request-record seen "Proceed?")
                dialog-respond (respond! conn (:id dialog-request)
                                         {:confirmed true :value true})
                dialog-response (deref dialog-future 5000 nil)
                secret-future (dialog! conn {:kind :input
                                             :title "Key"
                                             :secret? true
                                             :scope :session})
                secret-request (request-record seen "Key")
                secret-respond (respond! conn (:id secret-request)
                                         {:value "sekret"})
                secret-response (deref secret-future 5000 nil)
                session-header (ui-client/read-session-header engine "s1.ednl")
                rendered-html (ui-client/render-session-html engine)
                resume-command (ui-client/resume-command engine false)
                resume-command-tty (ui-client/resume-command engine true)
                resume-info (ui-client/resume-info engine false)
                system-options (ui-client/system-prompt-options engine)
                edn-safe (every? (fn [record]
                                   (try (= record (edn/read-string (pr-str record)))
                                        (catch Throwable _ false)))
                                 @seen)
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
                          :bad-dialog-error (:error bad-dialog)
                          :bad-respond-error (:error bad-respond)
                          :dialog-answer (:answer (get-in dialog-response [:data]))
                          :dialog-value (get-in dialog-response [:data :value])
                          :dialog-respond-answered dialog-respond
                          :dialog-resolved? (some #(and (= :request-resolved (:type %))
                                                        (= (:id dialog-request) (:id %)))
                                                  @seen)
                          :secret-scope (:scope secret-request)
                          :secret-answer (get-in secret-response [:data :answer])
                          :secret-value (get-in secret-response [:data :value])
                          :secret-respond-answered secret-respond
                          :session-header session-header
                          :rendered-html rendered-html
                          :resume-command resume-command
                          :resume-command-tty resume-command-tty
                          :resume-info resume-info
                          :system-options system-options
                          :edn-safe edn-safe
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
                  :event-types [:message-start :ui-request :ui-request :ui-request]
                  :ui-request-session "s1"
                  :ui-request-sequenced? true
                  :respond-unknown false
                  :bad-dialog-error ":dialog :kind is not a known interaction kind"
                  :bad-respond-error "respond :answer must be an EDN map"
                  :dialog-answer {:confirmed true :value true}
                  :dialog-value true
                  :dialog-respond-answered true
                  :dialog-resolved? true
                  :secret-scope :initiator
                  :secret-answer {:value "sekret"}
                  :secret-value "sekret"
                  :secret-respond-answered true
                  :session-header nil
                  :rendered-html "<!DOCTYPE html>"
                  :resume-command nil
                  :resume-command-tty "kmet --session s1"
                  :resume-info {:session-id "s1"
                                :session-file "s1.ednl"
                                :session-dir "/tmp/sessions"
                                :argv ["kmet" "--session" "s1"]
                                :cwd cwd}
                  :system-options {:custom-prompt "custom"
                                   :append-prompt "append"
                                   :cwd cwd
                                   :context-files ["/p/AGENTS.md"]}
                  :edn-safe true
                  :contract connection-contract
                  :replay-on-subscribe? true
                  :detached? true}]
    (doseq [[kind snapshot] snapshots]
      (testing (name kind)
        (is (= expected snapshot)
            (str "the TUI flow sees the same protocol on " (name kind)))))
    (is (apply = (vals snapshots))
        "fake, in-process and socket connections behave interchangeably")))

(defn- connect-pair
  "Two connections over the same fake hub: the in-process client pair and a
   loopback socket server pair."
  [kind]
  (case kind
    :fake
    (let [service (fake-service auth (fake-hub))]
      {:a (ui-client/connect! service auth)
       :b (ui-client/connect! service auth)})

    :in-process
    (let [register (fake-registry)
          service (client/service register)]
      {:a (ui-client/connect! service auth)
       :b (ui-client/connect! service auth)})

    :socket
    (let [register (fake-registry)
          server (start-server! register)
          service (socket-client/service {:port (:port server)
                                          :token "test-token"
                                          :connect-timeout-ms 5000
                                          :command-timeout-ms 5000})]
      {:a (ui-client/connect! service auth)
       :b (ui-client/connect! service auth)
       :stop! (:stop! server)})))

(deftest ^:slow multi-client-interaction-rules-conform-across-transports
  (doseq [kind [:fake :in-process :socket]]
    (testing (name kind)
      (let [{:keys [a b stop!]} (connect-pair kind)]
        (try
          (ui-client/session-for-command! a {:type :create-session})
          (let [seen-a (atom [])
                seen-b (atom [])]
            (ui-client/subscribe! a "a" #(swap! seen-a conj %))
            ;; A publishes an output record; B attaches late and replays it.
            (ui-client/ui! a {:method :notify :message "early"})
            (is (wait-for-record seen-a #(and (= :ui-request (:type %))
                                              (= "early" (:message %)))
                                 5000))
            (is (true? (:success (ui-client/send! b {:type :attach
                                                     :session "s1" :since 0}))))
            (ui-client/subscribe! b "b" #(swap! seen-b conj %))
            (is (wait-for-record seen-b #(and (= :ui-request (:type %))
                                              (= "early" (:message %)))
                                 5000)
                "a late client replays the session's earlier records")
            ;; A opens a session-scoped dialog; B answers it first.
            (let [dlg (dialog! a {:kind :confirm :title "Shared?" :scope :session})
                  request (request-record seen-a "Shared?")]
              (is (some? request))
              (is (wait-for-record seen-b #(and (= :ui-request (:type %))
                                                (= "Shared?" (:title %)))
                                   5000))
              (is (respond! b (:id request) {:confirmed true :value true}))
              (is (not (respond! a (:id request) {:value false}))
                  "the first answer wins")
              (is (= {:confirmed true :value true}
                     (get-in (deref dlg 5000 nil) [:data :answer])))
              (is (wait-for-record seen-b #(and (= :request-resolved (:type %))
                                                (= (:id request) (:id %)))
                                   5000)))
            ;; initiator default: only A receives and answers.
            (let [dlg (dialog! a {:kind :input :title "Only A"})
                  request (request-record seen-a "Only A")]
              (is (some? request))
              (is (not-any? #(and (= :ui-request (:type %))
                                  (= "Only A" (:title %)))
                            @seen-b)
                  "an initiator-scoped request never reaches another client")
              (is (false? (respond! b (:id request) {:value "b"}))
                  "another connection cannot answer an initiator request")
              (is (true? (respond! a (:id request) {:value "a"})))
              (is (= "a" (get-in (deref dlg 5000 nil) [:data :value]))))
            ;; secret forces initiator even when the descriptor asks for broadcast.
            (let [dlg (dialog! a {:kind :input :title "Key"
                                  :secret? true :scope :session})
                  request (request-record seen-a "Key")]
              (is (= :initiator (:scope request)))
              (is (not-any? #(and (= :ui-request (:type %))
                                  (= "Key" (:title %)))
                            @seen-b))
              (is (false? (respond! b (:id request) {:value "b"})))
              (is (true? (respond! a (:id request) {:value "sekret"})))
              (is (= "sekret" (get-in (deref dlg 5000 nil) [:data :value])))))
          (finally
            (ui-client/close! a)
            (ui-client/close! b)
            (when stop! (stop!))))))))

(deftest ^:slow a-minimal-non-tui-protocol-client-uses-the-same-interactions
  ;; A web-stand-in raw EDN client (no kmet.ui.client): handshake, create a
  ;; session, receive a dialog descriptor, answer with :respond, and read the
  ;; correlated response/resolution records.
  (let [server (start-server! (fake-registry))]
    (try
      (let [socket (java.net.Socket.)]
        (try
          (.setSoTimeout socket 5000)
          (.connect socket (java.net.InetSocketAddress. "127.0.0.1"
                                                        (int (:port server))))
          (let [writer (io/writer (.getOutputStream socket))
                reader (io/reader (.getInputStream socket))
                send! (fn [record]
                        (.write writer (str (pr-str record) "\n"))
                        (.flush writer))
                read-one! (fn []
                            (let [line (.readLine reader)]
                              (when line
                                (let [record (edn/read-string line)]
                                  (is (= record (edn/read-string (pr-str record))))
                                  record))))]
            (send! {:type :auth
                    :token "test-token"
                    :cwd cwd
                    :protocol-version protocol/protocol-version
                    :kmet-version (version/kmet-version)
                    :capabilities protocol/protocol-capabilities})
            (is (= :ready (:type (read-one!))))
            (send! {:type :create-session :id "c1"})
            (is (= "s1" (get-in (read-one!) [:data :session-id])))
            (send! {:type :dialog :id "d1"
                    :request {:kind :select
                              :title "Pick"
                              :items [{:value "a" :label "A"}
                                      {:value "b" :label "B"}]}})
            (let [request (loop []
                            (let [record (read-one!)]
                              (if (and (= :ui-request (:type record))
                                       (= :select (:kind record)))
                                record
                                (recur))))]
              (is (= :hub (:source request)) "plain EDN descriptor")
              (is (nil? (:signal request)) "no host function/atom crosses")
              (is (every? keyword? (keys request))
                  "the descriptor carries plain EDN data only")
              (send! {:type :respond :id (:id request)
                      :answer {:value "b" :action :submit}})
              (let [records (loop [acc []]
                              (let [record (read-one!)
                                    acc (conj acc record)]
                                (if (and (= :response (:type record))
                                         (= :dialog (:command record)))
                                  acc
                                  (recur acc))))
                    dialog-response
                    (first (filter #(and (= :response (:type %))
                                         (= :dialog (:command %)))
                                   records))]
                (is (true? (:success dialog-response)))
                (is (= "b" (get-in dialog-response [:data :value]))))))
          (finally (.close socket))))
      (finally
        ((:stop! server))))))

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
