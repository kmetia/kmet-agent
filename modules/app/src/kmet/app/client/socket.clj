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

   A dialog request (`:request!`) uses the hub's pending request/respond path:
   the `:dialog` command publishes a `:ui-request` on the attached session's
   stream and waits for the first `:respond`; a refused or failed request
   answers `protocol/no-listener`, so a renderer with its own dialog surface
   can fall back locally. A listener added after records arrived sees only
   later records unless it asks for `{:replay? true}`, which delivers the ring
   first; the connection advertises this as `:replay-on-subscribe?` so the TUI
   client seam can request it. Remote clients are a documented subset
   (`docs/serve.md`). The receive side is `kmet.app.client.stream`, shared with
   the in-process client."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [kmet.app.client.stream :as stream]
            [kmet.app.debug :as debug]
            [kmet.app.invocation :as invocation]
            [kmet.app.protocol :as protocol]
            [kmet.app.version :as version]
            [kmet.host.concurrent :as concurrent]
            [kmet.srce.core :as srce])
  (:import [java.net InetSocketAddress Socket]))

(def default-connect-timeout-ms
  "How long `connect!` waits for the server's `:ready` when the caller names no
   timeout."
  10000)

(def ^:private attach-commands
  "Commands that bind the connection to a session and may replay its records
   before their response. The ring resets when one is sent, and replay records
   may adopt the new session while it is in flight."
  #{:create-session :load-session :resolve-session :attach})

(def ^:private session-response-commands
  "Responses whose command may bind, move or detach the client's session. A
   regular command's response carries `:session` for correlation only; it
   never rewrites the attachment."
  (into attach-commands
        #{:detach :new-session :import-session :fork :clone :switch-session
          :branch-session}))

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
      (stream/close! state)
      (swap! state assoc :session nil))))

(defn- transport-lost!
  "An unexpected socket loss: tell listeners before ending the lane so a
   renderer surfaces it, then close the transport. A caller-initiated close
   already set `:closed?`, so it sends no record."
  [state]
  (when-not @(:closed? @state)
    (stream/deliver! state {:type :transport-closed
                            :error "the connection to the server closed"}))
  (close-transport! state))

(defn- set-session!
  "Set STATE's attachment to SESSION, clearing the receive ring when it
   changes."
  [state session]
  (when (not= session (:session @state))
    (stream/reset-session! state))
  (swap! state assoc :session session))

(defn- session-response?
  "Whether RECORD is a successful response that binds or detaches the session."
  [record]
  (and (= :response (:type record))
       (:success record)
       (or (= :detach (:command record))
           (and (contains? session-response-commands (:command record))
                (:session record)))))

(defn- replay-session?
  "Whether RECORD is a replay record that adopts a new session for an attach in
   flight; a replay can arrive before its attach's response."
  [state record]
  (and (pos? (or (:attaching @state) 0))
       (not= :response (:type record))
       (:session record)
       (not= (:session record) (:session @state))))

(defn- update-session!
  "Update STATE's attachment from RECORD and answer whether RECORD should be
   delivered: a response and a session-less connection record always are, and a
   stream record only when it belongs to the current attachment. A reset gap
   adopts the new session, a replay may adopt its session while an attach is in
   flight, and a stale record from another session is dropped."
  [state record]
  (if @(:closed? @state)
    false
    (let [response? (= :response (:type record))
          session (:session record)]
      ;; a reset gap is a session move: every attached client adopts the new id,
      ;; then resyncs from the new stream
      (stream/adopt-gap! state record)
      (cond
        (session-response? record)
        (set-session! state (when-not (= :detach (:command record)) session))

        (replay-session? state record)
        (set-session! state session))
      (or response? (nil? session) (= session (:session @state))))))

(defn- fail-pending!
  [state error]
  (let [pending (:pending @state)]
    (swap! state assoc :pending {})
    (doseq [[_ answer] pending]
      (deliver answer error))))

(defn- close-after-read!
  [state]
  (transport-lost! state)
  (let [error (ex-info "the socket connection closed"
                       {:type :kmet.app/socket-closed})]
    (when-not (realized? (:ready @state))
      (deliver (:ready @state) error))
    (fail-pending! state error)))

(defn- handshake-version-error
  "The error for a :hello or :ready whose :kmet-version is absent or does not
   match EXPECTED, or nil. The handshake requires the exact build version on
   both sides; there is no cross-version compatibility shim."
  [expected record]
  (when (contains? #{:hello :ready} (:type record))
    (let [actual (:kmet-version record)]
      (when (not= actual expected)
        (ex-info (str "the server kmet version " (pr-str actual)
                      " does not match this build " (pr-str expected))
                 {:type :kmet.app/socket-incompatible-version
                  :server-version actual
                  :kmet-version expected})))))

(defn- handle-record!
  [state record]
  (let [ready (:ready @state)
        answer (get (:pending @state) (:id record))
        deliver? (update-session! state record)]
    (when (and (= :response (:type record)) answer)
      (swap! state update :pending dissoc (:id record))
      (deliver answer record))
    (when deliver?
      (stream/deliver! state record))
    (when (and (not (realized? ready))
               (contains? #{:ready :error} (:type record)))
      (deliver ready record))))

(defn- validate-record!
  [record]
  (when-let [error (when (map? record) (protocol/shape-error record))]
    (throw (ex-info (str "the server wrote an invalid record: " error)
                    {:type :kmet.app/socket-bad-record
                     :error error})))
  record)

(defn- read-loop!
  [state]
  (try
    (with-open [rdr (:in @state)]
      (loop []
        (let [outcome (protocol/read-line-bounded rdr protocol/max-line-bytes)]
          (cond
            (:error outcome)
            (throw (ex-info (str "the server line exceeds max-line-bytes ("
                                 protocol/max-line-bytes ")")
                            {:type :kmet.app/socket-bad-record}))

            (some? (:line outcome))
            (let [record (try (edn/read-string (:line outcome))
                              (catch Throwable t
                                (debug/log "socket client parse failed: " t)
                                ::parse-error))]
              (if (= ::parse-error record)
                (throw (ex-info "the server wrote a non-EDN line"
                                {:type :kmet.app/socket-bad-record}))
                (if-let [error (handshake-version-error (:kmet-version @state) record)]
                  (do
                    (when-not (realized? (:ready @state))
                      (deliver (:ready @state) error))
                    (close-transport! state)
                    nil)
                  (do
                    (handle-record! state (validate-record! record))
                    (recur)))))

            :else nil))))
    (catch Throwable t
      (when-not @(:closed? @state)
        (debug/log "socket client read failed: " t))))
  (close-after-read! state))

(defn- write-record!
  [state record]
  (let [record (protocol/project-edn record)
        ;; encoded-line-size counts the trailing LF; the record bound applies to
        ;; the record itself, matching project-command and outbound-record.
        _ (when (> (dec (protocol/encoded-line-size record))
                   protocol/max-record-bytes)
            (throw (ex-info (str "record exceeds max-record-bytes ("
                                 protocol/max-record-bytes ")")
                            {:type :kmet.app.protocol/record-too-large
                             :max-record-bytes protocol/max-record-bytes})))
        lock (:out-lock @state)]
    (locking lock
      (when @(:closed? @state)
        (throw (ex-info "the socket connection is closed"
                        {:type :kmet.app/socket-closed})))
      (try
        (let [out (:out @state)]
          (.write out (str (pr-str record) \newline))
          (.flush out))
        (catch Throwable t
          (transport-lost! state)
          (throw (ex-info "the socket write failed"
                          {:type :kmet.app/socket-write-failed}
                          t)))))))

(defn- invalid-command-response
  "The local failure response for a command that could not be projected to
   EDN. No line is written, so the connection stays open."
  [state command id error]
  (protocol/correlated
   (protocol/with-session
     (protocol/failure (protocol/edn-part (when (map? command) (:type command)))
                       (or (ex-message error) (str error)))
     (:session @state))
   id))

(defn- invoke-command!
  "Write projected COMMAND under ID and wait for its correlated response."
  [state command id]
  (let [answer (promise)
        ;; A dialog request has its own server-side deadline; a local command
        ;; timeout would abandon it and let the caller fall back to a second
        ;; dialog while the hub request stays pending.
        timeout (when-not (= :dialog (:type command))
                  (:command-timeout-ms @state))]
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

(defn- begin-attach!
  "Snapshot STATE for a possible refused attach, count it in flight and clear
   the receive ring for the new session."
  [state]
  (let [previous (select-keys @state [:session :records])]
    (swap! state update :attaching (fnil inc 0))
    (stream/reset-session! state)
    previous))

(defn- refuse-attach!
  "Restore STATE's previous attachment snapshot when RESPONSE refused it."
  [state previous response]
  (when (and (map? response) (false? (:success response)))
    (stream/restore-session! state previous)))

(defn- send-command!
  [state command]
  (let [id (or (protocol/edn-part (when (map? command) (:id command)))
               (str "cmd-" (random-uuid)))
        projected (try {:command (protocol/project-command command)}
                       (catch Throwable t {:error t}))
        attach? (contains? attach-commands (when (map? command) (:type command)))]
    (if-let [error (:error projected)]
      (invalid-command-response state command id error)
      (let [previous (when attach? (begin-attach! state))]
        (try
          (let [response (invoke-command! state (:command projected) id)]
            (when attach? (refuse-attach! state previous response))
            response)
          (finally
            (when attach?
              (swap! state update :attaching (fnil dec 0)))))))))

(defn- make-connection
  [state ready]
  {:id (:client-id ready)
   :protocol-version (:protocol-version ready)
   :capabilities (:client-capabilities ready)
   :send! (fn [command] (send-command! state command))
   :request! (fn [request]
               (let [payload (cond-> request (map? request) (dissoc :id))
                     response (try
                                (send-command! state {:type :dialog
                                                      :request payload})
                                (catch Throwable t
                                  (debug/log "socket request failed: " t)
                                  nil))]
                 (if (and (map? response) (:success response))
                   (get-in response [:data :value])
                   protocol/no-listener)))
   :records (fn [] (:records @state))
   :session (fn [] (:session @state))
   :subscribe! (fn
                 ([id listener] (stream/subscribe! state id listener false))
                 ([id listener {:keys [replay?]}]
                  (stream/subscribe! state id listener replay?)))
   :unsubscribe! (fn [id] (stream/unsubscribe! state id))
   :remote? true
   :replay-on-subscribe? true
   :ui! (fn [record]
          (when-let [session (:session @state)]
            (write-record! state {:type :ui
                                  :id (str "ui-" (random-uuid))
                                  :session session
                                  :record (protocol/project-ui-record record)}))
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
   attached TUI run's deferred row carries `:invocation`; `invocation-config`
   turns it into the target and auth defaults. `:connect!` takes optional auth
   fields (explicit run overrides), merged over the row's auth. An attach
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
        kmet-version (version/kmet-version)
        state (stream/state
               {:transport transport
                :in (:in transport)
                :out (:out transport)
                :out-lock (Object.)
                :closed? (atom false)
                :pending {}
                :attaching 0
                :ready ready
                :kmet-version kmet-version
                :command-timeout-ms command-timeout-ms})]
    (concurrent/spawn (fn [] (stream/listen! state)))
    (try
      (write-record! state (merge {:type :auth
                                   :token token
                                   :protocol-version protocol/protocol-version
                                   :kmet-version kmet-version
                                   :capabilities protocol/protocol-capabilities}
                                  auth))
      (concurrent/spawn (fn [] (read-loop! state)))
      (let [answer (deref ready connect-timeout-ms ::timeout)]
        (cond
          (= ::timeout answer)
          (throw (ex-info "the server did not answer the handshake"
                          {:type :kmet.app/socket-connect-timeout}))

          (instance? Throwable answer)
          (throw answer)

          (= :ready (:type answer))
          (if (or (nil? (:protocol-version answer))
                  (= protocol/protocol-version (:protocol-version answer)))
            (make-connection state answer)
            (throw (ex-info (str "the server speaks protocol version "
                                 (pr-str (:protocol-version answer))
                                 "; this client speaks "
                                 protocol/protocol-version)
                            {:type :kmet.app/socket-incompatible-version
                             :server-version (:protocol-version answer)
                             :protocol-version protocol/protocol-version})))

          :else
          (throw (ex-info (str "the server refused the connection: "
                               (pr-str answer))
                          {:type :kmet.app/socket-refused
                           :response answer}))))
      (catch Throwable t
        (close-transport! state)
        (throw t)))))
