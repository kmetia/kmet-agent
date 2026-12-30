(ns kmet.app.modes.test-server
  "Server mode end to end: `--profile server` serves the session protocol over
   a socket. The same EDN commands as the in-process client create, load and
   attach sessions; a connection is a client over the process's session
   registry, not an agent of its own. The tests cover the transport rules a
   socket adds — authentication, the session cap, a bounded per-wire lane with
   visible gaps, an idle reaper, the unix transport — and the protocol facts a
   remote client depends on: responses correlate by `:id`, stream records carry
   their session and sequence, and a closed connection detaches without
   disposing the session.

   The model is stubbed and the session log lives under target/
   (`kmet.app.test-support`), as for every mode test."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [kmet.app.client :as app-client]
            [kmet.app.client.socket :as socket-client]
            [kmet.app.config :as cfg]
            [kmet.app.commands :as commands]
            [kmet.app.extensions.core :as extensions]
            [kmet.app.hub :as hub]
            [kmet.app.modes.server :as server-mode]
            [kmet.app.session.core :as session]
            [kmet.app.share :as share]
            [kmet.ai.models :as models]
            [kmet.app.packages :as packages]
            [kmet.app.protocol :as protocol]
            [kmet.app.version :as version]
            [kmet.app.root :as root]
            [kmet.app.test-support :as support :refer [with-mode-run]]
            [kmet.host.concurrent :as concurrent]
            [kmet.net.http :as http]
            [kmet.srce.core :as srce]
            [kmet.ui.client :as ui-client]
            [kmet.test-tmp :as test-tmp])
  (:import [java.net InetSocketAddress Socket]))

;; ── the client ────────────────────────────────────────────────────────────

(defn- last-user-text
  "The text of the last user message the stub was asked to complete."
  [opts]
  (some->> (:messages opts)
           (filter #(= :user (:role %)))
           last
           :content
           (filter #(= :text (:type %)))
           (map :text)
           (str/join " ")))

(defn- replying
  "A `send-message` stub that streams back what it was asked."
  []
  (fn [opts]
    (let [text (last-user-text opts)]
      (future
        (when-let [on-text (:on-text opts)] (on-text (str "echo: " text)))
        (when-let [on-done (:on-done opts)] (on-done :stop))
        :done))))

(defn- stalling
  "A stub whose run parks until RELEASE is delivered, so the test can hold a
   run in flight while another connection is served."
  [release]
  (fn [opts]
    (future
      (deref release 30000 :timeout)
      (when-let [on-done (:on-done opts)] (on-done :stop))
      :done)))

(def ^:private branch-entry
  "One user entry for a branch-summary request."
  {:role :user :content [{:type :text :text "hello"}]})

(defn- branch-summary-command
  [id]
  {:type :branch-summary :id id
   :entries [branch-entry]
   :replace-instructions? false})

(defn- announced-stalling
  "A `stalling` stub that delivers STARTED when called and records the call's
   completion signal in SIGNAL's atom when given, for cancellation tests."
  ([started release] (announced-stalling started release nil))
  ([started release signal]
   (fn [opts]
     (when signal (reset! signal (:signal opts)))
     (deliver started true)
     (future
       (deref release 30000 :timeout)
       (when-let [on-done (:on-done opts)] (on-done :stop))
       :done))))

(defn- flooding
  "A `send-message` stub that streams CHUNKS text deltas and then settles."
  [done chunks]
  (fn [opts]
    (future
      (dotimes [i chunks]
        (when-let [on-text (:on-text opts)]
          (on-text (str "chunk-" i " " (apply str (repeat 40 "x"))))))
      (when-let [on-done (:on-done opts)] (on-done :stop))
      (deliver done :done)
      :done)))

(defn- start-reading!
  "The reader thread: collect every record the server writes until the socket
   closes."
  [socket seen closed]
  (concurrent/spawn
   (fn []
     (try
       (with-open [rdr (io/reader (.getInputStream socket))]
         (loop []
           (when-let [line (.readLine rdr)]
             (swap! seen conj (edn/read-string line))
             (recur))))
       (catch Throwable _))
     (reset! closed true))))

(defn- wire-client
  "A raw wire client: SEND! writes one record, READ! starts the reader over
   SEEN (the collected records) and CLOSED, and CLOSE! ends it."
  [send! read! close!]
  (let [seen (atom [])
        closed (atom false)]
    {:send! send!
     :read! (fn [] (read! seen closed))
     :records (fn [] @seen)
     :of-type (fn [type] (filter #(= type (:type %)) @seen))
     :closed? (fn [] @closed)
     :close! close!}))

(defn- narrow-receive-buffer!
  [socket n]
  (try (.setReceiveBufferSize socket (int n))
       (catch IllegalArgumentException _ nil)))

(defn- connect-tcp
  "A raw client socket to PORT with its reader, writer and handshake."
  [port {:keys [token auth auth? read? receive-buffer]
         :or {auth? true read? true}}]
  (let [socket (java.net.Socket.)]
    (when receive-buffer (narrow-receive-buffer! socket receive-buffer))
    (.connect socket (InetSocketAddress. "127.0.0.1" (int port)))
    (let [writer (io/writer (.getOutputStream socket))
          conn (assoc (wire-client
                       (fn [record]
                         (locking writer
                           (.write writer (str (pr-str record) \newline))
                           (.flush writer)))
                       (fn [seen closed] (start-reading! socket seen closed))
                       (fn [] (.close socket)))
                      :socket socket)]
      (when read? ((:read! conn)))
      (when auth?
        ((:send! conn) (merge {:type :auth
                               :token token
                               :protocol-version protocol/protocol-version
                               :kmet-version (version/kmet-version)
                               :capabilities protocol/protocol-capabilities}
                              auth)))
      conn)))

(defn- listening-record
  "The mode's `:listening` announcement from its own stdout, or nil until the
   announcement line is whole."
  [out]
  (first (keep (fn [line]
                 (try
                   (let [record (edn/read-string line)]
                     (when (= :listening (:type record)) record))
                   (catch Throwable _ nil)))
               (remove str/blank? (str/split-lines out)))))

(def ^:private boot-wait-ms
  "How long a mode boot may take to announce `:listening`."
  60000)

(defn- start!
  "Boot `--profile server` with ARGS and return the announcement plus `:stop!`."
  [args]
  (let [signal (java.net.ServerSocket. 0)
        accepted (future (.accept signal))
        stdin-client (Socket. "127.0.0.1" (.getLocalPort signal))
        stdin-peer @accepted
        out (java.io.StringWriter.)
        result (future (binding [*in* (io/reader (.getInputStream stdin-peer))]
                         (support/run-main-into (into ["--profile" "server"] args) out)))
        announced (do (when-not (support/wait-until #(listening-record (str out)) boot-wait-ms)
                        (throw (ex-info "the server never announced a port"
                                        {:out (str out)})))
                      (listening-record (str out)))]
    {:port (:port announced)
     :socket (:socket announced)
     :transport (:transport announced)
     :token (:token announced)
     :max-sessions (:max-sessions announced)
     :records (fn [] (keep (fn [line]
                             (try (edn/read-string line) (catch Throwable _ nil)))
                           (remove str/blank? (str/split-lines (str out)))))
     :stop! (fn []
              (.close stdin-client)
              (deref result 60000 {:code ::timeout}))
     :result result}))

(defn- with-server
  "Run F with a served socket. F gets `{:port :socket :token :conn! :stop!}`."
  ([f] (with-server {} f))
  ([{:keys [send-message patch args load-resources!]} f]
   (with-mode-run
     (or send-message (replying))
     load-resources!
     (fn []
       (let [server (start! (cond-> (vec (or args []))
                              patch (conj "--patch" patch)))
             opened (atom [])
             conn! (fn conn!
                     ([] (conn! {}))
                     ([opts]
                      (let [c (connect-tcp (:port server)
                                           (merge {:token (:token server)} opts))]
                        (swap! opened conj c)
                        c)))]
         (try
           (f (assoc server :conn! conn!))
           (finally
             (doseq [c @opened] ((:close! c)))
             ((:stop! server)))))))))

(defn- ready
  "Wait until CONN's handshake has finished."
  [conn]
  (support/wait-until #(seq ((:of-type conn) :ready)))
  (first ((:of-type conn) :ready)))

(defn- answered?
  "Has CONN received the response for request ID within TIMEOUT-MS?"
  ([conn id] (answered? conn id 5000))
  ([conn id timeout-ms]
   (support/wait-until #(some? (first (filter (fn [r] (= id (:id r)))
                                              ((:records conn)))))
                       timeout-ms)))

(defn- wait-for-type
  "Wait until CONN has received a record of TYPE within TIMEOUT-MS."
  ([conn type] (wait-for-type conn type 30000))
  ([conn type timeout-ms]
   (support/wait-until #(some (fn [r] (= type (:type r))) ((:records conn)))
                       timeout-ms)))

(defn- interaction-request
  "The first pending interaction request record of KIND in CONN's records."
  [conn kind]
  (first (filter #(and (= :ui-request (:type %))
                       (= kind (:kind %)))
                 ((:records conn)))))

(defn- wait-for-interaction
  "Wait until CONN has received an interaction request of KIND."
  ([conn kind] (wait-for-interaction conn kind 5000))
  ([conn kind timeout-ms]
   (support/wait-until #(some? (interaction-request conn kind)) timeout-ms)))

(defn- wait-for-resolution
  "Wait until CONN has received the :request-resolved record for ID with REASON."
  ([conn id reason] (wait-for-resolution conn id reason 5000))
  ([conn id reason timeout-ms]
   (support/wait-until
    #(some (fn [r] (and (= :request-resolved (:type r))
                        (= id (:id r))
                        (= reason (:reason r))))
           ((:records conn)))
    timeout-ms)))

(defn- interaction-traffic?
  "Predicate matching an interaction request of KIND or any resolution record."
  [kind]
  (fn [record]
    (or (and (= :ui-request (:type record))
             (= kind (:kind record)))
        (= :request-resolved (:type record)))))

(defn- resync!
  ([conn] (resync! conn 10 5000))
  ([conn max-asks answer-wait-ms]
   (loop [n 1]
     (let [id (str "resync-" n)]
       ((:send! conn) {:type :get-state :id id})
       (cond
         (answered? conn id answer-wait-ms) true
         (< n max-asks) (recur (inc n))
         :else false)))))

(defn- verdict
  "Wait until CONN has been answered `:ready` or refused with `:error`."
  [conn]
  (support/wait-until #(or (seq ((:of-type conn) :ready))
                           (seq ((:of-type conn) :error)))
                      5000)
  (if (seq ((:of-type conn) :ready)) :ready :refused))

(defn- connect-when-accepted
  [conn! timeout-ms]
  (let [deadline (+ (concurrent/monotonic-ms) (long timeout-ms))]
    (loop []
      (let [c (try (conn!) (catch Throwable _ nil))]
        (cond
          (and c (= :ready (verdict c))) c
          (< (concurrent/monotonic-ms) deadline)
          (do (when c ((:close! c)))
              (Thread/sleep 25)
              (recur))
          :else nil)))))

(defn- protocol-client
  "The production socket client for SERVER's announced transport."
  [{:keys [port socket transport token]}]
  (socket-client/connect!
   (cond-> {:token token}
     (= :unix transport) (assoc :socket socket)
     (not= :unix transport) (assoc :port port))))

(defn- project-cwd
  []
  (str (fs/absolutize ".")))

(defn- create-session!
  [conn]
  ((:send! conn) {:type :create-session
                  :dir (str (support/sessions-dir))
                  :cwd (project-cwd)}))

;; ── the gate: an approval answered by a client ────────────────────────────

(def ^:private ask-all-patch
  "A composition layer that mounts the gate for this process."
  (test-tmp/temp-file! ".edn"))

(defn- ask-all!
  []
  (spit ask-all-patch
        (pr-str {:patch [{:id :permissions
                          :plugin 'kmet.app.permissions/permissions
                          :config {:policy :ask-all}}]}))
  ask-all-patch)

(defn- tool-calling
  "A stub whose first call asks for a bash tool call and whose second streams a
   closing answer."
  []
  (let [n (atom 0)]
    (fn [opts]
      (future
        (if (= 1 (swap! n inc))
          (do (when-let [f (:on-tool-call opts)]
                (f {:id "call-1" :name "bash" :arguments {:command "echo approved"}}))
              (when-let [f (:on-done opts)] (f "tool_use")))
          (do (when-let [f (:on-text opts)] (f "done"))
              (when-let [f (:on-done opts)] (f "end_turn"))))
        :done))))

;; ── tests: the session protocol over the socket ───────────────────────────

(deftest ^:slow a-socket-client-round-trips-the-session-protocol
  ;; The production client over the production server: create, prompt, event
  ;; stream, attach replay, detach. Every record is EDN, every response
  ;; correlates by id, and the stream carries its session and sequence.
  (with-server
    (fn [server]
      (let [c (protocol-client server)]
        (try
          (let [created (create-session! c)
                sid (get-in created [:data :session-id])
                prompted ((:send! c) {:type :prompt :id "p1" :message "hello"})]
            (is (= :create-session (:command created)))
            (is (true? (:success created)))
            (is (string? sid))
            (is (= sid ((:session c))) "create-session binds the client")
            (is (= :prompt (:command prompted)))
            (is (= :started (get-in prompted [:data :disposition :action])))
            (is (support/wait-until
                 #(some (fn [r] (= :agent-settled (:type r))) ((:records c)))
                 30000)
                "the run's records arrive as a stream")
            (is (some #(= :message-update (:type %)) ((:records c))))
            (is (some #(and (= :message-start (:type %))
                            (= sid (:session %))
                            (pos? (:seq %)))
                      ((:records c)))
                "stream records carry their session and sequence")
            (is (every? #(= % (edn/read-string (pr-str %))) ((:records c)))
                "every socket record round-trips as EDN")
            (let [state ((:send! c) {:type :get-state :id "st1"})]
              (is (true? (:success state)))
              (is (= state (edn/read-string (pr-str state)))
                  "the live state round-trips as EDN"))
            (let [view ((:send! c) {:type :get-session :id "s1"})]
              (is (true? (:success view)))
              (is (vector? (get-in view [:data :entries])))
              (is (= view (edn/read-string (pr-str view)))
                  "the session view round-trips as EDN"))
            (let [commands ((:send! c) {:type :get-commands :id "g1"})]
              (is (true? (:success commands)))
              (is (some #(= :builtin (:source %))
                        (get-in commands [:data :commands]))
                  "the portable builtins are registered for the wire"))
            (let [attached ((:send! c) {:type :attach :id "a1"
                                        :session sid :since 0})]
              (is (true? (:success attached)))
              (is (some #(and (= :message-start (:type %)) (= sid (:session %)))
                        ((:records c)))
                  "attach replays the session's records"))
            (let [bad ((:send! c) {:type :attach :id "bad" :session "missing"})]
              (is (false? (:success bad)))
              (is (= sid ((:session c)))
                  "a failed attach leaves the attachment alone"))
            ((:ui! c) {:method :notify :message "hi"})
            (is (support/wait-until
                 #(some (fn [r] (= :ui-request (:type r))) ((:records c)))
                 5000)
                "an extension UI record crosses the socket")
            ((:send! c) {:type :detach :id "d1"})
            (is (nil? ((:session c))) "detach drops the attachment"))
          (finally ((:close! c))))))))

(deftest ^:slow two-clients-keep-independent-stream-cursors
  ;; Both clients attach to one session: a late client replays only the
  ;; records after its own `:since` cursor, and once both are attached each
  ;; receives the same live broadcast under the session's next sequence
  ;; number.
  (with-server
    (fn [server]
      (let [a (protocol-client server)
            b (protocol-client server)
            stream-seqs (fn [conn]
                          (mapv :seq (filter :seq ((:records conn)))))]
        (try
          (let [sid (get-in (create-session! a) [:data :session-id])]
            ((:send! a) {:type :prompt :id "p1" :message "first"})
            (is (wait-for-type a :agent-settled)
                "the first run settles")
            (let [seqs (stream-seqs a)
                  since (first seqs)
                  after-first (last seqs)]
              (is (true? (:success ((:send! b) {:type :attach :id "a1"
                                                :session sid :since since}))))
              (let [replayed (stream-seqs b)]
                (is (= (filterv #(> % since) seqs) replayed)
                    "the late client replays only records after its own cursor")
                (is (seq replayed) "the replay is not empty"))
              ((:send! a) {:type :prompt :id "p2" :message "second"})
              (doseq [c [a b]]
                (is (support/wait-until
                     #(some (fn [r] (and (= :agent-settled (:type r))
                                         (> (:seq r) after-first)))
                            ((:records c)))
                     30000)
                    "both clients receive the live run's broadcast"))
              (let [live-seqs (fn [conn]
                                (filterv #(> % after-first)
                                         (stream-seqs conn)))]
                (is (= (live-seqs a) (live-seqs b))
                    "the two clients share the same live stream"))))
          (finally
            ((:close! a))
            ((:close! b))))))))

(deftest ^:slow a-socket-client-service-connects
  (with-server
    (fn [server]
      (let [c ((:connect!
                (socket-client/service {:port (:port server)
                                        :token (:token server)})))]
        (try
          (is (true? (:success (create-session! c))))
          (finally ((:close! c))))))))

(deftest a-deferred-socket-client-reads-the-invocation
  ;; An attached `--profile tui` mounts the socket client row with the invocation: --port
  ;; or --socket names the target, --token authenticates, and the run
  ;; overrides ride the auth record the server creates the agent from.
  (let [seen (atom nil)]
    (with-redefs [socket-client/connect!
                  (fn [opts]
                    (reset! seen opts)
                    {:close! (fn [] nil)})]
      (let [service (socket-client/service
                     {:invocation {:port 7777 :token "t" :model "m"}})]
        (is (true? (:remote? service)))
        ((:connect! service))
        (is (= {:host "127.0.0.1" :port 7777} (select-keys @seen [:host :port])))
        (is (= "t" (:token @seen)))
        (is (= "m" (get-in @seen [:auth :model])))
        (is (string? (get-in @seen [:auth :cwd])))
        ((:connect! service) {:model "client-model" :thinking :high})
        (is (= "client-model" (get-in @seen [:auth :model]))
            "connect-time auth carries explicit run overrides, not a full config")
        (is (nil? (get-in @seen [:auth :config]))
            "the client sends no full loaded config")))))

(deftest ^:slow a-remote-front-end-opens-and-reattaches-a-session
  ;; The attached TUI startup path: a connection creates the session, then a
  ;; second connection resolves the same id and attaches. `session-for-command!`
  ;; returns the session view the TUI renders from.
  (with-server
    (fn [server]
      (let [service (fn []
                      (socket-client/service {:port (:port server)
                                              :token (:token server)}))
            conn (ui-client/connect! (service))]
        (try
          (let [session (ui-client/session-for-command!
                         conn {:type :create-session})
                sid (:id session)]
            (is (string? sid))
            (is (true? (:remote? conn)))
            (is (= sid ((:session conn))))
            (is (some? (:header session)))
            (let [second (ui-client/connect! (service))]
              (try
                (is (= sid (:id (ui-client/session-for-command!
                                 second {:type :resolve-session :path sid}))))
                (is (= sid ((:session second))))
                (finally ((:close! second))))))
          (finally ((:close! conn))))))))

(deftest ^:slow a-late-socket-listener-can-replay-history
  ;; The TUI attaches before it can build its event handler. A socket conn's
  ;; opt-in replay delivers the records already in the ring, so a remote
  ;; renderer does not lose the attach/run history.
  (with-server
    (fn [server]
      (let [c (protocol-client server)
            seen (atom [])]
        (try
          (create-session! c)
          ((:send! c) {:type :prompt :id "p1" :message "hello"})
          (is (support/wait-until
               #(some (fn [r] (= :agent-settled (:type r))) ((:records c)))
               30000))
          ((:subscribe! c) "replay" #(swap! seen conj %)
                           {:replay? true})
          (is (some (fn [r] (= :message-start (:type r))) @seen)
              "the listener receives the replay")
          (is (some (fn [r] (= :agent-settled (:type r))) @seen))
          (finally ((:close! c))))))))

(deftest ^:slow a-listener-may-send-and-wait
  ;; A record listener runs on its own thread, not the socket reader: a
  ;; listener that sends a command and waits for its response must not block
  ;; the only thread that can read that response. This is the shape of the
  ;; TUI's `:ui-request` answer path.
  (with-server
    (fn [server]
      (let [c (protocol-client server)
            answer (atom nil)]
        (try
          (create-session! c)
          ((:subscribe! c) "listener-send"
                           (fn [record]
                             (when (and (= :message-start (:type record))
                                        (nil? @answer))
                               (reset! answer
                                       ((:send! c) {:type :get-state :id "from-listener"})))))
          ((:send! c) {:type :prompt :id "p1" :message "hello"})
          (is (support/wait-until #(some? @answer) 10000)
              "the listener's command was answered while the listener waited")
          (is (true? (:success @answer)))
          (finally ((:close! c))))))))

(deftest ^:slow a-stalled-run-does-not-block-another-client
  ;; The server thread serves commands; a run executes on its own thread. One
  ;; client's stalled turn must not stop another connection from reading its
  ;; session.
  (let [release (promise)]
    (with-server
      {:send-message (stalling release)}
      (fn [server]
        (let [a (protocol-client server)
              b (protocol-client server)]
          (try
            (create-session! a)
            (create-session! b)
            ((:send! a) {:type :prompt :id "pa" :message "stall"})
            (is (support/wait-until
                 #(some (fn [r] (= :turn-start (:type r))) ((:records a)))
                 10000)
                "the stalled run started")
            (is (true? (:success ((:send! b) {:type :get-state :id "b1"})))
                "the other connection is still served")
            (deliver release :stop)
            (is (support/wait-until
                 #(some (fn [r] (= :agent-settled (:type r))) ((:records a)))
                 10000))
            (finally
              ((:close! a))
              ((:close! b)))))))))

(deftest ^:slow closing-a-client-leaves-the-run-alive-for-another
  ;; A run belongs to the session, not the connection that asked: closing
  ;; one client's socket detaches only that client, and the other attached
  ;; client still sees the run settle.
  (let [release (promise)]
    (with-server
      {:send-message (stalling release)}
      (fn [server]
        (let [a (protocol-client server)
              b (protocol-client server)]
          (try
            (let [sid (get-in (create-session! a) [:data :session-id])]
              (is (true? (:success ((:send! b) {:type :attach :id "a1"
                                                :session sid :since 0})))
                  "the second client attaches to the same session")
              ((:send! a) {:type :prompt :id "p1" :message "stall"})
              (is (wait-for-type b :turn-start 10000)
                  "the second client sees the run start")
              ((:close! a))
              (deliver release :stop)
              (is (wait-for-type b :agent-settled 10000)
                  "the run settles after the first client's socket closed")
              (is (true? (get-in ((:send! b) {:type :get-state :id "s1"})
                                 [:data :live?]))
                  "the session stays live and addressable"))
            (finally
              ((:close! b)))))))))

(deftest ^:slow two-connections-hold-two-sessions
  ;; A connection is a client, not an agent: each creates and owns its own
  ;; session, and one client's move does not touch the other's.
  (with-server
    (fn [server]
      (let [a (protocol-client server)
            b (protocol-client server)]
        (try
          (let [sa (get-in (create-session! a) [:data :session-id])
                sb (get-in (create-session! b) [:data :session-id])]
            (is (not= sa sb) "the two connections created two sessions")
            (is (= sa (get-in ((:send! a) {:type :get-state :id "a1"})
                              [:data :id])))
            (is (= sb (get-in ((:send! b) {:type :get-state :id "b1"})
                              [:data :id])))
            (let [moved (get-in ((:send! a) {:type :new-session :id "n1"})
                                [:data :value :session :id])]
              (is (string? moved))
              (is (not= sa moved))
              (is (= moved (get-in ((:send! a) {:type :get-state :id "a2"})
                                   [:data :id]))
                  "the connection that asked moved")
              (is (= sb (get-in ((:send! b) {:type :get-state :id "b2"})
                                [:data :id]))
                  "the other connection did not"))
            (is (true? (:success ((:send! a) {:type :clone :id "c1"})))
                ":clone is served over the socket"))
          (finally
            ((:close! a))
            ((:close! b))))))))

(deftest ^:slow an-unknown-command-is-a-failure-record
  (with-server
    (fn [server]
      (let [c (protocol-client server)]
        (try
          (create-session! c)
          (let [answer ((:send! c) {:type :no-such-command :id "u1"})]
            (is (= :response (:type answer)))
            (is (false? (:success answer)))
            (is (str/includes? (str (:error answer)) "Unknown command")))
          (finally ((:close! c))))))))

(deftest ^:slow a-client-that-stops-reading-gets-a-gap-and-resyncs
  ;; A run streams to its end whether or not the client is reading. The lane is
  ;; one record deep and the receive buffer tiny, so a client that stops reading
  ;; sees a gap instead of silently losing the middle of a message, then
  ;; resyncs with get-state.
  (let [done (promise)]
    (with-server
      {:send-message (flooding done 4000)
       :args ["--queue-depth" "1"]}
      (fn [{:keys [conn!]}]
        (let [c (conn! {:read? false :receive-buffer 1024})]
          ;; auth is part of conn!; create and prompt still arrive in order even
          ;; though this raw client is not reading yet.
          ((:send! c) {:type :create-session
                       :dir (str (support/sessions-dir))
                       :cwd (project-cwd)})
          ((:send! c) {:type :prompt :id "p1" :message "flood"})
          (is (= :done (deref done 60000 :timeout))
              "the run streamed to its end without waiting for the client")
          ((:read! c))
          (is (support/wait-until #(seq ((:of-type c) :stream-gap)) 60000)
              "the client learns its stream has a hole")
          (let [gap (first ((:of-type c) :stream-gap))]
            (is (pos? (:dropped gap)) "the gap counts what it lost"))
          (is (resync! c) "and the client resyncs with get-state"))))))

;; ── tests: the transport's rules ──────────────────────────────────────────

(deftest ^:slow a-connection-must-authenticate-before-it-gets-a-client
  (with-server
    (fn [{:keys [conn!]}]
      (let [unauthed (conn! {:auth? false})]
        ((:send! unauthed) {:type :get-state :id "x"})
        (is (support/wait-until #(seq ((:of-type unauthed) :error)))
            "a command before authentication is answered with an error")
        (is (str/includes? (str (:error (first ((:of-type unauthed) :error))))
                           "authenticate first"))
        (is (support/wait-until (:closed? unauthed) 5000) "the socket is closed"))
      (let [wrong (conn! {:token "not-the-token"})]
        (is (support/wait-until #(seq ((:of-type wrong) :error))))
        (is (str/includes? (str (:error (first ((:of-type wrong) :error))))
                           "authentication failed"))
        (is (support/wait-until (:closed? wrong) 5000)))
      (let [right (conn!)]
        (ready right)
        (is (some? (first ((:of-type right) :ready))))))))

(deftest ^:slow a-supplied-token-is-the-way-in-and-is-not-echoed
  (with-server
    {:args ["--token" "secret-token"]}
    (fn [{:keys [conn! records]}]
      (is (nil? (:token (first (filter #(= :listening (:type %)) (records)))))
          "the listening record does not echo the supplied token")
      (let [ok (conn! {:token "secret-token"})]
        (ready ok)
        (is (some? (first ((:of-type ok) :ready))))
        (let [bad (conn! {:token "wrong-token"})]
          (is (support/wait-until #(seq ((:of-type bad) :error))))
          (is (str/includes? (str (:error (first ((:of-type bad) :error))))
                             "authentication failed")))))))

(deftest ^:slow server-session-dir-is-the-hub-process-root
  (let [dir (test-tmp/temp-dir! "server-session-dir-")]
    (with-server
      {:args ["--session-dir" dir]}
      (fn [server]
        (let [c (protocol-client server)]
          (try
            (let [created ((:send! c) {:type :create-session :id "c1"
                                       :cwd (project-cwd)})
                  file (get-in created [:data :session-file])]
              (is (true? (:success created)))
              (is (str/starts-with? (str (fs/absolutize file))
                                    (str (fs/absolutize dir)))
                  "the server's --session-dir is the hub root for socket sessions"))
            (finally ((:close! c)))))))))

(deftest server-mode-is-inert-under-a-diagnostic-mount
  (let [loaded (atom false)]
    (with-redefs [packages/load-global-resources! (fn [] (reset! loaded true))]
      (let [{:keys [code out]} (support/run-main-isolated ["--profile" "server" "--dump-state"])]
        (is (= 0 code))
        (is (some #(and (str/includes? % ":mode-server") (str/includes? % ":active"))
                  (str/split-lines out))
            "the mode row mounts and activates in a diagnostic boot")
        (is (not (str/includes? out ":listening")) "and nothing listened")
        (is (false? @loaded) "and loads no process resources")))))

(deftest ^:slow server-mode-loads-process-resources
  ;; The server front end loads the process's skills and prompt templates
  ;; before binding its socket: every session's get-commands and prompt
  ;; expansion see them. The client asks for expansion with `:expand?`.
  (let [agent-dir (support/resource-fixture)
        request (atom nil)]
    (with-server
      {:args ["--agent-dir" agent-dir]
       :load-resources! support/load-resources!
       :send-message (support/capturing-answer request "ok")}
      (fn [server]
        (let [c (protocol-client server)]
          (try
            (create-session! c)
            (let [commands ((:send! c) {:type :get-commands :id "g1"})
                  rows (get-in commands [:data :commands])]
              (is (true? (:success commands)))
              (is (some #(and (= "skill:tea-guide" (:name %))
                              (= :skill (:source %)))
                        rows)
                  "get-commands lists the loaded skill")
              (is (some #(and (= "greet" (:name %))
                              (= :prompt (:source %)))
                        rows)
                  "get-commands lists the loaded prompt template"))
            ((:send! c) {:type :prompt :id "p1" :message "/greet Bob" :expand? true})
            (is (support/wait-until
                 #(some (fn [r] (= :agent-settled (:type r))) ((:records c)))
                 30000)
                "the run settles")
            (is (str/includes? (str (last-user-text @request))
                               "Say hello to Bob.")
                "the prompt expands through the loaded template")
            (finally ((:close! c)))))))))

(deftest ^:slow an-approval-is-answered-by-the-client
  ;; The policy asks, the registry sends the question to both subscribers,
  ;; and the first answer wins: the call runs with `:allow` while the later
  ;; denial changes nothing.
  (with-server
    {:send-message (tool-calling) :patch (ask-all!)}
    (fn [server]
      (let [c (protocol-client server)
            d (protocol-client server)
            asked (fn [conn]
                    (first (filter (fn [r] (= :request (:type r)))
                                   ((:records conn)))))]
        (try
          (let [sid (get-in (create-session! c) [:data :session-id])]
            (is (true? (:success ((:send! d) {:type :attach :id "a2"
                                              :session sid :since 0})))
                "the second client attaches to the same session")
            ((:send! c) {:type :prompt :id "p1" :message "run a tool"})
            (is (support/wait-until #(and (asked c) (asked d)) 20000)
                "the policy asked, and both clients saw the question")
            (let [request (asked c)]
              (is (= request (asked d))
                  "both clients receive the same pending request")
              (is (= :ask (:method request)))
              (is (= "bash" (:tool-name request)))
              (is (= "$ echo approved" (:call request))
                  "the hub resolves the tool call's one-line title for the client")
              (is (string? (:session request)))
              (is (true? (get-in ((:send! c) {:type :respond :id (:id request)
                                              :data {:decision :allow}})
                                 [:data :answered]))
                  "the first client's answer is accepted")
              (is (false? (get-in ((:send! d) {:type :respond :id (:id request)
                                               :data {:decision :deny}})
                                  [:data :answered]))
                  "the second answer changes nothing")
              (doseq [client [c d]]
                (is (wait-for-type client :agent-settled)
                    "an approved call runs and its run settles"))
              (let [end (first (filter (fn [r] (= :tool-execution-end (:type r)))
                                       ((:records c))))]
                (is (some? end))
                (is (false? (:is-error end)))
                (is (str/includes? (pr-str (:result end)) "approved")))))
          (finally
            ((:close! c))
            ((:close! d))))))))

(deftest ^:slow a-pending-approval-survives-a-detach-and-replays-to-a-late-client
  ;; One client detaching while another is attached leaves the approval open;
  ;; a late subscriber receives the pending question, and the remaining
  ;; client's answer settles it for the waiting run.
  (with-server
    {:send-message (tool-calling) :patch (ask-all!)}
    (fn [server]
      (let [c (protocol-client server)
            late (protocol-client server)]
        (try
          (let [sid (get-in (create-session! c) [:data :session-id])]
            ((:send! c) {:type :prompt :id "p1" :message "run a tool"})
            (is (support/wait-until
                 #(some (fn [r] (= :request (:type r))) ((:records c)))
                 20000))
            (let [request (first (filter (fn [r] (= :request (:type r)))
                                         ((:records c))))]
              (is (true? (:success ((:send! late) {:type :attach :id "late"
                                                   :session sid :since 0}))))
              (is (support/wait-until
                   #(some (fn [r] (and (= :request (:type r))
                                       (= (:id request) (:id r))))
                          ((:records late)))
                   5000)
                  "a late subscriber receives the pending approval")
              (is (true? (:success ((:send! c) {:type :detach :id "detach-c"}))))
              (is (empty? (filter (fn [r]
                                    (and (= :request-resolved (:type r))
                                         (= (:id request) (:id r))))
                                  ((:records late))))
                  "the pending approval is not dismissed while a client remains")
              (is (true? (get-in ((:send! late)
                                  {:type :respond
                                   :id (:id request)
                                   :data {:decision :allow}})
                                 [:data :answered]))
                  "the remaining client answers the approval")
              (is (support/wait-until
                   #(some (fn [r] (and (= :request-resolved (:type r))
                                       (= (:id request) (:id r))
                                       (= :answered (:reason r))))
                          ((:records late)))
                   5000)
                  "the resolution reaches the attached client")
              (is (wait-for-type late :agent-settled)
                  "the approved call runs and settles")))
          (finally
            ((:close! c))
            ((:close! late))))))))

(deftest ^:slow a-pending-approval-denies-when-the-last-client-detaches
  ;; With no subscriber left, the registry answers the waiting approval with a
  ;; deny and publishes :request-resolved :detached; a later attach replays
  ;; the resolved question and the finished run.
  (with-server
    {:send-message (tool-calling) :patch (ask-all!)}
    (fn [server]
      (let [c (protocol-client server)
            late (protocol-client server)]
        (try
          (let [sid (get-in (create-session! c) [:data :session-id])]
            ((:send! c) {:type :prompt :id "p1" :message "run a tool"})
            (is (support/wait-until
                 #(some (fn [r] (= :request (:type r))) ((:records c)))
                 20000))
            (let [request (first (filter (fn [r] (= :request (:type r)))
                                         ((:records c))))]
              (is (true? (:success ((:send! c) {:type :detach :id "last"}))))
              (is (true? (:success ((:send! late) {:type :attach :id "late"
                                                   :session sid :since 0}))))
              (is (support/wait-until
                   #(some (fn [r] (and (= :request-resolved (:type r))
                                       (= (:id request) (:id r))
                                       (= :detached (:reason r))))
                          ((:records late)))
                   20000)
                  "the last subscriber's detach resolves the question :detached")
              (is (wait-for-type late :agent-settled)
                  "the denied call lets the run settle")))
          (finally
            ((:close! c))
            ((:close! late))))))))

(deftest ^:slow two-clients-racing-responses-have-one-winner
  ;; Concurrent :respond commands for the same pending approval: exactly one
  ;; is accepted, the other is answered false, and one resolution is
  ;; published to every client.
  (with-server
    {:send-message (tool-calling) :patch (ask-all!)}
    (fn [server]
      (let [c (protocol-client server)
            d (protocol-client server)]
        (try
          (let [sid (get-in (create-session! c) [:data :session-id])]
            (is (true? (:success ((:send! d) {:type :attach :id "d2"
                                              :session sid :since 0}))))
            ((:send! c) {:type :prompt :id "p1" :message "run a tool"})
            (is (support/wait-until
                 #(and (some (fn [r] (= :request (:type r))) ((:records c)))
                       (some (fn [r] (= :request (:type r))) ((:records d))))
                 20000))
            (let [request (first (filter (fn [r] (= :request (:type r)))
                                         ((:records c))))
                  gate (promise)
                  answer (fn [conn decision]
                           (future
                             (deref gate 5000 :timeout)
                             (get-in ((:send! conn)
                                      {:type :respond
                                       :id (:id request)
                                       :data {:decision decision}})
                                     [:data :answered])))
                  rc (answer c :allow)
                  rd (answer d :deny)]
              (deliver gate :go)
              (let [results [(deref rc 5000 ::timeout)
                             (deref rd 5000 ::timeout)]]
                (is (= 1 (count (filter true? results)))
                    "exactly one racing response is accepted")
                (is (= 1 (count (filter false? results)))
                    "the losing response answers false"))
              (doseq [conn [c d]]
                (is (support/wait-until
                     #(= 1 (count (filter (fn [r]
                                            (and (= :request-resolved (:type r))
                                                 (= (:id request) (:id r))))
                                          ((:records conn)))))
                     5000)
                    "each client sees one resolution record"))
              (is (wait-for-type c :agent-settled)
                  "the run settles once after the winning answer")))
          (finally
            ((:close! c))
            ((:close! d))))))))

(defn- hub-extension-context
  "The session context a hub operation binds: SID plus the composition's
   hub UI provider port, which routes dialogs and output to that session's
   stream."
  [sid]
  {:session (fn [] {:id sid})
   :front-end {:mode :rpc :has-ui true
               :ui (:port (srce/get (root/ctx) :ui))}})

(deftest ^:slow an-extension-dialog-request-routes-through-the-hub
  ;; The server's session context carries the hub UI provider as the
  ;; extension front-end surface: an extension's dialog request becomes a
  ;; :ui-request record on the run's session stream, and the first client
  ;; answer resolves it.
  (let [prev-root (root/reset-root!)]
    (try
      (with-server
        (fn [server]
          (let [c (protocol-client server)
                answer (atom nil)]
            (try
              (let [sid (get-in (create-session! c) [:data :session-id])]
                (future
                  (binding [extensions/*agent-context* (hub-extension-context sid)]
                    (reset! answer
                            (extensions/ui-call :request
                                                {:kind :confirm
                                                 :title "Continue?"
                                                 :message "run it"}))))
                (is (support/wait-until
                     #(some (fn [r] (and (= :ui-request (:type r))
                                         (= :confirm (:kind r))))
                            ((:records c)))
                     10000)
                    "the extension dialog reaches the attached client")
                (let [request (first (filter #(and (= :ui-request (:type %))
                                                   (= :confirm (:kind %)))
                                             ((:records c))))]
                  (is (= sid (:session request)))
                  (is (= "Continue?" (:title request)))
                  (is (string? (:id request)))
                  (is (true? (get-in ((:send! c) {:type :respond
                                                  :id (:id request)
                                                  :confirmed true
                                                  :cancelled false})
                                     [:data :answered]))))
                (binding [extensions/*agent-context* (hub-extension-context sid)]
                  (extensions/ui-call :notify "hub output" :info))
                (is (support/wait-until
                     #(some (fn [r] (and (= :ui-request (:type r))
                                         (= :notify (:method r))
                                         (= "hub output" (:message r))))
                            ((:records c)))
                     5000)
                    "hub output calls publish records on the run's session stream")
                (is (support/wait-until #(= true @answer) 5000)
                    "the first answer resolves the extension dialog"))
              (finally ((:close! c)))))))
      (finally (root/restore-root! prev-root)))))

(deftest ^:slow an-extension-dialog-times-out-with-the-abi-default
  ;; A real-server extension dialog with a short hub timeout resolves with
  ;; :request-resolved :timeout on the stream and the confirm ABI default false.
  (let [prev-root (root/reset-root!)]
    (try
      (with-redefs [hub/default-ui-request-timeout-ms 40]
        (with-server
          (fn [server]
            (let [c (protocol-client server)]
              (try
                (let [sid (get-in (create-session! c) [:data :session-id])
                      answer (promise)]
                  (future
                    (binding [extensions/*agent-context* (hub-extension-context sid)]
                      (deliver answer
                               (extensions/ui-call :request
                                                   {:kind :confirm
                                                    :title "Continue?"}))))
                  (is (support/wait-until
                       #(some (fn [r] (and (= :ui-request (:type r))
                                           (= :confirm (:kind r))))
                              ((:records c)))
                       5000)
                      "the dialog reaches the client")
                  (let [req (first (filter (fn [r] (and (= :ui-request (:type r))
                                                        (= :confirm (:kind r))))
                                           ((:records c))))]
                    (is (false? (deref answer 5000 ::timeout))
                        "an unanswered confirm takes the ABI default")
                    (is (support/wait-until
                         #(some (fn [r] (and (= :request-resolved (:type r))
                                             (= (:id req) (:id r))
                                             (= :timeout (:reason r))))
                                ((:records c)))
                         5000)
                        "the timeout resolution is published to attached clients")))
                (finally ((:close! c))))))))
      (finally (root/restore-root! prev-root)))))

(deftest ^:slow a-slow-listener-gets-a-gap
  ;; The listener queue is bounded; a listener that stops draining loses the
  ;; middle and sees a :stream-gap before what survives, instead of growing the
  ;; client's memory with the whole run.
  (let [done (promise)
        release (promise)
        seen (atom [])]
    (with-server
      {:send-message (flooding done 6000)
       :args ["--queue-depth" "10000"]}
      (fn [server]
        (let [c (protocol-client server)]
          (try
            (create-session! c)
            ((:subscribe! c) "slow-listener"
                             (fn [record]
                               (deref release 30000 :timeout)
                               (swap! seen conj record)))
            ((:send! c) {:type :prompt :id "p1" :message "flood"})
            (is (= :done (deref done 60000 :timeout)))
            ;; The model callback finishing does not mean its flood has reached
            ;; the client: wait for the run's stream end before unblocking the
            ;; listener, so the queue definitely overflows while it is stalled.
            (is (support/wait-until
                 #(some (fn [r] (= :agent-settled (:type r))) ((:records c)))
                 60000)
                "the run's stream reached the client while the listener stalled")
            (deliver release :stop)
            (is (support/wait-until
                 #(some (fn [r] (= :stream-gap (:type r))) @seen)
                 10000)
                "the slow listener is told its stream has a hole")
            (finally
              (deliver release :stop)
              ((:close! c)))))))))

(deftest ^:slow a-server-dialog-uses-the-run-session-and-times-out
  (let [answer (promise)
        pending (promise)
        request {:kind :confirm :title "Continue?"}
        sent (atom nil)
        cancelled (atom nil)
        answered {:request! (fn [session req]
                              (is (= "s1" session))
                              (is (= (assoc request :source :extension)
                                     (dissoc req :id)))
                              (deliver answer {:confirmed true})
                              answer)}
        unanswered {:request! (fn [_session req]
                                (reset! sent req)
                                pending)
                    :respond! (fn [session record]
                                (is (= "s1" session))
                                (reset! cancelled record)
                                true)}]
    (binding [extensions/*agent-context* {:session (fn [] {:id "s1"})}]
      (is (true? (#'hub/ui-request! answered 1000 request))
          "a confirm reply is the scalar answer the ABI gives"))
    (binding [extensions/*agent-context* {:session (fn [] {:id "s1"})}]
      (is (false? (#'hub/ui-request! unanswered 10 request))
          "an unanswered dialog takes the ABI default")
      (is (= (:id @sent) (:id @cancelled))
          "the timed-out request is cleared from the registry by its id")
      (is (true? (get-in @cancelled [:answer :cancelled])))
      (is (nil? (get-in @cancelled [:answer :value]))))
    (binding [extensions/*agent-context* nil]
      (is (false? (#'hub/ui-request! unanswered 10 request))
          "outside a run there is no session to ask"))))

(deftest ^:slow a-blocking-command-does-not-block-another-client
  ;; Commands run on a per-connection worker. A `new-session` that waits for a
  ;; stalled run to settle must not hold the server thread that answers another
  ;; connection.
  (let [release (promise)]
    (with-server
      {:send-message (stalling release)}
      (fn [server]
        (let [a (protocol-client server)
              b (protocol-client server)]
          (try
            (create-session! a)
            (create-session! b)
            ((:send! a) {:type :prompt :id "pa" :message "stall"})
            (is (support/wait-until
                 #(some (fn [r] (= :turn-start (:type r))) ((:records a)))
                 10000))
            (let [moving (future ((:send! a) {:type :new-session :id "move"}))]
              (Thread/sleep 200)
              (let [answer (deref (future ((:send! b)
                                           {:type :get-state :id "b1"}))
                                  5000 ::timeout)]
                (is (map? answer)
                    "the other connection was served during the blocking move")
                (is (true? (:success answer))))
              (deliver release :stop)
              (is (not= ::timeout (deref moving 10000 ::timeout))
                  "the move completes once the run settles"))
            (finally
              ((:close! a))
              ((:close! b)))))))))

(deftest ^:slow a-server-caps-its-sessions
  (with-server
    {:args ["--max-sessions" "1"]}
    (fn [{:keys [conn!]}]
      (let [a (conn!)]
        (ready a)
        (let [b (conn! {:auth? false})]
          (is (support/wait-until #(seq ((:of-type b) :error)))
              "the second connection is refused at the cap")
          (is (str/includes? (str (:error (first ((:of-type b) :error)))) "session"))
          (is (support/wait-until (:closed? b) 5000)))
        ((:close! a))
        (is (some? (connect-when-accepted conn! 5000))
            "a closed connection frees its seat")))))

(deftest ^:slow an-idle-connection-is-reaped
  (with-server
    {:args ["--idle-timeout" "1"]}
    (fn [{:keys [conn!]}]
      (let [c (conn!)]
        (ready c)
        (is (support/wait-until (:closed? c) 8000)
            "the reaper closed a connection that stayed silent past the timeout")
        (is (some? (connect-when-accepted conn! 5000))
            "and the server still serves a new one")))))

(deftest the-listening-announcement-is-read-once-it-is-whole
  (is (nil? (listening-record "")))
  (is (nil? (listening-record "{:type :listening :port 4123")))
  (is (nil? (listening-record "{:type :ready :port 1}
{:type :listenin")))
  (is (= {:type :listening :port 4123 :token "t"}
         (listening-record
          "{:type :listening :port 4123 :token \"t\"}
{:type :rea"))))

(deftest ^:slow create-session-uses-the-cwd-encoded-directory
  ;; A created session lives under the cwd's encoded subdirectory of the
  ;; session root, so the resume hint names the id without --session-dir.
  (with-server
    (fn [server]
      (let [c (socket-client/connect!
               {:port (:port server) :token (:token server)
                :auth {:cwd (project-cwd)}})]
        (try
          (let [created ((:send! c) {:type :create-session :id "c1"})
                file (get-in created [:data :session-file])
                expected (str (fs/canonicalize
                               (session/session-dir-for-cwd
                                (str (support/sessions-dir))
                                (project-cwd))))]
            (is (true? (:success created)))
            (is (= expected (str (fs/canonicalize (fs/parent file))))
                "the file is in the cwd-encoded subdirectory, not the root"))
          (finally
            ((:close! c))))))))

(deftest ^:slow a-connection-brings-its-own-world
  (let [world (fn [name]
                (let [dir (fs/absolutize (str "target/test-server-worlds/" name))]
                  (fs/create-dirs dir)
                  (str dir)))]
    (with-server
      (fn [server]
        (let [dir-a (world "a")
              dir-b (world "b")
              a (socket-client/connect! {:port (:port server) :token (:token server)
                                         :auth {:cwd dir-a
                                                :create-opts {:thinking :high}}})
              b (socket-client/connect! {:port (:port server) :token (:token server)
                                         :auth {:cwd dir-b}})]
          (try
            ((:send! a) {:type :create-session :dir (str (support/sessions-dir))})
            ((:send! b) {:type :create-session :dir (str (support/sessions-dir))})
            ((:send! a) {:type :prompt :id "pa" :message "a"})
            ((:send! b) {:type :prompt :id "pb" :message "b"})
            (is (support/wait-until
                 #(some (fn [r] (= :agent-settled (:type r))) ((:records a)))
                 30000))
            (is (support/wait-until
                 #(some (fn [r] (= :agent-settled (:type r))) ((:records b)))
                 30000))
            (let [a-state ((:send! a) {:type :get-state :id "a1"})
                  b-state ((:send! b) {:type :get-state :id "b1"})]
              (is (= :high (get-in a-state [:data :thinking-level]))
                  "the connection's run override applies to its session")
              (is (= :off (get-in b-state [:data :thinking-level])))
              (is (= "deepseek-v4-flash" (get-in a-state [:data :model])))
              (is (= "deepseek-v4-flash" (get-in b-state [:data :model])))
              (is (= dir-a (get-in a-state [:data :cwd]))
                  "the connection's :cwd placed its session")
              (is (= dir-b (get-in b-state [:data :cwd])))
              (is (not= (get-in a-state [:data :file]) (get-in b-state [:data :file]))))
            (finally
              ((:close! a))
              ((:close! b)))))))))

(deftest ^:slow a-session-world-is-hub-derived-and-not-stored
  ;; The hub derives a session's config from its cwd settings; the session
  ;; header keeps explicit creation overrides only, never a full derived config.
  (let [dir (fs/absolutize "target/test-server-worlds/config")]
    (fs/create-dirs dir)
    (with-server
      (fn [server]
        (let [c (socket-client/connect!
                 {:port (:port server) :token (:token server)
                  :auth {:cwd (str dir)}})]
          (try
            (let [created ((:send! c) {:type :create-session
                                       :dir (str (support/sessions-dir))})
                  header (get-in ((:send! c) {:type :get-session :id "whole"})
                                 [:data :header])
                  state (get-in ((:send! c) {:type :get-state :id "state"})
                                [:data])]
              (is (true? (:success created)))
              (is (nil? (get-in header [:create-opts :config]))
                  "the derived config is not stamped into the header")
              (is (= :opencode-go (:provider state)))
              (is (= "deepseek-v4-flash" (:model state))
                  "the hub settings supply the session world")
              (is (= (str dir) (:cwd state))))
            (let [created ((:send! c) {:type :create-session :id "ov"
                                       :dir (str (support/sessions-dir))
                                       :create-opts {:thinking :high}})
                  header (get-in ((:send! c) {:type :get-session :id "ov-h"})
                                 [:data :header])]
              (is (true? (:success created)))
              (is (= {:thinking :high} (get-in header [:create-opts]))
                  "explicit creation overrides persist on the header"))
            (finally ((:close! c)))))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"config is retired"
             (socket-client/connect!
              {:port (:port server) :token (:token server)
               :auth {:cwd (str dir) :config {:model "client-model"}}}))
            "a connection's full loaded config is refused by name")))))

(deftest ^:slow a-session-world-follows-its-cwd-project-resources
  ;; The hub derives project skills/prompts from the session cwd: a session
  ;; created for a project sees that project's resources before any agent
  ;; exists, and another cwd sees its own world.
  (let [root (test-tmp/temp-dir! "server-world-")
        project-a (str (fs/path root "a"))
        project-b (str (fs/path root "b"))]
    (fs/create-dirs (fs/path project-a ".kmet" "prompts"))
    (fs/create-dirs (fs/path project-a ".kmet" "skills" "proj-skill"))
    (fs/create-dirs project-b)
    (spit (str (fs/path project-a ".kmet" "prompts" "proj-prompt.md"))
          "Project prompt $1.\n")
    (spit (str (fs/path project-a ".kmet" "skills" "proj-skill" "SKILL.md"))
          "---\nname: proj-skill\ndescription: A project skill.\n---\nProject body.\n")
    (with-server
      (fn [server]
        (let [connect! (fn [cwd]
                         (socket-client/connect!
                          {:port (:port server) :token (:token server)
                           :auth {:cwd cwd}}))
              a (connect! project-a)
              b (connect! project-b)]
          (try
            ((:send! a) {:type :create-session :dir (str (support/sessions-dir))})
            ((:send! b) {:type :create-session :dir (str (support/sessions-dir))})
            (let [a-rows (get-in ((:send! a) {:type :get-commands :id "ca"})
                                 [:data :commands])
                  b-rows (get-in ((:send! b) {:type :get-commands :id "cb"})
                                 [:data :commands])
                  a-res (get-in ((:send! a) {:type :get-resources :id "ra"})
                                [:data :available])
                  a-loaded (get-in ((:send! a) {:type :get-loaded-resources :id "la"})
                                   [:data])
                  reloaded ((:send! a) {:type :reload :id "reload-a"})]
              (is (some #(and (= "proj-prompt" (:name %))
                              (= :prompt (:source %)))
                        a-rows)
                  "the session cwd's prompt template is in the command catalog")
              (is (some #(and (= "skill:proj-skill" (:name %))
                              (= :skill (:source %)))
                        a-rows)
                  "the session cwd's skill is in the command catalog")
              (is (not-any? #(and (= "proj-prompt" (:name %))
                                  (= :prompt (:source %)))
                            b-rows)
                  "another session's cwd does not see this project's prompt")
              (is (some #(and (= :skill (:type %))
                              (= "proj-skill" (:name %)))
                        a-res)
                  "the resources catalog lists the project skill")
              (is (some #(= "proj-prompt" (:name %)) (:prompts a-loaded)))
              (is (some #(= "proj-skill" (:name %)) (:skills a-loaded)))
              (is (true? (:success reloaded)))
              (is (map? (get-in reloaded [:data :config]))
                  "the hub reload command answers the refreshed session config"))
            (finally
              ((:close! a))
              ((:close! b)))))))))

(deftest ^:slow client-supplied-config-and-presets-are-refused
  ;; The hub owns policy/config: a socket connection can send run overrides
  ;; (--model etc.) but not a config override map or preset names.
  (let [dir (test-tmp/temp-dir! "server-trust-")]
    (with-server
      (fn [server]
        (doseq [opts [{:config {:theme :dark}} {:presets [:bundle/gated]}]]
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo #"cannot supply :config or :presets"
               (socket-client/connect!
                {:port (:port server) :token (:token server)
                 :auth {:cwd dir :create-opts opts}}))))
        (let [c (socket-client/connect!
                 {:port (:port server) :token (:token server)
                  :auth {:cwd dir}})]
          (try
            (doseq [opts [{:config {:theme :dark}} {:presets [:bundle/gated]}]]
              (let [response ((:send! c) {:type :create-session
                                          :dir (str (support/sessions-dir))
                                          :create-opts opts})]
                (is (false? (:success response)))
                (is (str/includes? (:error response) "cannot supply :config or :presets"))))
            (finally ((:close! c)))))))))

(deftest ^:slow a-socket-connection-is-confined-to-the-hub-root-and-allowed-roots
  ;; The trust boundary for client-supplied auth and command fields: the hub
  ;; owns the session root, policy keys and allowed roots; every session-file
  ;; command and session cwd stays inside them.
  (let [outside (test-tmp/temp-dir! "server-outside-")
        outside-file (str (fs/path outside "outside.ednl"))
        _ (spit outside-file "{}")
        remote-outside "/nonexistent-outside-kmet/x.ednl"]
    (with-server
      (fn [server]
        (let [opts {:port (:port server) :token (:token server)}]
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo #"session-dir"
               (socket-client/connect!
                (assoc opts :auth {:cwd (project-cwd)
                                   :session-dir "/tmp/other"}))))
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo #"session-dir"
               (socket-client/connect!
                (assoc opts :auth {:cwd (project-cwd)
                                   :create-opts {:session-dir "/tmp/other"}}))))
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo #"creation option"
               (socket-client/connect!
                (assoc opts :auth {:cwd (project-cwd)
                                   :create-opts {:not-a-run-override 1}}))))
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo #"allowed roots"
               (socket-client/connect!
                (assoc opts :auth {:cwd "/"}))))
          (let [c (socket-client/connect!
                   (assoc opts :auth {:cwd (project-cwd)}))
                call (fn [command]
                       ((:send! c) (assoc command :id (str "t-" (random-uuid)))))]
            (try
              (is (true? (:success (call {:type :create-session
                                          :dir (str (support/sessions-dir))
                                          :cwd (project-cwd)}))))
              (doseq [[label command needle]
                      [["create :dir" {:type :create-session :dir outside
                                       :cwd (project-cwd)}
                        "hub session root"]
                       ["create :cwd" {:type :create-session
                                       :cwd "/"}
                        "allowed roots"]
                       ["create-opts :session-dir"
                        {:type :create-session
                         :create-opts {:session-dir outside}}
                        "session-dir"]
                       ["load-session" {:type :load-session :path outside-file}
                        "hub session root"]
                       ["resolve base-dir"
                        {:type :resolve-session :base-dir outside :path "abc"}
                        "hub session root"]
                       ["resolve path"
                        {:type :resolve-session :path remote-outside}
                        "hub session root"]
                       ["list-sessions dir"
                        {:type :list-sessions :dir outside}
                        "hub session root"]
                       ["import-session"
                        {:type :import-session :path remote-outside}
                        "allowed roots"]
                       ["plan-session-import"
                        {:type :plan-session-import :path remote-outside}
                        "allowed roots"]
                       ["fork-from"
                        {:type :fork-from :path remote-outside}
                        "allowed roots"]
                       ["folder-completions"
                        {:type :folder-completions :prefix "/"}
                        "allowed roots"]
                       ["export-session"
                        {:type :export-session :format :html
                         :path "/nonexistent-outside-kmet/out.html"}
                        "allowed roots"]
                       ["new-session cwd" {:type :new-session :cwd "/"}
                        "allowed roots"]
                       ["set-config session-dir"
                        {:type :set-config :config {:session-dir "/tmp/x"}}
                        "hub-owned config"]
                       ["set-config permissions"
                        {:type :set-config
                         :config {:permissions {:policy :allow-all}}}
                        "hub-owned config"]]]
                (let [response (call command)]
                  (is (false? (:success response))
                      (str label " is refused"))
                  (is (str/includes? (str (:error response)) needle)
                      (str label " names why: " (:error response)))))
              (let [before (count ((:records c)))]
                (is (true? (:success
                            (call {:type :execute-extension-command
                                   :message "/export /nonexistent-outside-kmet/out.html"
                                   :frontend :interactive}))))
                (is (support/wait-until
                     #(some (fn [r]
                              (and (= :ui-request (:type r))
                                   (= :chat-info (:method r))
                                   (str/includes? (str (:content r)) "allowed roots")))
                            (drop before ((:records c))))
                     5000)
                    "/export applies the same allowed-roots policy as export-session"))
              (finally ((:close! c))))))))))

(deftest ^:slow a-remote-resume-selector-edits-the-server-log
  ;; The resume selector lists the server's sessions; rename and delete must
  ;; write the server's log, not a client-side file.
  (with-server
    (fn [server]
      (let [c (socket-client/connect!
               {:port (:port server) :token (:token server)
                :auth {:cwd (project-cwd)}})
            c2 (socket-client/connect!
                {:port (:port server) :token (:token server)
                 :auth {:cwd (project-cwd)}})
            created ((:send! c) {:type :create-session
                                 :dir (str (support/sessions-dir))})
            sid (get-in created [:data :session-id])
            path (get-in created [:data :session-file])]
        (try
          ((:send! c2) {:type :attach :id "a2" :session sid :since 0})
          ((:send! c) {:type :prompt :id "p1" :message "persist"})
          (is (support/wait-until
               #(some (fn [r] (= :agent-settled (:type r))) ((:records c)))
               30000))
          (let [renamed ((:send! c) {:type :rename-session :id "r1"
                                     :path path :name "Remote name"})
                listed ((:send! c) {:type :list-sessions :id "l1"
                                    :dir (str (support/sessions-dir))})]
            (is (true? (:success renamed)))
            (is (= "Remote name"
                   (:name (some #(when (= path (:path %)) %)
                                (get-in listed [:data :sessions])))))
            (is (support/wait-until
                 #(some (fn [r] (and (= :session-info-changed (:type r))
                                     (= "Remote name" (:name r))))
                        ((:records c2)))
                 5000)
                "another attached client learns the new name"))
          (let [refused ((:send! c) {:type :delete-session :id "d1"
                                     :path path})]
            (is (false? (get-in refused [:data :ok]))
                "an attached session is protected from deletion"))
          (let [stored (session/create-session
                        (str (fs/path (support/sessions-dir) "stored"))
                        {:cwd (project-cwd)})
                _ (session/append-entry stored
                                        {:role :assistant
                                         :content "stored"})
                stored-path (:file stored)
                deleted ((:send! c) {:type :delete-session :id "d2"
                                     :path stored-path})]
            (is (true? (get-in deleted [:data :ok]))
                "a stored session is deleted")
            (is (not (fs/exists? stored-path))))
          (finally
            ((:close! c))
            ((:close! c2))))))))

(deftest ^:slow a-remote-session-admin-refuses-outside-paths
  ;; An authenticated client may not turn the admin commands into arbitrary
  ;; filesystem writes/deletes outside the server's session root.
  (let [outside (session/create-session
                 (test-tmp/temp-dir! "outside-session-")
                 {:cwd (project-cwd)})
        _ (session/append-entry outside {:role :assistant :content "outside"})
        path (:file outside)]
    (with-server
      (fn [server]
        (let [c (socket-client/connect!
                 {:port (:port server) :token (:token server)
                  :auth {:cwd (project-cwd)}})]
          (try
            (let [renamed ((:send! c) {:type :rename-session :id "r1"
                                       :path path :name "outside"})
                  deleted ((:send! c) {:type :delete-session :id "d1"
                                       :path path})]
              (is (false? (:success renamed)))
              (is (false? (:success deleted)))
              (is (fs/exists? path))
              (is (nil? (session/get-session-name
                         (session/load-session path)))))
            (finally ((:close! c)))))))))

(deftest ^:slow a-remote-export-runs-on-the-server
  ;; /export must use the server's live agent (system prompt and tools), not
  ;; reserialize a client-side transcript snapshot.
  (let [path (str (fs/absolutize "target/test-server-export.html"))]
    (with-server
      (fn [server]
        (let [c (socket-client/connect!
                 {:port (:port server) :token (:token server)
                  :auth {:cwd (project-cwd)}})]
          (try
            ((:send! c) {:type :create-session
                         :dir (str (support/sessions-dir))})
            ((:send! c) {:type :prompt :id "p1" :message "export me"})
            (is (support/wait-until
                 #(some (fn [r] (= :agent-settled (:type r)))
                        ((:records c)))
                 30000))
            (let [exported ((:send! c) {:type :export-session :id "e1"
                                        :format :html :path path})]
              (is (true? (:success exported)))
              (is (= path (get-in exported [:data :path])))
              (is (fs/exists? path))
              (is (str/includes? (slurp path) "export me")))
            (finally
              ((:close! c))
              (fs/delete-if-exists path))))))))

(deftest ^:slow a-remote-session-path-preflight-runs-on-the-hub
  (let [project (test-tmp/temp-dir! "server-path-project-")
        gone (str (fs/path project "gone-project"))
        alpha (str (fs/create-dirs (fs/path project "alpha")))]
    (try
      (with-server
        (fn [server]
          (let [c (socket-client/connect!
                   {:port (:port server) :token (:token server)
                    :auth {:cwd project}})]
            (try
              (let [dir (str (support/sessions-dir))
                    created ((:send! c) {:type :create-session :id "c1"
                                         :dir dir :cwd project})
                    stored (session/create-session
                            (str (fs/path dir "stored")) {:cwd gone})
                    _ (session/append-entry stored
                                            {:role :assistant :content "gone"})
                    stored-path (:file stored)
                    header ((:send! c) {:type :read-session-header :id "h1"
                                        :path stored-path :base-dir dir})
                    completions ((:send! c) {:type :folder-completions :id "fc"
                                             :prefix "al"})
                    plan ((:send! c) {:type :plan-session-import :id "p1"
                                      :path stored-path})
                    forked ((:send! c) {:type :fork-from :id "f1"
                                        :path stored-path})
                    live-response ((:send! c) {:type :get-session :id "g1"})
                    live (get-in live-response [:data :session])
                    live-header (get-in live-response [:data :header])
                    moved ((:send! c) {:type :new-session :id "n1" :cwd "alpha"})]
                (is (true? (:success created)))
                (is (true? (:success header)))
                (is (= gone (get-in header [:data :missing-cwd]))
                    "missing-cwd is checked on the hub")
                (is (= [{:value "alpha/" :label "alpha/"}]
                       (get-in completions [:data :items]))
                    "folder completions list hub directories")
                (is (true? (:success plan)))
                (is (= stored-path (get-in plan [:data :plan :source])))
                (is (= gone (get-in plan [:data :plan :missing-cwd]))
                    "the import plan carries the hub's missing-cwd answer")
                (is (true? (:success forked)))
                (is (not= (:id stored) (:id live)) "fork creates and switches to a new session")
                (is (fs/exists? stored-path) "the original stays on disk")
                (is (= project (:cwd live-header))
                    "the fork records the hub's current runtime cwd")
                (is (true? (:success moved)))
                (is (= (str (fs/canonicalize alpha))
                       (str (fs/canonicalize (get-in moved [:data :value :session :cwd]))))
                    "a relative /new folder resolves against the connection cwd on the hub"))
              (finally ((:close! c)))))))
      (finally (fs/delete-tree project)))))

(deftest ^:slow a-remote-client-reads-project-environment-and-edit-preview-on-the-hub
  ;; The renderer/footer environment reads (repo root, git branch, edit-diff
  ;; preview) come from the hub filesystem: an attached client sees the
  ;; session cwd's README/.git state and previews the hub file, while a path
  ;; outside the allowed roots is refused.
  (let [dir (str (fs/absolutize
                  (fs/create-temp-dir {:dir (fs/create-dirs "target")
                                       :prefix "server-env-"})))]
    (try
      (fs/create-dirs (fs/path dir ".git"))
      (spit (str (fs/path dir ".git" "HEAD")) "ref: refs/heads/hub-branch\n")
      (spit (str (fs/path dir "README.md")) "# Docs\n")
      (spit (str (fs/path dir "AGENTS.md")) "# Rules\n")
      (spit (str (fs/path dir "note.txt")) "hello world\n")
      (with-server
        (fn [server]
          (let [c (socket-client/connect!
                   {:port (:port server) :token (:token server)
                    :auth {:cwd dir}})]
            (try
              (let [created ((:send! c) {:type :create-session :id "cs"
                                         :dir (str (support/sessions-dir))
                                         :cwd dir})]
                (is (true? (:success created)))
                (let [state (get-in ((:send! c) {:type :get-state :id "gs"})
                                    [:data])]
                  (is (= (str (fs/absolutize dir)) (:repo-root state))
                      "the hub answers the README package root")
                  (is (= "hub-branch" (:git-branch state))
                      "the hub answers the checked-out branch"))
                (let [loaded (get-in ((:send! c)
                                      {:type :get-loaded-resources :id "lr"})
                                     [:data])]
                  (is (some #(= (str (fs/path dir "AGENTS.md")) %)
                            (:context-files loaded))
                      "idle session loaded resources include hub context files"))
                (let [preview (get-in ((:send! c) {:type :edit-preview :id "ep"
                                                   :path "note.txt" :cwd dir
                                                   :edits [{:old-text "hello"
                                                            :new-text "hi"}]})
                                      [:data])]
                  (is (true? (:success? preview))
                      "the edit preview is computed on the hub")
                  (is (str/includes? (str (:diff preview)) "hi world")
                      "the preview carries the hub file's diff"))
                (let [refused ((:send! c) {:type :edit-preview :id "ep2"
                                           :path "/etc/passwd" :cwd dir
                                           :edits []})]
                  (is (false? (:success refused)))
                  (is (str/includes? (str (:error refused)) "allowed roots")
                      "an outside path is refused by the trust boundary")))
              (finally ((:close! c)))))))
      (finally (fs/delete-tree dir)))))

(deftest ^:slow reload-reloads-settings-and-refreshes-attached-clients
  ;; /reload is a hub command: it re-derives every session's world from the
  ;; current settings, refreshes attached clients, and reports whether a
  ;; provider removal left rows pending (a restart is required for those).
  (with-server
    (fn [server]
      (let [a (protocol-client server)
            b (protocol-client server)]
        (try
          (let [created (create-session! a)
                sid (get-in created [:data :session-id])
                _ ((:send! b) {:type :attach :id "b1" :session sid :since 0})
                settings (support/settings)
                reloaded (with-redefs [cfg/load-config
                                       (fn [& _] (assoc settings :theme "light"))]
                           ((:send! a) {:type :reload :id "r1"}))]
            (is (true? (:success reloaded)))
            (is (false? (get-in reloaded [:data :restart-required]))
                "a clean reload has no pending rows")
            (is (nil? (get-in reloaded [:data :pending])))
            (is (= "light" (get-in reloaded [:data :config :theme]))
                "reload re-derives the session config from the current settings")
            (is (support/wait-until
                 #(some (fn [r] (and (= :session-start (:type r))
                                     (= :reload (:reason r))))
                        ((:records b)))
                 5000)
                "attached clients are refreshed with a session-start record"))
          (finally
            ((:close! a))
            ((:close! b))))))))

(deftest ^:slow two-remote-clients-share-a-session-across-a-move
  ;; Two TUI-shaped clients create/attach one session, see the same stream,
  ;; and survive a move: the non-initiating client learns the new id from the
  ;; reset gap and can address the moved session again.
  (with-server
    (fn [server]
      (let [connect! (fn []
                       (socket-client/connect!
                        {:port (:port server) :token (:token server)}))
            a (connect!)
            b (connect!)]
        (try
          (let [created ((:send! a) {:type :create-session
                                     :dir (str (support/sessions-dir))})
                sid (get-in created [:data :session-id])
                attached ((:send! b) {:type :attach :id "a1"
                                      :session sid :since 0})]
            (is (true? (:success attached)))
            ((:send! a) {:type :prompt :id "p1" :message "shared"})
            (doseq [c [a b]]
              (is (support/wait-until
                   #(some (fn [r] (= :agent-settled (:type r)))
                          ((:records c)))
                   30000)))
            (let [moved ((:send! a) {:type :new-session :id "n1"})
                  new-id (get-in moved [:data :value :session :id])]
              (is (string? new-id))
              (is (not= sid new-id))
              (is (support/wait-until #(= new-id ((:session b))) 5000)
                  "the non-initiating client adopts the new id from the gap")
              (is (= new-id ((:session a))))
              (is (some (fn [r] (and (= :stream-gap (:type r))
                                     (:reset? r)
                                     (= new-id (:session r))))
                        ((:records b))))
              (is (not-any? (fn [r] (and (:session r)
                                         (not= new-id (:session r))))
                            ((:records b)))
                  "the moved client's ring holds no previous-session records")
              (let [state ((:send! b) {:type :get-state :id "s2"})]
                (is (true? (:success state)))
                (is (= new-id (get-in state [:data :id]))))
              ((:send! b) {:type :prompt :id "p2" :message "after move"})
              (doseq [c [a b]]
                (is (support/wait-until
                     #(some (fn [r] (and (= :message-start (:type r))
                                         (= new-id (:session r))))
                            ((:records c)))
                     30000)
                    "both clients receive the moved session's stream"))))
          (finally
            ((:close! a))
            ((:close! b))))))))

(deftest ^:slow a-client-originated-dialog-defaults-to-initiator
  ;; A client-originated dialog defaults to initiator-only delivery: only the
  ;; requesting connection receives, replays and answers it.
  (with-server
    (fn [server]
      (let [c (protocol-client server)
            d (protocol-client server)]
        (try
          (let [sid (get-in (create-session! c) [:data :session-id])
                pending (future ((:send! c) {:type :dialog :id "q1"
                                             :request {:kind :input
                                                       :title "Name?"}}))]
            (is (wait-for-interaction c :input)
                "the requester sees the pending dialog on the stream")
            (is (true? (:success ((:send! d) {:type :attach :id "late"
                                              :session sid :since 0}))))
            (let [req (interaction-request c :input)]
              (is (string? (:id req)))
              (is (false? (get-in ((:send! d) {:type :respond :id (:id req)
                                               :value "Ada"})
                                  [:data :answered]))
                  "another connection cannot answer an initiator dialog")
              (is (true? (get-in ((:send! c) {:type :respond :id (:id req)
                                              :value "Ada"})
                                 [:data :answered])))
              (let [response (deref pending 5000 ::timeout)]
                (is (= :response (:type response)))
                (is (= "Ada" (get-in response [:data :value])))
                (is (= (:id req) (get-in response [:data :request-id]))))
              (is (wait-for-resolution c (:id req) :answered)
                  "the requester sees the resolution")
              (is (not-any? (interaction-traffic? :input) ((:records d)))
                  "another attached client never sees the initiator dialog or resolution")))
          (finally
            ((:close! c))
            ((:close! d))))))))

(deftest ^:slow a-session-scoped-client-dialog-broadcasts-to-subscribers
  ;; Explicit :scope :session overrides the initiator default: a late
  ;; subscriber sees the pending dialog, the first :respond wins, and the
  ;; resolution is broadcast.
  (with-server
    (fn [server]
      (let [c (protocol-client server)
            d (protocol-client server)]
        (try
          (let [sid (get-in (create-session! c) [:data :session-id])
                pending (future ((:send! c) {:type :dialog :id "q1"
                                             :request {:kind :input
                                                       :title "Name?"
                                                       :scope :session}}))]
            (is (wait-for-interaction c :input)
                "the requester sees the pending dialog on the stream")
            (is (true? (:success ((:send! d) {:type :attach :id "late"
                                              :session sid :since 0})))
                "a late subscriber attaches while the dialog is pending")
            (is (wait-for-interaction d :input)
                "a late subscriber receives the pending dialog")
            (let [req (interaction-request d :input)]
              (is (string? (:id req)))
              (is (true? (get-in ((:send! d) {:type :respond :id (:id req)
                                              :value "Ada"})
                                 [:data :answered])))
              (let [response (deref pending 5000 ::timeout)]
                (is (= :response (:type response)))
                (is (= "Ada" (get-in response [:data :value])))
                (is (= (:id req) (get-in response [:data :request-id]))))
              (doseq [conn [c d]]
                (is (wait-for-resolution conn (:id req) :answered)
                    "every attached client sees the resolution"))))
          (finally
            ((:close! c))
            ((:close! d))))))))

(deftest ^:slow a-client-originated-request-times-out-and-dismisses
  (with-server
    (fn [server]
      (let [c (protocol-client server)
            d (protocol-client server)]
        (try
          (let [sid (get-in (create-session! c) [:data :session-id])]
            ((:send! d) {:type :attach :id "d1" :session sid :since 0})
            (with-redefs [app-client/ui-request-timeout-ms 40]
              (let [pending (future ((:send! c)
                                     {:type :dialog :id "q2"
                                      :request {:kind :confirm
                                                :title "Sure?"}}))
                    response (deref pending 5000 ::timeout)]
                (is (= :response (:type response)))
                (is (false? (get-in response [:data :value]))
                    "a confirm timeout takes the dialog default")
                (is (wait-for-interaction c :confirm))
                (let [req (interaction-request c :confirm)]
                  (is (some? req))
                  (is (wait-for-resolution c (:id req) :timeout)
                      "the requester sees the timeout dismissal")
                  (is (not-any? (interaction-traffic? :confirm)
                                ((:records d)))
                      "another client never sees the initiator dialog")))))
          (finally
            ((:close! c))
            ((:close! d))))))))

(deftest ^:slow a-client-originated-request-cancellation-reaches-every-client
  (with-server
    (fn [server]
      (let [c (protocol-client server)
            d (protocol-client server)]
        (try
          (let [sid (get-in (create-session! c) [:data :session-id])
                _ ((:send! d) {:type :attach :id "d1" :session sid :since 0})
                pending (future ((:send! c) {:type :dialog :id "q4"
                                             :request {:kind :confirm
                                                       :title "Cancel me?"
                                                       :scope :session}}))]
            (is (wait-for-interaction d :confirm))
            (let [req (interaction-request d :confirm)]
              (is (true? (get-in ((:send! d) {:type :respond
                                              :id (:id req)
                                              :cancelled true
                                              :value nil})
                                 [:data :answered])))
              (let [response (deref pending 5000 ::timeout)]
                (is (= :response (:type response)))
                (is (false? (get-in response [:data :value]))
                    "cancelling a confirm request takes the dialog default")
                (is (= (:id req) (get-in response [:data :request-id]))))
              (doseq [conn [c d]]
                (is (wait-for-resolution conn (:id req) :cancelled)
                    "every attached client sees the cancellation"))))
          (finally
            ((:close! c))
            ((:close! d))))))))

(deftest ^:slow a-detaching-requester-dismisses-its-pending-request
  (with-server
    (fn [server]
      (let [c (protocol-client server)
            d (protocol-client server)]
        (try
          (let [sid (get-in (create-session! c) [:data :session-id])]
            ((:send! d) {:type :attach :id "d1" :session sid :since 0})
            (let [pending (future ((:send! c) {:type :dialog :id "q3"
                                               :request {:kind :input
                                                         :title "Name?"}}))]
              (is (wait-for-interaction c :input))
              (is (true? (:success ((:send! c) {:type :detach :id "detach-q"}))))
              (is (= :response (:type (deref pending 5000 ::timeout)))
                  "detaching the requester releases the pending dialog")
              (is (not-any? (interaction-traffic? :input) ((:records d)))
                  "another subscriber never sees the private request")))
          (finally
            ((:close! c))
            ((:close! d))))))))

(deftest ^:slow session-state-mutations-reach-other-clients
  ;; Client A mutates session settings/state; client B receives a
  ;; :session-state-changed event and its get-state/get-active-tools/get-session
  ;; views converge on the new values.
  (with-server
    (fn [server]
      (let [a (protocol-client server)
            b (protocol-client server)]
        (try
          (let [sid (get-in (create-session! a) [:data :session-id])
                _ ((:send! b) {:type :attach :id "b1" :session sid :since 0})]
            ((:send! a) {:type :prompt :id "p1" :message "hello"})
            (is (wait-for-type a :agent-settled 30000))
            (let [seen (fn [field]
                         (count (filter #(and (= :session-state-changed (:type %))
                                              (= field (:field %)))
                                        ((:records b)))))
                  mutate! (fn [command field]
                            (let [before (seen field)
                                  response ((:send! a) command)]
                              (is (true? (:success response))
                                  (str (:type command) " succeeds"))
                              (is (support/wait-until
                                   #(> (seen field) before)
                                   5000)
                                  (str "client B sees the state-change field "
                                       (name field)))))
                  state #(get-in ((:send! b) {:type :get-state :id "state"})
                                 [:data])]
              (mutate! {:type :set-scoped-models :models ["test/m1"]}
                       :scoped-models)
              (is (= ["test/m1"] (:scoped-models (state))))
              (mutate! {:type :set-run-options
                        :options {:max-retries 4}}
                       :run-options)
              (is (= 4 (get-in (state) [:run-options :max-retries])))
              (mutate! {:type :set-auto-compact :enabled true} :auto-compact)
              (is (true? (get-in (state) [:run-options :auto-compact])))
              (mutate! {:type :set-steering-mode :mode :one-at-a-time}
                       :steering-mode)
              (is (= :one-at-a-time
                     (get-in (state) [:run-options :steering-mode])))
              (mutate! {:type :set-follow-up-mode :mode :one-at-a-time}
                       :follow-up-mode)
              (is (= :one-at-a-time
                     (get-in (state) [:run-options :follow-up-mode])))
              (mutate! {:type :set-block-images :blocked? true} :block-images)
              (is (true? (get-in (state) [:run-options :block-images])))
              (mutate! {:type :set-http-idle-timeout :ms 1234}
                       :http-idle-timeout)
              (is (= 1234 (get-in (state) [:run-options :http-idle-timeout-ms])))
              (mutate! {:type :set-http-total-timeout :ms 5678}
                       :http-total-timeout)
              (is (= 5678 (get-in (state) [:run-options :http-total-timeout-ms])))
              (mutate! {:type :set-config :config {:theme "light"}} :config)
              (is (= "light" (get-in (state) [:config :theme])))
              (mutate! {:type :set-active-tools :names ["read"]} :active-tools)
              (is (= ["read"]
                     (mapv :name (get-in ((:send! b) {:type :get-active-tools
                                                      :id "at"})
                                         [:data]))))
              (let [entries (get-in ((:send! b) {:type :get-entries :id "e0"})
                                    [:data :entries])
                    entry-id (:id (first entries))]
                (mutate! {:type :set-entry-label :entry-id entry-id
                          :label "checkpoint"}
                         :session)
                (is (some #(and (= :label (:role %))
                                (= entry-id (:target-id %))
                                (= "checkpoint" (:label %)))
                          (get-in ((:send! b) {:type :get-entries :id "e1"})
                                  [:data :entries]))
                    "client B's session view carries the label"))
              (let [before (count (get-in ((:send! b) {:type :get-session :id "s0"})
                                          [:data :entries]))]
                (mutate! {:type :add-bash-result :shell-command "ls"
                          :result {:output "x" :exit-code 0}
                          :exclude-from-context true}
                         :session)
                (is (> (count (get-in ((:send! b)
                                       {:type :get-session :id "s1"})
                                      [:data :entries]))
                       before)
                    "client B's session view refetches the bash result"))))
          (finally
            ((:close! a))
            ((:close! b))))))))

(deftest ^:slow hub-settings-writes-and-model-catalog-come-from-the-hub
  ;; A client persists settings through the hub settings file, its live
  ;; session config updates and reaches other clients as a config state change;
  ;; hub-owned setting paths are refused. The model catalog is the hub's
  ;; available catalog, with scoped ids resolved through the hub catalog.
  (let [saved (atom [])
        applied-transport (atom nil)
        model (models/map->Model {:provider :test-provider :id "m1"
                                  :reasoning true :context-window 4096})]
    (with-redefs [models/get-available (fn [] [model])
                  models/get-model (fn [provider id]
                                     (when (and (= provider :test-provider)
                                                (= id "m1"))
                                       model))
                  cfg/save-setting! (fn [path value]
                                      (swap! saved conj [path value]))
                  http/set-transport! (fn [mode] (reset! applied-transport mode))]
      (with-server
        (fn [server]
          (let [a (protocol-client server)
                b (protocol-client server)]
            (try
              (let [sid (get-in (create-session! a) [:data :session-id])]
                ((:send! b) {:type :attach :id "b1" :session sid :since 0})
                ((:send! a) {:type :prompt :id "p1" :message "hello"})
                (is (wait-for-type a :agent-settled 30000))
                (let [models-res (get-in ((:send! a)
                                          {:type :get-models :id "gm"
                                           :ids ["test-provider/m1"]})
                                         [:data])]
                  (is (some (fn [m] (and (= :test-provider (:provider m))
                                         (= "m1" (:id m))))
                            (:available models-res))
                      "get-models returns the hub available catalog")
                  (is (= 1 (count (:resolved models-res)))
                      "get-models resolves the requested ids on the hub"))
                (let [before (count (filter (fn [r]
                                              (and (= :session-state-changed (:type r))
                                                   (= :config (:field r))))
                                            ((:records b))))
                      response ((:send! a) {:type :save-setting :id "ss"
                                            :path [:thinking] :value :high})]
                  (is (true? (:success response)))
                  (is (= [[:thinking] :high] (last @saved))
                      "the hub settings writer persisted the value")
                  (is (support/wait-until
                       #(> (count (filter (fn [r]
                                            (and (= :session-state-changed (:type r))
                                                 (= :config (:field r))))
                                          ((:records b))))
                           before)
                       5000)
                      "other clients see the config state change")
                  (let [state (get-in ((:send! b) {:type :get-state :id "st"})
                                      [:data])]
                    (is (= :high (get-in state [:config :thinking]))
                        "the live session config carries the saved value")))
                (is (true? (:success ((:send! a) {:type :save-setting :id "ht"
                                                  :path [:http-transport]
                                                  :value :curl}))))
                (is (= :curl @applied-transport)
                    "saving the HTTP transport applies it on the hub")
                (let [refused ((:send! a) {:type :save-setting :id "bad"
                                           :path [:permissions]
                                           :value {:policy :allow-all}})]
                  (is (false? (:success refused)))
                  (is (str/includes? (str (:error refused)) "cannot set")
                      "a hub-owned setting path is refused")))
              (finally
                ((:close! a))
                ((:close! b))))))))))

(deftest ^:slow resource-selection-changes-reach-affected-sessions
  ;; A resource selection write refreshes every session it affects and
  ;; publishes :resources-change to their subscribers.
  (let [agent-dir (test-tmp/temp-dir! "resource-sessions-")]
    (with-server
      {:args ["--agent-dir" agent-dir]}
      (fn [server]
        (let [a (protocol-client server)
              b (protocol-client server)]
          (try
            (let [sid-a (get-in (create-session! a) [:data :session-id])
                  sid-b (get-in (create-session! b) [:data :session-id])]
              (is (not= sid-a sid-b))
              (is (true? (:success
                          ((:send! a) {:type :set-resource :kind :tool
                                       :name "read" :scope :global
                                       :value false}))))
              (is (support/wait-until
                   #(some (fn [r] (and (= :resources-change (:type r))
                                       (= [:tool] (:types r))))
                          ((:records b)))
                   5000)
                  "another session's attached client gets :resources-change"))
            (finally
              ((:close! a))
              ((:close! b)))))))))

(deftest ^:slow hub-resource-views-carry-stored-state-paths-and-extensions
  ;; /config and the loaded-resources panel read the hub's stored selection,
  ;; settings paths, eval-verb catalog and loaded extensions as EDN, so an
  ;; attached client reads no local settings file or registry.
  (let [agent-dir (test-tmp/temp-dir! "resource-views-")]
    (with-server
      {:args ["--agent-dir" agent-dir]}
      (fn [server]
        (let [c (protocol-client server)]
          (try
            (create-session! c)
            (let [resources (get-in ((:send! c) {:type :get-resources :id "r0"})
                                    [:data])
                  loaded (get-in ((:send! c) {:type :get-loaded-resources :id "l0"})
                                 [:data])]
              (is (contains? (:stored resources) :global)
                  "the stored global selection crosses the protocol")
              (is (contains? (:stored resources) :project)
                  "the stored project selection crosses the protocol")
              (is (string? (get-in resources [:paths :global]))
                  "the hub's global settings path is answered")
              (is (string? (get-in resources [:paths :project]))
                  "the hub's project settings path is answered")
              (is (vector? (:extensions loaded))
                  "loaded extensions are projected as EDN data")
              (is (vector? (:context-files loaded))))
            (let [written ((:send! c) {:type :set-resource :id "sr"
                                       :kind :tool :name "read"
                                       :scope :global :value false})]
              (is (true? (:success written)))
              (is (= [:tool] (get-in written [:data :changed]))
                  "the write reports the affected resource kind"))
            (finally ((:close! c)))))))))

(deftest ^:slow hub-command-catalog-filters-frontends-and-runs-hub-builtins
  ;; The hub catalog carries builtins and extension commands with front-end
  ;; filtering; a remote slash command executes on the hub, and /units renders
  ;; the hub process root rather than the client's.
  (let [web-cmd "server-web-only-cmd"
        hub-cmd "server-hub-cmd"]
    (try
      (with-server
        (fn [server]
          (let [c (protocol-client server)]
            (try
              (commands/register-command!
               {:name web-cmd :description "web only" :frontend :web
                :extension-handler (fn [_ _] :ok)}
               [:app :extensions web-cmd])
              (commands/register-command!
               {:name hub-cmd :description "hub"
                :extension-handler (fn [_ _] :ok)}
               [:app :extensions hub-cmd])
              (let [sid (get-in (create-session! c) [:data :session-id])
                    _ ((:send! c) {:type :attach :id "a" :session sid
                                   :since 0})
                    interactive (get-in ((:send! c)
                                         {:type :get-commands :id "g1"
                                          :frontend :interactive})
                                        [:data :commands])
                    web (get-in ((:send! c)
                                 {:type :get-commands :id "g2"
                                  :frontend :web})
                                [:data :commands])]
                (is (some #(and (= "units" (:name %))
                                (= :builtin (:source %)))
                          interactive)
                    "the hub catalog carries the portable hub builtins")
                (is (some #(and (= "reload" (:name %))
                                (= :builtin (:source %)))
                          interactive)
                    "the hub catalog carries /reload")
                (is (not-any? #(= web-cmd (:name %)) interactive)
                    "another front end's command is filtered out")
                (is (some #(= web-cmd (:name %)) web))
                (is (true? (get-in ((:send! c)
                                    {:type :extension-command? :id "q1"
                                     :message "/units"
                                     :frontend :interactive})
                                   [:data :extension-command?])))
                (is (false? (get-in ((:send! c)
                                     {:type :extension-command? :id "q2"
                                      :message (str "/" web-cmd)
                                      :frontend :interactive})
                                    [:data :extension-command?])))
                (is (true? (get-in ((:send! c)
                                    {:type :extension-command? :id "q3"
                                     :message (str "/" web-cmd)
                                     :frontend :web})
                                   [:data :extension-command?])))
                (is (true? (:success ((:send! c)
                                      {:type :execute-extension-command
                                       :id "x1" :message "/units"
                                       :frontend :interactive}))))
                (is (support/wait-until
                     #(some (fn [r]
                              (and (= :ui-request (:type r))
                                   (= :chat-info (:method r))
                                   (str/includes? (str (:content r)) "[:app]")))
                            ((:records c)))
                     5000)
                    "/units renders the hub process tree")
                (is (true? (:success ((:send! c)
                                      {:type :execute-extension-command
                                       :id "x2" :message (str "/" hub-cmd)
                                       :frontend :interactive})))
                    "a typed extension command runs through the hub executor")
                (is (true? (:success ((:send! c)
                                      {:type :execute-extension-command
                                       :id "x3" :message "/reload"
                                       :frontend :interactive})))
                    "/reload runs through the hub executor"))
              (finally
                (commands/unregister-command! web-cmd
                                              [:app :extensions web-cmd])
                (commands/unregister-command! hub-cmd
                                              [:app :extensions hub-cmd])
                ((:close! c)))))))
      (finally
        (commands/unregister-command! web-cmd [:app :extensions web-cmd])
        (commands/unregister-command! hub-cmd [:app :extensions hub-cmd])))))

(deftest ^:slow a-connections-cwd-must-exist
  (with-server
    (fn [server]
      (let [c (try
                (socket-client/connect!
                 {:port (:port server) :token (:token server)
                  :auth {:cwd "target/test-server-worlds/does-not-exist"}})
                (catch Throwable t t))]
        (is (instance? Throwable c))
        (is (str/includes? (str (ex-message c)) "cwd"))))))

(deftest ^:slow a-unix-socket-serves-the-same-protocol
  (let [path "target/test-server.sock"]
    (fs/delete-if-exists path)
    (try
      (with-server
        {:args ["--socket" path]}
        (fn [server]
          (if (server-mode/unix-sockets?)
            (do
              (is (= :unix (:transport server)))
              (is (= (str (fs/absolutize path)) (:socket server)))
              (is (= #{"OWNER_READ" "OWNER_WRITE"}
                     (set (map str (fs/posix-file-permissions (:socket server)))))
                  "the socket is owner-only")
              (let [c (protocol-client server)]
                (try
                  (create-session! c)
                  (is (= :response (:type ((:send! c)
                                           {:type :get-state :id "u1"}))))
                  (finally ((:close! c))))))
            (do
              (is (= :tcp (:transport server))
                  "a host without unix sockets falls back to TCP")
              (is (some? (:port server)))))))
      (finally
        (fs/delete-if-exists path)))))

(deftest a-unix-socket-never-replaces-a-file
  (when (server-mode/unix-sockets?)
    (let [path "target/test-server-occupied.sock"]
      (spit path "not a socket")
      (try
        (let [{:keys [code]} (support/run-main ["--profile" "server" "--socket" path])]
          (is (= 1 code) "the boot refuses the path")
          (is (fs/regular-file? path) "and the file is still there")
          (is (= "not a socket" (slurp path))))
        (finally
          (fs/delete-if-exists path))))))

(deftest a-port-that-is-not-a-number-is-a-usage-error
  (let [{:keys [code err]} (support/run-main ["--profile" "server" "--port" "abc"])]
    (is (= 1 code))
    (is (str/includes? err "--port needs a number"))))

(deftest a-session-limit-that-is-not-a-number-is-a-usage-error
  (let [{:keys [code err]} (support/run-main ["--profile" "server" "--max-sessions" "many"])]
    (is (= 1 code))
    (is (str/includes? err "--max-sessions needs a number"))))

(deftest ^:slow an-accept-failure-does-not-end-the-accept-loop
  (let [attempts (atom 0)
        logs (atom [])
        transport {:accept (fn []
                             (if (< (swap! attempts inc) 3)
                               (throw (java.io.IOException. "transient accept failure"))
                               nil))
                   :closed? (fn [] false)}]
    (#'server-mode/accept-connections!
     transport (concurrent/queue) 1
     (fn [level message t] (swap! logs conj [level message (ex-message t)])))
    (is (= 3 @attempts) "the loop retried after two transient failures")
    (is (= 2 (count @logs)))
    (is (every? #(= :error (first %)) @logs))))

(deftest a-closed-listener-ends-the-accept-loop-quietly
  (let [attempts (atom 0)
        logs (atom [])
        transport {:accept (fn []
                             (swap! attempts inc)
                             (throw (java.io.IOException. "listener closed")))
                   :closed? (fn [] true)}]
    (#'server-mode/accept-connections!
     transport (concurrent/queue) 1
     (fn [level message t] (swap! logs conj [level message (ex-message t)])))
    (is (= 1 @attempts))
    (is (empty? @logs) "closing the listener is not an error")))

(deftest ^:slow a-closed-tcp-listener-accepts-nil
  (let [transport (#'server-mode/tcp-transport 0)]
    (is (pos? (:port transport)))
    ((:close! transport))
    (is (nil? ((:accept transport))))))

(deftest an-idle-check-with-a-failing-session-lookup-is-not-idle
  (let [server {:idle-timeout-ms 1}
        conn {:client (atom {:session (fn [] (throw (ex-info "boom" {})))})
              :last-seen (atom 0)
              :log! (fn [& _])}]
    (is (false? (#'server-mode/idle? server conn 100))
        "a failed session lookup keeps the connection rather than reaping it")))

(deftest a-fatal-accept-failure-stops-the-listener
  (let [closed? (atom false)
        logs (atom [])
        q (concurrent/queue)
        transport {:accept (fn [] (throw (AssertionError. "fatal accept")))
                   :closed? (fn [] @closed?)
                   :close! (fn [] (reset! closed? true))}]
    (#'server-mode/accept-connections!
     transport q 1
     (fn [level message _t] (swap! logs conj [level message])))
    (is (true? @closed?) "the listener is closed")
    (is (false? (concurrent/put! q {:op :test})) "the server queue is closed")
    (is (= [[:error "server: accept failed; stopping the listener"]] @logs))))

(deftest an-open-rejected-by-a-closed-server-is-closed
  (let [closed? (atom false)
        q (concurrent/queue)
        _ (concurrent/close! q)
        accepted {:in (io/reader (java.io.StringReader. ""))
                  :out (io/writer (java.io.StringWriter.))
                  :close! (fn [] (reset! closed? true))}
        transport {:accept (fn [] accepted)
                   :closed? (fn [] false)}]
    (#'server-mode/accept-connections! transport q 1 (fn [& _]))
    (is (true? @closed?) "a rejected open still closes the socket")))

(deftest ^:slow inbound-budget-applies-backpressure
  (let [conn {:inbound-limit 1
              :in-flight (atom 0)
              :released? (atom false)}
        acquire! (ns-resolve 'kmet.app.modes.server 'acquire-inbound!)
        release! (ns-resolve 'kmet.app.modes.server 'release-inbound!)
        started (promise)]
    (is (true? (acquire! conn)))
    (let [waiting (future
                    (deliver started true)
                    (acquire! conn))]
      (is (= true (deref started 1000 ::timeout)))
      (Thread/sleep 30)
      (is (not (future-done? waiting))
          "a connection at its inbound limit stops reading")
      (release! conn)
      (is (= true (deref waiting 1000 ::timeout))
          "a completed command frees a slot for the next line")
      (release! conn)
      (reset! (:released? conn) true)
      (is (false? (acquire! conn))
          "a released connection never admits another inbound line"))))

(deftest ^:slow a-server-sanitizes-outbound-records
  (let [outq (concurrent/bounded-queue 4)
        conn {:dead? (atom false) :outq outq :log! (fn [_ _ _])}]
    (#'server-mode/send!
     conn {:type :response :id "r1" :command :get-tree :success true
           :session "s1" :data {:bad (atom 1)}})
    (let [record (concurrent/take! outq)]
      (is (= :response (:type record)))
      (is (= :get-tree (:command record)))
      (is (= "r1" (:id record)))
      (is (= "s1" (:session record)))
      (is (false? (:success record)))
      (is (= record (edn/read-string (pr-str record)))
          "a non-EDN response becomes a correlated EDN failure"))
    (#'server-mode/send! conn {:type :public-extension-event :bad (fn [] 1)})
    (#'server-mode/send! conn {:type :ui-request :id "ui-1"
                               :method :notify :message "ok"})
    (let [record (concurrent/take! outq)]
      (is (= :ui-request (:type record))
          "a non-EDN stream record is dropped and the next one still writes"))
    (let [out (java.io.StringWriter.)
          wire {:out out :dead? (atom false) :log! (fn [& _])}]
      (is (true? (#'server-mode/write-record!
                  wire {:type :public-extension-event :bad (atom 1)})))
      (is (str/blank? (str out))
          "the writer never writes an unreadable line")
      (is (true? (#'server-mode/write-record! wire {:type :event :ok true})))
      (is (= {:type :event :ok true} (edn/read-string (str out))))))
  (with-server
    (fn [server]
      (let [c (protocol-client server)]
        (try
          (create-session! c)
          (let [seen (atom [])]
            ((:subscribe! c) "loss" #(swap! seen conj %))
            ((:stop! server))
            (is (support/wait-until
                 #(some (fn [record] (= :transport-closed (:type record))) @seen)
                 5000)
                "an unexpected server close surfaces to the client listener"))
          (finally ((:close! c))))))))

(deftest ^:slow controls-are-served-while-a-branch-summary-blocks-on-the-same-connection
  (let [started (promise)
        release (promise)]
    (with-server
      {:send-message (announced-stalling started release)}
      (fn [server]
        (let [c (protocol-client server)]
          (try
            (create-session! c)
            (let [summary (future
                            ((:send! c)
                             (branch-summary-command "bs1")))
                  send! (fn [command timeout-ms]
                          (deref (future ((:send! c) command))
                                 timeout-ms ::timeout))]
              (is (true? (deref started 5000 false))
                  "the branch summary call started")
              (doseq [[command label]
                      [[{:type :abort :id "ab1"}
                        "abort is served while branch-summary blocks the serial lane"]
                       [{:type :new-session :id "move"}
                        "a session move is served while branch-summary blocks"]
                       [{:type :abort-branch-summary :id "ab2" :request-id "bs1"}
                        "abort-branch-summary reaches the running summary"]]]
                (let [answer (send! command 1500)]
                  (is (map? answer) label)
                  (is (true? (:success answer)))))
              (let [answer (deref summary 5000 ::timeout)]
                (is (map? answer))
                (is (true? (:success answer)))
                (is (= {:aborted true} (get-in answer [:data :value])))))
            (finally
              (deliver release :stop)
              ((:close! c)))))))))

(deftest ^:slow a-disconnect-cancels-a-running-branch-summary
  (let [started (promise)
        captured (atom nil)
        release (promise)]
    (with-server
      {:send-message (announced-stalling started release captured)}
      (fn [server]
        (let [c (protocol-client server)]
          (try
            (create-session! c)
            (future
              (try ((:send! c)
                    (branch-summary-command "bs-disconnect"))
                   (catch Throwable _ ::closed)))
            (is (true? (deref started 5000 false)))
            ((:close! c))
            (is (support/wait-until
                 #(when-let [signal @captured] @signal)
                 5000)
                "closing the socket cancels the in-flight branch summary")
            (finally (deliver release :stop))))))))

(deftest ^:slow an-interactive-connection-is-not-reaped
  (with-server
    {:args ["--idle-timeout" "1"]}
    (fn [{:keys [conn!]}]
      (let [c (conn! {:auth {:interactive? true}})]
        (try
          (ready c)
          (Thread/sleep 1800)
          (is (not ((:closed? c)))
              "an interactive client is not dropped for being idle")
          ((:send! c) {:type :list-sessions :id "alive"})
          (is (support/wait-until
               #(some (fn [record] (= "alive" (:id record))) ((:records c)))
               2000)
              "the interactive connection still serves commands")
          (finally ((:close! c))))))))

(deftest ^:slow a-remote-move-resets-the-replay-ring
  (with-server
    (fn [server]
      (let [c (protocol-client server)]
        (try
          (create-session! c)
          ((:send! c) {:type :prompt :id "p1" :message "first"})
          (is (support/wait-until
               #(some (fn [record] (= :agent-settled (:type record)))
                      ((:records c)))
               30000))
          (is (some #(= :message-start (:type %)) ((:records c))))
          ((:send! c) {:type :new-session :id "n1"})
          (is (support/wait-until
               #(some (fn [record] (= "n1" (:id record))) ((:records c)))
               5000))
          (let [seen (atom [])]
            ((:subscribe! c) "after-move" #(swap! seen conj %) {:replay? true})
            (is (not-any? #(= :message-start (:type %)) @seen)
                "a replay listener after a moved session sees no old-session records"))
          (finally ((:close! c))))))))

(deftest ^:slow handshake-advertises-version-capabilities-and-limits
  (with-server
    {:args ["--queue-depth" "5"]}
    (fn [{:keys [conn! token]}]
      (let [c (conn! {:auth? false})]
        (is (support/wait-until #(seq ((:of-type c) :hello)))
            "the server greets with :hello")
        (let [hello (first ((:of-type c) :hello))]
          (is (= protocol/protocol-version (:protocol-version hello)))
          (is (= (version/kmet-version) (:kmet-version hello)))
          (is (= protocol/protocol-capabilities (:capabilities hello)))
          (is (= 5 (get-in hello [:limits :max-in-flight-commands])))
          (is (= protocol/max-line-bytes
                 (get-in hello [:limits :max-line-bytes])))
          (is (= protocol/max-record-bytes
                 (get-in hello [:limits :max-record-bytes])))
          (is (= protocol/max-pending-requests
                 (get-in hello [:limits :max-pending-requests]))))
        ((:send! c) {:type :auth
                     :token token
                     :protocol-version protocol/protocol-version
                     :kmet-version (version/kmet-version)
                     :capabilities #{:session-stream :future-capability}})
        (is (support/wait-until #(seq ((:of-type c) :ready))))
        (let [ready (first ((:of-type c) :ready))]
          (is (= protocol/protocol-version (:protocol-version ready)))
          (is (= (version/kmet-version) (:kmet-version ready)))
          (is (= #{:session-stream} (:client-capabilities ready))
              "unknown client capabilities are ignored")
          (is (= protocol/protocol-capabilities (:capabilities ready)))
          (is (= 5 (get-in ready [:limits :max-in-flight-commands]))))))))

(deftest ^:slow an-incompatible-protocol-version-is-refused
  (with-server
    (fn [{:keys [conn! token]}]
      (let [c (conn! {:auth? false})]
        (is (support/wait-until #(seq ((:of-type c) :hello))))
        ((:send! c) {:type :auth :token token :protocol-version 999
                     :kmet-version (version/kmet-version)})
        (is (support/wait-until #(seq ((:of-type c) :error))))
        (is (str/includes? (str (:error (first ((:of-type c) :error))))
                           "unsupported protocol version"))
        (is (support/wait-until (:closed? c) 5000))))))

(deftest ^:slow malformed-auth-capabilities-are-refused
  (with-server
    (fn [{:keys [conn! token]}]
      (let [c (conn! {:auth? false})]
        (is (support/wait-until #(seq ((:of-type c) :hello))))
        ((:send! c) {:type :auth :token token
                     :kmet-version (version/kmet-version)
                     :capabilities "all"})
        (is (support/wait-until #(seq ((:of-type c) :error))))
        (is (str/includes? (str (:error (first ((:of-type c) :error))))
                           ":capabilities"))))))

(deftest ^:slow an-oversized-line-is-refused-and-discarded
  (with-redefs [protocol/max-line-bytes 512]
    (with-server
      (fn [{:keys [conn!]}]
        (let [c (conn! {})]
          (ready c)
          (try
            ((:send! c) {:type :noop
                         :blob (apply str (repeat 600 "x"))})
            (is (support/wait-until
                 #(some (fn [r] (and (= :response (:type r))
                                     (false? (:success r))))
                        ((:records c))))
                "the oversized line is answered with a failure")
            (let [failure (first (filter #(and (= :response (:type %))
                                               (false? (:success %)))
                                         ((:records c))))]
              (is (str/includes? (str (:error failure)) "max-line-bytes")))
            (is (false? ((:closed? c))) "the connection stays usable")
            ((:send! c) {:type :no-such-command :id "after"})
            (is (support/wait-until
                 #(some (fn [r] (and (= :response (:type r)) (= "after" (:id r))))
                        ((:records c))))
                "the next line is served normally")
            (finally ((:close! c)))))))))

(deftest ^:slow every-client-command-is-served-by-the-real-server
  (let [ext-name "conformance-ext"
        agent-dir (test-tmp/temp-dir! "conformance-agent-")]
    (try
      (fs/create-dirs agent-dir)
      (with-redefs [models/get-model
                    (fn [provider id]
                      (models/map->Model {:provider provider :id id
                                          :reasoning true}))
                    share/share-html! (fn [_html] {:url "https://gist.example"})]
        (with-server
          {:args ["--agent-dir" agent-dir]}
          (fn [server]
            (commands/register-command!
             {:name ext-name :description "conformance"
              :extension-handler (fn [_ctx _args] :ok)})
            (let [c (protocol-client server)
                  sent (atom {})
                  call (fn [type payload]
                         (let [id (str "c-" (name type))
                               command (merge {:type type :id id} payload)
                               resp ((:send! c) command)]
                           (swap! sent assoc type resp)
                           (is (= :response (:type resp))
                               (str type " answers with a response"))
                           (is (= type (:command resp))
                               (str type " is correlated"))
                           (is (= (:id command) (:id resp))
                               (str type " echoes its id"))
                           (is (nil? (protocol/shape-error resp))
                               (str type " has a valid response shape"))
                           (is (not (str/includes? (str (:error resp))
                                                   "Unknown command"))
                               (str type " is wired on the real server"))
                           resp))
                  dir (str (support/sessions-dir))]
              (try
                (let [created (call :create-session {:dir dir :cwd (project-cwd)})
                      sid (get-in created [:data :session-id])
                      file (get-in created [:data :session-file])]
                  (is (true? (:success created)))
                  (call :attach {:session sid :since 0})
                  (call :list-sessions {:dir dir})
                  (call :prompt {:message "hello"})
                  (wait-for-type c :agent-settled 30000)
                  (let [entries (get-in (call :get-entries {}) [:data :entries])
                        entry-id (or (:id (first entries)) "missing")
                        state (get-in (call :get-state {}) [:data])
                        provider (:provider state)
                        model (:model state)
                        thinking (:thinking-level state)
                        stored (session/create-session
                                (str (fs/path dir "stored"))
                                {:cwd (project-cwd)})
                        _ (session/append-entry stored
                                                {:role :assistant :content "stored"})
                        stored-path (:file stored)
                        source (session/create-session
                                (str (fs/path dir "source"))
                                {:cwd (project-cwd)})
                        _ (session/append-entry source
                                                {:role :assistant :content "source"})
                        source-path (:file source)
                        other (session/create-session
                               (str (fs/path dir "delete-me"))
                               {:cwd (project-cwd)})
                        _ (session/append-entry other
                                                {:role :assistant :content "delete me"})
                        other-path (:file other)
                        export-path (str (fs/path dir "conformance-export.html"))]
                    (call :get-live-state {})
                    (call :get-system-prompt {})
                    (call :get-system-prompt-options {})
                    (call :get-active-tools {})
                    (call :get-commands {:frontend :interactive})
                    (call :get-loaded-resources {})
                    (call :get-tools {})
                    (call :get-resources {})
                    (call :get-models {:ids []})
                    (call :save-setting {:path [:thinking] :value (or thinking :off)})
                    (call :edit-preview {:path file :cwd (project-cwd) :edits []})
                    (call :share-session {})
                    (call :get-ui-state {})
                    (call :get-session {:since 0})
                    (call :get-tree {})
                    (call :folder-completions {:prefix ""})
                    (call :plan-session-import {:path source-path})
                    (call :render-session-html {})
                    (call :resume-command {:tty? true})
                    (call :set-entry-label {:entry-id entry-id :label "cp"})
                    (call :extension-command? {:message (str "/" ext-name)})
                    (call :execute-extension-command {:message (str "/" ext-name " arg")})
                    (call :session-start {:reason :startup})
                    (call :session-shutdown {:reason :reload})
                    (call :session-before-tree {:preparation {:target-id entry-id}})
                    (call :user-bash {:command "ls" :cwd (project-cwd)
                                      :exclude-from-context? true})
                    (call :ui {:record {:method :notify :message "hi"
                                        :notify-type :warning}})
                    (let [answered (atom false)
                          listener-id "request-responder"]
                      ((:subscribe! c) listener-id
                                       (fn [record]
                                         (when (and (= :ui-request (:type record))
                                                    (= :confirm (:kind record))
                                                    (compare-and-set! answered false true))
                                           ((:send! c) {:type :respond :id (:id record)
                                                        :confirmed true}))))
                      (try
                        (call :dialog {:request {:kind :confirm
                                                 :title "Proceed?"}})
                        (is (true? @answered) "the request was answered")
                        (finally ((:unsubscribe! c) listener-id))))
                    (call :respond {:id "missing" :data {:decision :allow}})
                    (call :set-resource {:kind :tool :name "read"
                                         :scope :global :value true})
                    (call :set-active-tools {:names ["read" "bash"]})
                    (call :add-context-message
                          {:message {:role :user
                                     :content [{:type :text :text "note"}]}})
                    (call :add-bash-result {:shell-command "ls"
                                            :result {:output "x" :exit-code 0}
                                            :exclude-from-context true})
                    (let [bash-resp (call :bash {:command "printf conformance"
                                                 :exclude-from-context? true})]
                      (is (true? (get-in bash-resp [:data :started])))
                      (is (wait-for-type c :bash-end 10000)
                          "the hub ran the command and streamed its end"))
                    (call :abort-bash {})
                    (call :rebuild-system-prompt
                          {:cwd (project-cwd) :custom-prompt "be brief"
                           :append-prompt "cite" :prompt-guidelines ["g"]
                           :context-files []})
                    (when (and provider model)
                      (call :set-model {:provider provider :model-id model})
                      (call :switch-model {:provider provider :model-id model
                                           :thinking-level thinking})
                      (call :set-scoped-models
                            {:models [(str (name provider) "/" model)]}))
                    (call :cycle-model {:direction 1})
                    (call :set-thinking-level {:level (or thinking :off)})
                    (call :cycle-thinking-level {})
                    (call :set-config {:config {:theme :dark}})
                    (call :set-run-options {:options {:max-retries 2
                                                      :loop-guard-enabled true}})
                    (call :set-auto-compact {:enabled true})
                    (call :set-steering-mode {:mode :all})
                    (call :set-follow-up-mode {:mode :all})
                    (call :set-block-images {:blocked? false})
                    (call :set-http-idle-timeout {:ms 30000})
                    (call :set-http-total-timeout {:ms 60000})
                    (call :refresh-loop-stages {})
                    (call :apply-run-tools {:entries []})
                    (call :refresh-resources {:kinds [:tool :skill]})
                    (call :branch-summary {:id "summary-1" :aborted? false
                                           :entries [] :custom-instructions "short"
                                           :replace-instructions? false})
                    (call :abort-branch-summary {:request-id "summary-1"})
                    (let [settled (count (filter #(= :agent-settled (:type %))
                                                 ((:records c))))]
                      (call :send {:message "next" :target :next-turn})
                      (is (support/wait-until
                           #(> (count (filter (fn [r]
                                                (= :agent-settled (:type r)))
                                              ((:records c))))
                               settled)
                           30000)
                          "the send run settles"))
                    (call :steer {:message "steer this"})
                    (call :follow-up {:message "follow up"})
                    (call :abort {})
                    (call :clear-queues {})
                    (let [settled (count (filter #(= :agent-settled (:type %))
                                                 ((:records c))))]
                      (call :continue {})
                      (is (support/wait-until
                           #(>= (count (filter (fn [r]
                                                 (= :agent-settled (:type r)))
                                               ((:records c))))
                                (+ settled 1))
                           30000)
                          "continue runs and settles"))
                    (call :queue-compaction-message {:message "compact later"
                                                     :mode :follow-up})
                    (call :abort-compaction {})
                    (call :clear-compaction-queue {})
                    (call :compact {:custom-instructions "keep" :keep-user-turns 2})
                    (call :set-session-name {:name "Conformance"})
                    (call :read-session-header {:path stored-path :base-dir dir})
                    (call :rename-session {:path stored-path :name "Stored"
                                           :base-dir dir})
                    (call :export-session {:format :html :path export-path})
                    (call :delete-session {:path other-path :base-dir dir})
                    (call :new-session {})
                    (call :switch-session {:path file})
                    (call :resolve-session {:path stored-path :base-dir dir})
                    (call :load-session {:path file})
                    (call :import-session {:path source-path})
                    (let [imported-entries (get-in (call :get-entries {}) [:data :entries])
                          imported-entry (or (:id (first imported-entries)) "missing")]
                      (call :fork {:entry-id imported-entry})
                      (call :clone {})
                      (call :branch-session {:target-leaf nil})
                      (call :fork-from {:path source-path}))
                    (call :reload {})
                    (call :detach {})
                    (is (= protocol/client-commands (set (keys @sent)))
                        (str "every client command was exercised; missing: "
                             (remove (set (keys @sent)) protocol/client-commands)))
                    (let [failed (keep (fn [[type resp]]
                                         (when-not (:success resp)
                                           [type (:error resp)]))
                                       @sent)]
                      (is (empty? failed)
                          (str "unexpected failures: " (vec failed))))))
                (finally
                  (commands/unregister-command! ext-name)
                  ((:close! c))))))))
      (finally (commands/unregister-command! ext-name)))))

(deftest ^:slow real-server-protocol-error-cases
  (with-server
    (fn [{:keys [conn!]}]
      (let [c (conn! {})]
        (ready c)
        (try
          (let [attempt (fn [raw]
                          (let [before (count ((:records c)))]
                            ((:send! c) raw)
                            (is (support/wait-until
                                 #(> (count ((:records c))) before)
                                 5000)
                                "every error is answered")
                            (last ((:records c)))))]
            (let [r (attempt (atom 1))]
              (is (= :response (:type r)))
              (is (false? (:success r)))
              (is (str/includes? (str (:error r)) "Failed to parse")))
            (let [r (attempt "not-a-map")]
              (is (false? (:success r)))
              (is (str/includes? (str (:error r)) "EDN map")))
            (let [r (attempt {:id "missing-type"})]
              (is (false? (:success r)))
              (is (= "missing-type" (:id r)))
              (is (str/includes? (str (:error r)) ":type")))
            (let [r (attempt {:type "bad" :id "bad-type"})]
              (is (false? (:success r)))
              (is (= "bad-type" (:id r)))
              (is (str/includes? (str (:error r)) "keyword")))
            (let [r (attempt {:type :no-such-command :id "unknown"})]
              (is (false? (:success r)))
              (is (= "unknown" (:id r)))
              (is (str/includes? (str (:error r)) "Unknown command")))
            (let [r (attempt {:type :get-state :id "still-open"})]
              (is (= :response (:type r)))
              (is (= :get-state (:command r)))
              (is (= "still-open" (:id r)))
              (is (= 1 (count (filter #(and (= :response (:type %))
                                            (= "still-open" (:id %)))
                                      ((:records c))))))))
          (finally ((:close! c))))))))

(deftest ^:slow extension-output-channels-publish-session-records
  (let [prev-root (root/reset-root!)]
    (try
      (with-server
        (fn [server]
          (let [c (protocol-client server)
                d (protocol-client server)]
            (try
              (let [sid (get-in (create-session! c) [:data :session-id])]
                (binding [extensions/*agent-context* (hub-extension-context sid)]
                  (extensions/ui-call :notify "n" :info)
                  (extensions/ui-call :set-status "k" "v")
                  (extensions/ui-call :set-widget "w" ["a" "b"]
                                      {:placement :below-editor})
                  (extensions/ui-call :set-title "T")
                  (extensions/ui-call :chat-info "L" "body")
                  (extensions/ui-call :set-editor-text "draft")
                  (extensions/ui-call :paste-to-editor "more"))
                (is (support/wait-until
                     #(= 7 (count (filter (fn [r]
                                            (and (= :ui-request (:type r))
                                                 (:method r)))
                                          ((:records c)))))
                     5000)
                    "every output method becomes a ui-request record")
                (is (= #{:notify :set-status :set-widget :set-title
                         :chat-info :set-editor-text :paste-to-editor}
                       (set (keep :method ((:records c))))))
                (is (true? (:success
                            ((:send! d) {:type :attach :id "a2"
                                         :session sid :since 0}))))
                (is (support/wait-until
                     #(some (fn [r] (= :ui-state (:type r)))
                            ((:records d)))
                     5000))
                (let [snapshot (first (filter #(= :ui-state (:type %))
                                              ((:records d))))]
                  (is (= {"k" "v"} (:statuses snapshot)))
                  (is (= {:lines ["a" "b"] :placement :below-editor}
                         (get-in snapshot [:widgets "w"])))
                  (is (= "T" (:title snapshot)))
                  (is (= snapshot
                         (get-in ((:send! d) {:type :get-ui-state :id "us"})
                                 [:data :snapshot]))
                      "get-ui-state answers the current snapshot for a transport-gap resync")))
              (finally ((:close! c)) ((:close! d)))))))
      (finally (root/restore-root! prev-root)))))

(deftest ^:slow auth-requires-the-exact-kmet-version
  (with-server
    (fn [{:keys [conn! token]}]
      (doseq [auth [{:type :auth :token token}
                    {:type :auth :token token :kmet-version "not-this-build"}
                    {:type :auth :token token :kmet-version ""}]]
        (let [c (conn! {:auth? false})]
          (is (support/wait-until #(seq ((:of-type c) :hello))))
          ((:send! c) auth)
          (is (support/wait-until #(seq ((:of-type c) :error))))
          (is (str/includes? (str (:error (first ((:of-type c) :error))))
                             "kmet"))
          (is (support/wait-until (:closed? c) 5000)))))))

(defn- bash-entries-of
  [c command]
  (->> (get-in ((:send! c) {:type :get-entries}) [:data :entries])
       (filter #(and (= :bash (:role %)) (= command (:command %))))))

(defn- bash-record-of
  [seen type bash-id]
  (first (filter #(and (= type (:type %)) (= bash-id (:bash-id %)))
                 @seen)))

(defn- wait-bash-record
  [seen type bash-id & [timeout-ms]]
  (support/wait-until #(some? (bash-record-of seen type bash-id))
                      (or timeout-ms 10000)))

(deftest ^:slow interactive-bash-streams-cancels-and-survives-disconnect-over-socket
  (with-server
    (fn [server]
      (let [c (protocol-client server)
            seen (atom [])]
        (try
          (ui-client/subscribe! c "bash-test" #(swap! seen conj %))
          (let [created (create-session! c)
                sid (get-in created [:data :session-id])]
            (is (true? (:success created)))
            (let [resp ((:send! c) {:type :bash :command "printf socket"
                                    :exclude-from-context? true})
                  bash-id (get-in resp [:data :bash-id])]
              (is (true? (get-in resp [:data :started])))
              (is (wait-bash-record seen :bash-end bash-id))
              (let [end (bash-record-of seen :bash-end bash-id)]
                (is (= "socket" (get-in end [:result :output])))
                (is (= 0 (get-in end [:result :exit-code]))))
              (let [entries (bash-entries-of c "printf socket")]
                (is (= 1 (count entries)))
                (is (= "socket" (:output (first entries))))
                (is (true? (:exclude-from-context? (first entries))))))
            (let [resp ((:send! c) {:type :bash :command "sleep 5"
                                    :exclude-from-context? false})
                  bash-id (get-in resp [:data :bash-id])]
              (is (true? (get-in resp [:data :started])))
              (is (wait-bash-record seen :bash-start bash-id 5000))
              (let [abort ((:send! c) {:type :abort-bash})]
                (is (true? (:success abort)))
                (is (true? (get-in abort [:data :value]))))
              (is (wait-bash-record seen :bash-end bash-id))
              (let [end (bash-record-of seen :bash-end bash-id)
                    entries (bash-entries-of c "sleep 5")]
                (is (true? (get-in end [:result :cancelled])))
                (is (= 1 (count entries)))
                (is (true? (:cancelled (first entries))))))
            ;; disconnect: the hub keeps running and records the result
            (let [resp ((:send! c) {:type :bash
                                    :command "sleep 1; printf later"
                                    :exclude-from-context? false})]
              (is (true? (get-in resp [:data :started])))
              (ui-client/close! c)
              (let [c2 (protocol-client server)]
                (try
                  (let [attached ((:send! c2) {:type :attach :session sid :since 0})]
                    (is (true? (:success attached)))
                    (is (support/wait-until
                         #(seq (bash-entries-of c2 "sleep 1; printf later"))
                         10000)
                        "the result recorded after the initiating socket closed")
                    (let [entry (first (bash-entries-of c2 "sleep 1; printf later"))]
                      (is (= "later" (:output entry)))
                      (is (= 0 (:exit-code entry)))))
                  (finally (ui-client/close! c2))))))
          (finally
            (try (ui-client/close! c) (catch Throwable _ nil))))))))

