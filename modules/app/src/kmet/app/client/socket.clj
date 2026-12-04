(ns kmet.app.client.socket
  "The protocol client over a socket.

   The connection value has the same shape as the in-process client:
   `:send!` answers one EDN command with its EDN response, `:subscribe!` adds a
   record listener, `:records` returns the received-record ring, `:session`
   names the attached session, `:ui!` publishes an extension UI record and
   `:close!` ends the connection. Commands waiting for an answer are correlated
   by `:id`; records that are not responses are delivered to the listeners in
   arrival order.

   The socket is loopback TCP by default. `:socket` selects the unix-domain
   transport, which is resolved through `kmet.app.client.socket-unix` only when
   asked for. The first record the server sends is `:hello`, then the client
   authenticates and waits for `:ready`; a refusal before `:ready` fails the
   connect call rather than returning a half-open connection.

   `:request!` stays local-only: a UI request is answered by the renderer that
   has the dialog surface, and a remote renderer falls back to its local dialog
   when the transport has no answer. A listener added after records arrived
   sees only later records unless it asks for `{:replay? true}`, which delivers
   the ring first; the connection advertises this as `:replay-on-subscribe?` so
   the TUI client seam can request it. Remote clients are a documented subset
   (`docs/serve.md`)."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [kmet.app.client :as client]
            [kmet.app.invocation :as invocation]
            [kmet.app.protocol :as protocol]
            [kmet.host.concurrent :as concurrent]
            [kmet.srce.core :as srce])
  (:import [java.net InetSocketAddress Socket]))

(def default-connect-timeout-ms
  "How long `connect!` waits for the server's `:ready` when the caller names no
   timeout."
  10000)

(defn- open-transport
  [{:keys [host port socket connect-timeout-ms]}]
  (if socket
    ((requiring-resolve 'kmet.app.client.socket-unix/connect) socket)
    (let [socket (Socket.)]
      (.connect socket (InetSocketAddress. (or host "127.0.0.1")
                                           (int (or port 0)))
                (int (or connect-timeout-ms default-connect-timeout-ms)))
      {:in (io/reader (.getInputStream socket))
       :out (io/writer (.getOutputStream socket))
       :close! (fn [] (try (.close socket) (catch Throwable _)))})))

(defn- close-transport!
  [state]
  (let [closed (:closed? @state)]
    (when (compare-and-set! closed false true)
      (try ((:close! (:transport @state))) (catch Throwable _))
      (concurrent/close! (:listener-q @state))
      (swap! state assoc :session nil))))

(defn- remember!
  [state record]
  (swap! state update :records
         (fn [records]
           (let [records (conj records record)
                 excess (- (count records) client/max-records)]
             (if (pos? excess)
               (subvec records excess)
               records)))))

(defn- notify-listeners!
  [state record]
  (doseq [[_ listener] (:listeners @state)]
    (try (listener record) (catch Throwable _ nil))))

(defn- notify-one!
  [listener record]
  (try (listener record) (catch Throwable _ nil)))

(defn- subscribe!
  "Add LISTENER for ID. With REPLAY? it first receives the records already in
  the ring; live records that arrive during the replay are buffered behind it,
  so a late subscriber sees the attach replay before the events that follow."
  [state id listener replay?]
  (if-not replay?
    (swap! state assoc-in [:listeners id] listener)
    (let [lock (Object.)
          buffer (atom [])
          replaying? (atom true)
          wrapped (fn [record]
                    (let [direct? (locking lock
                                    (if @replaying?
                                      (do (swap! buffer conj record) false)
                                      true))]
                      (when direct?
                        (notify-one! listener record))))
          records (:records @state)]
      (swap! state assoc-in [:listeners id] wrapped)
      (doseq [record records] (notify-one! listener record))
      (locking lock
        (doseq [record @buffer] (notify-one! listener record))
        (reset! replaying? false)))))

(defn- listen!
  "Consume the listener queue. A listener may call `send!` and wait for its
   response: this thread is not the reader, so the response can still be read
   and resolved while the listener blocks. The queue is bounded; a slow
   listener gets a stream gap before whatever survives."
  [state]
  (loop []
    (let [{:keys [value dropped]} (concurrent/take-dropped! (:listener-q @state))]
      (if (= concurrent/closed value)
        nil
        (do (when (pos? dropped)
              (notify-listeners! state
                                 (cond-> {:type :stream-gap :dropped dropped}
                                   (:session @state) (assoc :session (:session @state)))))
            (notify-listeners! state value)
            (recur))))))

(defn- deliver!
  [state record]
  (remember! state record)
  (when (seq (:listeners @state))
    (concurrent/offer! (:listener-q @state) record))
  record)

(defn- update-session!
  [state record]
  (when-not @(:closed? @state)
    (cond
      ;; a reset gap is a session move: every attached client adopts the new
      ;; id, then resyncs from the new stream
      (and (= :stream-gap (:type record))
           (:reset? record)
           (:session record))
      (swap! state assoc :session (:session record))

      (and (= :response (:type record)) (:success record))
      (cond
        (= :detach (:command record)) (swap! state assoc :session nil)
        (:session record) (swap! state assoc :session (:session record))))))

(defn- fail-pending!
  [state error]
  (let [pending (:pending @state)]
    (swap! state assoc :pending {})
    (doseq [[_ answer] pending]
      (deliver answer error))))

(defn- close-after-read!
  [state]
  (close-transport! state)
  (let [error (ex-info "the socket connection closed"
                       {:type :kmet.app/socket-closed})]
    (when-not (realized? (:ready @state))
      (deliver (:ready @state) error))
    (fail-pending! state error)))

(defn- handle-record!
  [state record]
  (let [ready (:ready @state)
        answer (get (:pending @state) (:id record))]
    (update-session! state record)
    (when (and (= :response (:type record)) answer)
      (swap! state update :pending dissoc (:id record))
      (deliver answer record))
    (deliver! state record)
    (when (and (not (realized? ready))
               (contains? #{:ready :error} (:type record)))
      (deliver ready record))))

(defn- read-loop!
  [state]
  (try
    (with-open [rdr (:in @state)]
      (loop []
        (when-let [line (.readLine rdr)]
          (let [record (try (edn/read-string line)
                            (catch Throwable _ ::parse-error))]
            (if (= ::parse-error record)
              (throw (ex-info "the server wrote a non-EDN line"
                              {:type :kmet.app/socket-bad-record}))
              (handle-record! state record)))
          (recur))))
    (catch Throwable _))
  (close-after-read! state))

(defn- write-record!
  [state record]
  (let [lock (:out-lock @state)]
    (locking lock
      (when @(:closed? @state)
        (throw (ex-info "the socket connection is closed"
                        {:type :kmet.app/socket-closed})))
      (try
        (let [out (:out @state)]
          (.write out (str (pr-str record) \newline))
          (.flush out))
        (catch Throwable t
          (close-transport! state)
          (throw (ex-info "the socket write failed"
                          {:type :kmet.app/socket-write-failed}
                          t)))))))

(defn- send-command!
  [state command]
  (let [id (or (:id command) (str "cmd-" (random-uuid)))
        answer (promise)
        timeout (:command-timeout-ms @state)]
    (swap! state assoc-in [:pending id] answer)
    (try
      (write-record! state (assoc command :id id))
      (let [response (if timeout
                       (deref answer timeout ::timeout)
                       @answer)]
        (cond
          (= ::timeout response)
          (throw (ex-info (str "no response to " (pr-str (:type command)))
                          {:type :kmet.app/socket-timeout
                           :id id
                           :command (:type command)}))
          (instance? Throwable response) (throw response)
          :else response))
      (catch Throwable t
        (swap! state update :pending dissoc id)
        (throw t)))))

(defn- make-connection
  [state ready]
  {:id (:client-id ready)
   :send! (fn [command] (send-command! state command))
   ;; A remote renderer has its own dialog surface: the request cannot be
   ;; answered by this transport, so the caller's local fallback answers.
   :request! (fn [_request] protocol/no-listener)
   :records (fn [] (:records @state))
   :session (fn [] (:session @state))
   :subscribe! (fn
                 ([id listener] (subscribe! state id listener false))
                 ([id listener {:keys [replay?]}]
                  (subscribe! state id listener replay?)))
   :unsubscribe! (fn [id] (swap! state update :listeners dissoc id) nil)
   :remote? true
   :replay-on-subscribe? true
   :ui! (fn [record]
          (when-let [session (:session @state)]
            (write-record! state {:type :ui
                                  :id (str "ui-" (random-uuid))
                                  :session session
                                  :record record}))
          nil)
   :close! (fn [] (close-transport! state))})

(declare connect!)

(defn- invocation-config
  "The socket CONFIG a deferred client row gets from the invocation: `--socket`
   or `--port` names the target, `--token` authenticates, and the run's
   overrides ride the auth record so the server creates the session's agent
   with the same model, thinking level and prompt overrides this run asked
   for. A row mounted with explicit config (a patch) is returned untouched."
  [{:keys [invocation] :as config}]
  (if-not invocation
    config
    (let [{:keys [socket port token]} invocation
          _ (when (and (some? port) (not (pos? (long port))))
              (throw (ex-info "the remote TUI needs a positive --port"
                              {:type :kmet.app/bad-remote-port :port port})))
          target (cond
                   (some? socket) {:socket socket}
                   (some? port) {:host "127.0.0.1" :port port}
                   :else
                   (throw (ex-info (str "the remote TUI needs a target: pass "
                                        "--port <n> or --socket <path>")
                                   {:type :kmet.app/no-remote-target})))]
      (merge (select-keys config [:host :connect-timeout-ms :command-timeout-ms])
             target
             {:token token
              :auth (merge (:auth config)
                           (invocation/create-opts invocation)
                           {:cwd (str (fs/cwd))})}))))

(defn service
  "The `:client` value over a socket connection. CONFIG names the transport
   (`:host`, `:port`, `:socket`) and handshake (`:token`, `:auth`), plus the
   optional `:session-id` and `:since` to attach after the handshake. A
   `:tui-remote` run's deferred row carries `:invocation`; `invocation-config`
   turns it into the target and auth defaults. `:connect!` takes optional auth
   overrides (a run's loaded config), merged over the row's auth. An attach
   failure closes the connection and throws."
  [config]
  (let [config (invocation-config config)
        {:keys [session-id since]} config
        open! (fn [auth]
                (let [config (cond-> config
                               auth (update :auth merge auth))
                      conn (connect! (select-keys config
                                                  [:host :port :socket :token :auth
                                                   :connect-timeout-ms :command-timeout-ms]))
                      response (when session-id
                                 ((:send! conn)
                                  (cond-> {:type :attach :session session-id}
                                    (some? since) (assoc :since since))))]
                  (if (and response (not (:success response)))
                    (do ((:close! conn))
                        (throw (ex-info (str "socket attach failed: " (:error response))
                                        {:type :kmet.app/socket-attach-failed
                                         :session session-id
                                         :error (:error response)})))
                    conn)))]
    {:remote? true
     :connect! (fn
                 ([] (open! nil))
                 ([auth] (open! auth)))}))

(defn- serve
  "The `:client-socket` row: provide the socket-backed `:client` value."
  [ctx config]
  (srce/provide! ctx :client (service config) {:in (:parent ctx)}))

(srce/defplugin plugin
  {:name :client-socket
   :provide #{:client}
   :apply serve})

(defn connect!
  "Open a protocol connection to a server.

   OPTS: `:host` (default `127.0.0.1`), `:port`, or `:socket` for the
   unix-domain path; `:token` and optional `:auth` fields for the handshake;
   `:connect-timeout-ms` and `:command-timeout-ms` (both unset by default
   except the connect deadline). Returns the connection value described by the
   namespace, or throws when the handshake is refused or times out."
  [{:keys [host port socket token auth connect-timeout-ms command-timeout-ms]
    :or {connect-timeout-ms default-connect-timeout-ms}}]
  (let [transport (open-transport {:host host :port port :socket socket
                                   :connect-timeout-ms connect-timeout-ms})
        ready (promise)
        state (atom {:transport transport
                     :in (:in transport)
                     :out (:out transport)
                     :out-lock (Object.)
                     :closed? (atom false)
                     :listener-q (concurrent/bounded-queue
                                  (* 4 client/max-records))
                     :listeners {}
                     :records []
                     :pending {}
                     :ready ready
                     :session nil
                     :command-timeout-ms command-timeout-ms})]
    (concurrent/spawn (fn [] (read-loop! state)))
    (concurrent/spawn (fn [] (listen! state)))
    (try
      (write-record! state (merge {:type :auth :token token} auth))
      (let [answer (deref ready connect-timeout-ms ::timeout)]
        (cond
          (= ::timeout answer)
          (throw (ex-info "the server did not answer the handshake"
                          {:type :kmet.app/socket-connect-timeout}))

          (= :ready (:type answer))
          (make-connection state answer)

          :else
          (throw (ex-info (str "the server refused the connection: "
                               (pr-str answer))
                          {:type :kmet.app/socket-refused
                           :response answer}))))
      (catch Throwable t
        (close-transport! state)
        (throw t)))))
