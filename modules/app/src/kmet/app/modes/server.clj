(ns kmet.app.modes.server
  "Server mode as a row: the session protocol over a socket.

   A connection is a protocol client over the process's `:sessionRegistry`:
   the same EDN commands the in-process TUI uses. It authenticates first,
   creates, loads or attaches its own sessions, and receives the registry's
   stamped stream. Closing the socket detaches the client; the run survives.

   The transport rules live in `docs/serve.md`: the handshake and token, the
   auth world merged into `create-session`, the per-connection bounded lane and
   its `:stream-gap`, the session cap, the idle reaper, and the unix fallback."
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [kmet.app.client :as client]
            [kmet.app.config :as cfg]
            [kmet.app.extensions.core :as extensions]
            [kmet.app.invocation :as invocation]
            [kmet.app.modes.out :as out]
            [kmet.app.modes.rpc :as rpc]
            [kmet.app.packages :as packages]
            [kmet.app.permissions :as permissions]
            [kmet.app.protocol :as protocol]
            [kmet.app.ui :as ui]
            [kmet.app.ui-port :as ui-port]
            [kmet.host.concurrent :as concurrent]
            [kmet.srce.core :as srce]))

;; ── limits ────────────────────────────────────────────────────────────────

(def default-max-sessions
  "How many connections one server serves when `--max-sessions` names none."
  8)

(def default-queue-depth
  "Each wire's lane capacity when `--queue-depth` names none: about 256 records
   of headroom for a client that reads slowly."
  256)

(def default-idle-timeout
  "Seconds a connection may sit silent before the reaper releases it, when
   `--idle-timeout` names none."
  1800)

(defn- limits
  "CONFIG's transport limits, normalized: the connection cap (`0` is no cap),
   each wire's lane capacity, and the idle timeout in milliseconds (`0` disables
   the reaper)."
  [{:keys [max-sessions queue-depth idle-timeout]}]
  {:cap (let [n (long (or max-sessions default-max-sessions))]
          (when (pos? n) n))
   :depth (max 1 (long (or queue-depth default-queue-depth)))
   :idle-ms (long (* 1000 (max 0 (long (or idle-timeout default-idle-timeout)))))})

(def ^:private accept-retry-initial-ms
  "How long the accept loop waits after the first transient accept failure."
  100)

(def ^:private accept-retry-max-ms
  "The accept loop's backoff cap between transient accept failures."
  5000)

;; ── the wire ──────────────────────────────────────────────────────────────

(defn- log-conn!
  "Log through CONN's server log sink, when it has one."
  [conn level message t]
  (when-let [log! (:log! conn)]
    (log! level message t)))

(defn- session-lookup
  "CONN's attached session id as `{:ok? true :session id}` (id is nil when
   detached), or `{:ok? false}` when the lookup throws."
  [conn]
  (if-let [client @(:client conn)]
    (try
      {:ok? true :session ((:session client))}
      (catch Throwable t
        (log-conn! conn :warn "server: session lookup failed" t)
        {:ok? false}))
    {:ok? true :session nil}))

(defn- current-session
  "CONN's attached session id, or nil. The client value is set at
   authentication; the writer thread and the reader thread share this atom."
  [conn]
  (let [{:keys [ok? session]} (session-lookup conn)]
    (when ok? session)))

(defn- send!
  "RECORD on CONN's wire. The write is an **offer**, never a write: the lane is
   bounded and the writer thread is the only thread that touches the socket, so
   a run's thread can hand over a record for a client that stopped reading and
   go on with its turn."
  [conn record]
  (when-not @(:dead? conn)
    (concurrent/offer! (:outq conn) record))
  nil)

(defn- write-record!
  "CONN's writer puts RECORD on the socket; false when the socket is gone."
  [conn record]
  (try
    (out/record! (:out conn) record)
    true
    (catch Throwable t
      (reset! (:dead? conn) true)
      (log-conn! conn :debug "server: connection write failed" t)
      false)))

(defn- write-gap!
  "Announce the records the lane dropped since the previous take, as
   `:stream-gap`, so the client learns its stream has a hole instead of silently
   losing the middle of a message."
  [conn dropped]
  (if (zero? dropped)
    true
    (let [session (current-session conn)]
      (write-record! conn (cond-> {:type :stream-gap :dropped dropped}
                            (some? session) (assoc :session session))))))

(defn- write-records!
  "The one thread that writes CONN's socket, taking from its lane until the lane
   closes."
  [conn]
  (loop []
    (let [{:keys [value dropped]} (concurrent/take-dropped! (:outq conn))]
      (if (= concurrent/closed value)
        (do (try ((:close! conn))
                 (catch Throwable t
                   (log-conn! conn :debug "server: connection close failed" t)))
            nil)
        (when (and (write-gap! conn dropped)
                   (write-record! conn value))
          (recur))))))

;; ── dialogs ───────────────────────────────────────────────────────────────

(defn- serve-approvals
  "The `:mode-server-approvals` row: a run's `:ask` is the session registry's
   per-session question, broadcast to the session's subscribers. The registry
   owns the wait and the cancellation rule."
  [ctx _config]
  (let [registry (srce/get ctx :sessionRegistry)]
    (when-not (fn? (:ask! registry))
      (throw (ex-info "server approvals need the :sessionRegistry service"
                      {:type :kmet.app/incomplete-service
                       :missing :sessionRegistry})))
    (srce/provide! ctx :approvals
                   (permissions/approver (fn [run-ctx request]
                                           ((:ask! registry) run-ctx request)))
                   {:in (:parent ctx)})))

(srce/defplugin approvals
  {:name :mode-server-approvals
   :inject [:sessionRegistry]
   :provide #{:approvals}
   :apply serve-approvals})

(def default-ui-request-timeout-ms
  "How long a server-side extension dialog waits for the remote answer before
   taking the ABI's default."
  300000)

(defn- current-session-id
  "The session the current run belongs to, or nil outside a run."
  []
  (when-let [session-fn (:session extensions/*agent-context*)]
    (:id (session-fn))))

(defn- await-ui-answer
  "ANSWER's value, the request's ABI default on timeout or run cancellation."
  [answer timeout-ms request]
  (let [deadline (+ (concurrent/monotonic-ms) (long timeout-ms))
        signal (:signal request)
        default (extensions/ui-request-default (:kind request))]
    (loop []
      (cond
        (realized? answer) @answer
        (and signal @signal) default
        (>= (concurrent/monotonic-ms) deadline) default
        :else (do (Thread/sleep 20) (recur))))))

(defn- ui-request!
  "Ask the current run's session subscribers and wait for the dialog answer.
   The wait has a deadline and watches the run's cancel signal; an unanswered
   request takes the ABI default instead of parking the run forever and is
   cleared from the registry's pending map so a cancelled or timed-out dialog
   cannot retain its promise."
  [registry timeout-ms request]
  (let [session (current-session-id)
        request-id (or (:id request) (str "ui-" (random-uuid)))
        request (assoc request :id request-id)
        answer (when session ((:request! registry) session request))]
    (if answer
      (let [value (await-ui-answer answer timeout-ms request)]
        (when-not (realized? answer)
          (when-let [respond! (:respond! registry)]
            (try (respond! {:id request-id
                            :data {:cancelled true :value nil}})
                 (catch Throwable _ nil))))
        value)
      (extensions/ui-request-default (:kind request)))))

(defn- serve-ui
  "The `:mode-server-ui` row: extension dialogs in a run route to that run's
   session subscribers, and output-only UI calls become `:ui-request` records
   on the same stream. A dialog is the one a remote client must answer."
  [ctx config]
  (let [registry (srce/get ctx :sessionRegistry)]
    (when-not (fn? (:request! registry))
      (throw (ex-info "server UI dialogs need the :sessionRegistry service"
                      {:type :kmet.app/incomplete-service
                       :missing :sessionRegistry})))
    (let [output (ui-port/record-port
                  {}
                  (fn [record]
                    (when-let [session (current-session-id)]
                      (try ((:ui! registry) session record)
                           (catch Throwable t
                             (srce/log! ctx :warn
                                        "server: extension UI record not published" t))))))]
      (ui/provide! ctx :server
                   (assoc output
                          :kind :server
                          :render-tree (fn [_tree] nil)
                          :request! (fn [_ctx request]
                                      (ui-request! registry
                                                   (or (:request-timeout-ms config)
                                                       default-ui-request-timeout-ms)
                                                   request))
                          :capabilities #{:notify :set-status
                                          :set-widget :set-title})))))

(srce/defplugin server-ui
  {:name :mode-server-ui
   :inject [:sessionRegistry]
   :provide #{:ui}
   :apply serve-ui})

;; ── transports ────────────────────────────────────────────────────────────

(defn- warn!
  "A line on stderr: the mode's own diagnostic. stdout carries protocol records
   only (`kmet.app.modes.out`)."
  [message]
  (binding [*out* *err*]
    (println "Warning:" message)
    (flush)))

(defn- tcp-transport
  "A listener on TCP loopback — phase 1's remote scope is one host, so the
   socket is bound to `127.0.0.1` and never to every interface. While the
   listener is open an accept failure throws; after close, accept answers nil."
  [port]
  (let [socket (java.net.ServerSocket.)
        closed? (atom false)]
    (.bind socket (java.net.InetSocketAddress. "127.0.0.1" (int (or port 0))) 50)
    {:kind :tcp
     :port (.getLocalPort socket)
     :closed? (fn [] @closed?)
     :accept (fn []
               (try
                 (when-let [client (.accept socket)]
                   {:in (io/reader (.getInputStream client))
                    :out (io/writer (.getOutputStream client))
                    :close! (fn [] (try (.close client) (catch Exception _)))})
                 (catch Exception e
                   (if @closed? nil (throw e)))))
     :close! (fn []
               (reset! closed? true)
               (try (.close socket) (catch Exception _)))}))

(defn unix-sockets?
  "Can this host open a unix-domain socket? The check *is* the load of the
   namespace whose imports need the NIO unix API."
  []
  (try
    (boolean ((requiring-resolve 'kmet.app.modes.server-unix/available?)))
    (catch Throwable _ false)))

(defn- unix-transport
  [path]
  ((requiring-resolve 'kmet.app.modes.server-unix/open) path))

(defn- open-transport
  "The listening transport the invocation asks for: `--socket` where the host
   can serve one, TCP loopback otherwise (with the fallback said out loud)."
  [{:keys [socket port]}]
  (cond
    (nil? socket) (tcp-transport port)
    (unix-sockets?) (unix-transport socket)
    :else (do (warn! (str "--socket needs a host with unix-domain sockets; serving on TCP loopback instead"
                          " (--port " (or port 0) ")"))
              (tcp-transport port))))

;; ── a connection ──────────────────────────────────────────────────────────

(defn- release-inbound!
  "Release one slot of CONN's inbound command budget."
  [conn]
  (swap! (:in-flight conn) (fn [n] (max 0 (dec n))))
  nil)

(defn- acquire-inbound!
  "Take one slot of CONN's inbound budget, waiting while the connection is
   at its limit. Stops when the connection was released, so a closed socket
   never leaves its reader parked."
  [conn]
  (let [in-flight (:in-flight conn)
        limit (:inbound-limit conn)]
    (loop []
      (let [n @in-flight]
        (cond
          @(:released? conn) false
          (< n limit) (if (compare-and-set! in-flight n (inc n))
                        true
                        (recur))
          :else (do (Thread/sleep 5) (recur)))))))

(defn- read-lines!
  "Hand CONN's lines to the server's queue until the socket closes. This is the
   thread the queue exists for: it parks in `readLine` and never touches the
   kernel. The inbound budget pauses it when the connection already has
   LIMIT lines/commands outstanding, applying backpressure instead of growing
   the queue without bound."
  [q conn]
  (try
    (with-open [rdr (:in conn)]
      (loop []
        (when-let [line (.readLine rdr)]
          (when (acquire-inbound! conn)
            (if (concurrent/put! q {:op :line :conn conn :line line})
              (recur)
              (do (release-inbound! conn)
                  nil))))))
    (catch Throwable t
      (log-conn! conn :warn "server: connection read failed" t)))
  (concurrent/put! q {:op :close :conn conn})
  nil)

(defn- connection
  "The server's view of one accepted client: the transport's streams and close,
   its lane, the writer thread that drains it, and the clock the reaper reads.
   The client value comes at authentication; the writer and the event listener
   hold this map from before it exists, so the value is shared through an
   atom."
  [accepted depth log!]
  (let [conn (assoc accepted
                    :id (str (random-uuid))
                    :log! log!
                    :dead? (atom false)
                    :released? (atom false)
                    :client (atom nil)
                    :world (atom nil)
                    :commands (concurrent/queue)
                    :outq (concurrent/bounded-queue depth)
                    :inbound-limit (max 1 (long depth))
                    :in-flight (atom 0)
                    :last-seen (atom (concurrent/monotonic-ms)))]
    (concurrent/spawn (fn [] (write-records! conn)))
    conn))

(defn- refuse!
  "Answer RECORD on CONN's wire and end it: the lane closes, so the writer
   finishes what it has and closes the socket."
  [server conn record]
  (send! conn record)
  (concurrent/close! (:commands conn))
  (concurrent/close! (:outq conn))
  (swap! (:conns server) dissoc (:id conn))
  nil)

(defn- absolute-cwd!
  "AUTH's `:cwd`, absolutized, or nil when it named none. A cwd that is not a
   directory is refused by name."
  [auth]
  (when-let [cwd (:cwd auth)]
    (when-not (and (string? cwd)
                   (fs/directory? cwd))
      (throw (ex-info (str "a connection's :cwd must be an existing directory: "
                           (pr-str cwd))
                      {:type :kmet.app/bad-connection-cwd :cwd cwd})))
    (str (fs/absolutize cwd))))

(defn- auth-world
  "The session creation defaults CONN's AUTH record brings. The invocation's
   run overrides are the base; the connection's full loaded `:config` is
   merged over the process settings, and its `:cwd` is absolutized. The
   client's own `create-session` command may override any field."
  [server auth]
  (let [config (:config auth)]
    (when (and (some? config) (not (map? config)))
      (throw (ex-info "a connection's :config is a map of settings overrides"
                      {:type :kmet.app/bad-connection-config :config config})))
    (let [settings (merge (:settings server) config)
          create-opts (cond-> (merge (:create-opts server) (invocation/create-opts auth))
                        config (assoc :config settings))]
      {:cwd (absolute-cwd! auth)
       :dir (or (:session-dir create-opts)
                (cfg/get-session-dir settings))
       :create-opts create-opts})))

(defn- apply-world
  "COMMAND with CONN's auth defaults under it when it creates, starts or
   resolves a session, and with the server's session root under a rename or
   delete. The command's own fields win otherwise: a remote client that names
   its world keeps it."
  [conn command]
  (if (map? command)
    (let [{:keys [cwd dir create-opts]} @(:world conn)
          type (:type command)
          create? (= :create-session type)]
      (cond-> command
        (and (= :resolve-session type)
             (nil? (:base-dir command))
             (some? dir)) (assoc :base-dir dir)
        ;; the session-admin operations write/delete on disk: the server's
        ;; session root decides what they may touch, never the client
        (and (#{:rename-session :delete-session} type)
             (some? dir)) (assoc :base-dir dir)
        (and (= :list-sessions type)
             (nil? (:dir command))
             (some? dir)) (assoc :dir dir)
        (and create? (nil? (:cwd command)) (some? cwd)) (assoc :cwd cwd)
        (and create? (nil? (:dir command)) (some? dir)) (assoc :dir dir)
        (and (#{:create-session :new-session} type)
             (some? create-opts)) (assoc :create-opts
                                         (merge create-opts (:create-opts command)))))
    command))

(defn- detach-client!
  [server conn]
  (when-let [client @(:client conn)]
    (try ((:close! client))
         (catch Throwable t
           (srce/log! (:scope server) :error "connection client detach failed" t)))))

(defn- release-connection!
  "Release CONN once: detach its client, close its lanes and socket. Runs on
   the connection's own worker when commands are in flight, so a close cannot
   race a session move that is still attaching."
  [server conn]
  (when (compare-and-set! (:released? conn) false true)
    (reset! (:dead? conn) true)
    (swap! (:conns server) dissoc (:id conn))
    (detach-client! server conn)
    (concurrent/close! (:commands conn))
    (concurrent/close! (:outq conn))
    ;; the lane's writer closes the socket when it drains, but a writer parked in
    ;; a write to a client that stopped reading would never get there
    (try ((:close! conn))
         (catch Throwable t
           (log-conn! conn :debug "server: connection close failed" t))))
  nil)

(defn- execute-command!
  [server conn command]
  (when-let [client @(:client conn)]
    (try ((:send! client) (apply-world conn command))
         (catch Throwable t
           (srce/log! (:scope server) :error "server command failed" t)))))

(defn- run-commands!
  "Serve CONN's commands serially. One connection's blocking command (a
   branch summary, a session move waiting for settle) does not stop another
   connection's commands."
  [server conn]
  (loop []
    (let [item (concurrent/take! (:commands conn))]
      (if (or (= concurrent/closed item) (= :close item))
        (release-connection! server conn)
        (do (execute-command! server conn item)
            (release-inbound! conn)
            (recur))))))

(defn- authenticate!
  "CONN's first record: an `:auth` carrying the process's token creates the
   protocol client and answers `:ready`; every other first record is a refusal
   and a close."
  [server conn command]
  (cond
    (not= :auth (:type command))
    (refuse! server conn
             {:type :error
              :error (str "authenticate first: send {:type :auth :token …}"
                          " as this connection's first record")})

    (not= (:token server) (:token command))
    (do
      (srce/log! (:scope server) :warn "a connection presented an unknown token"
                 {:connection (:id conn)})
      (refuse! server conn {:type :error :error "authentication failed"}))

    :else
    (try
      (let [client ((:connect! (client/service (:registry server))))]
        ((:subscribe! client) "server" (fn [record] (send! conn record)))
        (reset! (:client conn) client)
        (reset! (:world conn) (auth-world server command))
        (swap! (:conns server) assoc (:id conn) conn)
        (concurrent/spawn (fn [] (run-commands! server conn)))
        (send! conn {:type :ready :client-id (:id client)})
        conn)
      (catch Throwable t
        (refuse! server conn
                 {:type :error
                  :error (str "cannot create a client for this connection: "
                              (or (ex-message t) (str t)))})))))

(defn- open-connection!
  "A freshly accepted socket: refused when the server is at its session cap,
   otherwise announced with its `:hello` and left to authenticate."
  [server conn]
  (if (and (:max-sessions server)
           (>= (count @(:conns server)) (:max-sessions server)))
    (refuse! server conn
             {:type :error
              :error (str "this server serves " (:max-sessions server)
                          " session" (when (not= 1 (:max-sessions server)) "s")
                          "; all of them are in use")})
    (do
      (swap! (:conns server) assoc (:id conn) conn)
      (send! conn (cond-> {:type :hello :auth-required true}
                    (:transport server) (assoc :transport (:transport server))
                    (:port server) (assoc :port (:port server))
                    (:socket server) (assoc :socket (:socket server))))
      nil)))

(defn- serve-line!
  "One line from a known connection. Before `:ready` only an `:auth` is
   served; after it every record is one of the protocol clients' commands.
   A line not turned into a queued command releases its inbound slot here;
   `run-commands!` releases it after a queued command finishes."
  [server conn line]
  (let [{:keys [command error]} (protocol/parse-line line)]
    (cond
      error (do (send! conn (protocol/parse-failure error))
                (release-inbound! conn))

      (nil? @(:client conn)) (do (authenticate! server conn command)
                                 (release-inbound! conn))

      (concurrent/put! (:commands conn) command) nil
      :else (release-inbound! conn)))
  nil)

(defn- close-connection!
  "Forget CONN now and let its worker release it after the command in flight.
   The client detaches immediately: a run waiting on the client's answer must
   not wait behind the command that is parked. A connection with no client (or
   no worker) is released here."
  [conn server]
  (swap! (:conns server) dissoc (:id conn))
  (detach-client! server conn)
  (if (and (some? @(:client conn))
           (not @(:released? conn))
           (concurrent/put! (:commands conn) :close))
    nil
    (release-connection! server conn)))

;; ── the reaper ────────────────────────────────────────────────────────────

(defn- session-busy?
  "True when SESSION's registry state says a run or compaction is active. A
   state lookup that throws counts as busy, so the reaper does not drop a
   connection whose work it could not check."
  [server session]
  (try
    (let [state ((:state (:registry server)) session)]
      (boolean (or (:turn-running? state) (:compacting? state))))
    (catch Throwable t
      (srce/log! (:scope server) :warn
                 "server: session state lookup failed during idle reap" t)
      true)))

(defn- idle?
  "Has CONN been silent past the idle timeout, with no work of its own that a
   human is waiting on? A run or a compaction keeps its connection alive, and a
   failed session or state lookup is treated as busy rather than reaped."
  [server conn now]
  (and (pos? (:idle-timeout-ms server))
       (>= (- now @(:last-seen conn)) (:idle-timeout-ms server))
       (let [{:keys [ok? session]} (session-lookup conn)]
         (cond
           (not ok?) false
           (nil? session) true
           :else (not (session-busy? server session))))))

(defn- reap-idle!
  "Close every connection that has been silent past the timeout, then let the
   session registry dispose the detached agents it can reap."
  [server]
  (let [now (concurrent/monotonic-ms)]
    (doseq [conn (vals @(:conns server))
            :when (idle? server conn now)]
      (srce/log! (:scope server) :info "reaping an idle connection"
                 {:connection (:id conn) :idle-ms (- now @(:last-seen conn))})
      (close-connection! conn server))
    ((:reap! (:registry server)) (:idle-timeout-ms server))
    nil))

(defn- reap-idle-connections!
  "One thread that asks the server thread to reap, every slice. It exits when
   the server's queue closes."
  [q idle-ms]
  (let [slice (max 50 (min 1000 (quot idle-ms 4)))]
    (loop []
      (Thread/sleep (long slice))
      (when (concurrent/put! q {:op :reap})
        (recur)))))

;; ── the server thread ─────────────────────────────────────────────────────

(defn- serve-item!
  "One work item, answered. A connection whose creation failed is answered with
   the failure and forgotten: the server lives on."
  [server {:keys [op conn line]}]
  (let [known (get @(:conns server) (:id conn))]
    (case op
      :open (open-connection! server conn)

      ;; a line from a connection the server already released is dropped
      :line (if known
              (do (reset! (:last-seen known) (concurrent/monotonic-ms))
                  (serve-line! server known line))
              (release-inbound! conn))

      :close (when known (close-connection! known server))

      :reap (reap-idle! server))
    nil))

(defn- serve-connections!
  "The server thread: the queue's one consumer. Runs until the queue closes,
   then releases what it still holds."
  [server]
  (loop []
    (let [item (concurrent/take! (:q server))]
      (if (= concurrent/closed item)
        (doseq [conn (vals @(:conns server))] (close-connection! conn server))
        (do (try
              (serve-item! server item)
              (catch Throwable t
                (srce/log! (:scope server) :error "server connection work failed" t)))
            (recur))))))

;; ── the accept loop ───────────────────────────────────────────────────────

(defn- accept-connections!
  "Accept until the listener closes. A transient accept failure is logged and
   retried with backoff, so a momentary OS error does not leave a running
   server without a listener. A fatal failure is logged and closes the queue
   and listener. Each connection is announced to the server thread and given a
   writer and a reader thread of its own."
  [transport q depth log!]
  (loop [retry-ms accept-retry-initial-ms]
    (let [outcome (try
                    {:accepted ((:accept transport))}
                    (catch Exception e {:error e})
                    (catch Throwable t {:fatal t}))]
      (cond
        (:fatal outcome)
        (do (log! :error "server: accept failed; stopping the listener" (:fatal outcome))
            (concurrent/close! q)
            (when-let [close! (:close! transport)]
              (try (close!) (catch Exception _ nil)))
            nil)

        (:error outcome)
        (if (and (:closed? transport) ((:closed? transport)))
          nil
          (do (log! :error "server: accept failed; retrying" (:error outcome))
              (try (Thread/sleep (long retry-ms))
                   (catch InterruptedException _ nil))
              (recur (min accept-retry-max-ms (* 2 retry-ms)))))

        (nil? (:accepted outcome)) nil

        :else
        (let [conn (connection (:accepted outcome) depth log!)]
          (if (concurrent/put! q {:op :open :conn conn})
            (do (concurrent/spawn (fn [] (read-lines! q conn)))
                (recur accept-retry-initial-ms))
            (do (concurrent/close! (:commands conn))
                (concurrent/close! (:outq conn))
                (try ((:close! conn)) (catch Throwable _ nil)))))))))

;; ── supervision ───────────────────────────────────────────────────────────

(defn- supervise
  "Serve until IN closes — how a parent process stops a server — then end the
   queue (the server thread releases the connections it still holds) and close
   the socket."
  [in transport q server-thread]
  (try
    (with-open [rdr (io/reader in)]
      (loop [] (when (.readLine rdr) (recur))))
    (catch Throwable _))
  (concurrent/close! q)
  (try ((:close! transport)) (catch Throwable _))
  (try (.join ^Thread server-thread 10000) (catch Throwable _))
  0)

;; ── the row ───────────────────────────────────────────────────────────────

(defn- serve
  "The `:mode-server` row's apply: load the process's resources, open the
   socket, announce it with the token, start the server and accept threads,
   then serve until stdin closes.

   The process's skills and prompt templates load before any connection can
   create a session, so its system prompt, expansion chain and `get-commands`
   see them.

   A mode runs only when the entry point hands it somewhere to report
   (`:on-result`): `--dump-state` mounts this row without one, and a diagnostic
   mount must prove the row composes without opening a socket."
  [ctx config]
  (let [scope (:parent ctx)
        registry (srce/get ctx :sessionRegistry)
        {:keys [on-result port socket token]} config]
    (when on-result
      (let [_ (packages/load-resources!)
            _ (rpc/register-commands! scope)
            generated-token (nil? token)
            token (or token (str (random-uuid)))
            {:keys [cap depth idle-ms]} (limits config)
            transport (open-transport {:socket socket :port port})
            q (concurrent/queue)
            log! (fn [level message t]
                   (srce/log! scope level message t))
            server {:q q
                    :registry registry
                    :scope scope
                    :transport (:kind transport)
                    :port (:port transport)
                    :socket (:socket transport)
                    :token token
                    :max-sessions cap
                    :idle-timeout-ms idle-ms
                    :create-opts (invocation/create-opts config)
                    :settings (or (:config config) (cfg/load-config))
                    :conns (atom {})}
            server-thread (concurrent/spawn (fn [] (serve-connections! server)))
            in *in*]
        (out/record! *out* (cond-> {:type :listening
                                    :transport (:kind transport)
                                    :max-sessions (or cap 0)
                                    :idle-timeout (quot idle-ms 1000)}
                             generated-token (assoc :token token)
                             (:port transport) (assoc :port (:port transport))
                             (:socket transport) (assoc :socket (:socket transport))))
        (concurrent/spawn (fn [] (accept-connections! transport q depth log!)))
        (when (pos? idle-ms)
          (concurrent/spawn (fn [] (reap-idle-connections! q idle-ms))))
        (future
          (on-result {:exit (supervise in transport q server-thread)}))
        (fn []
          (concurrent/close! q)
          (try ((:close! transport)) (catch Throwable _))
          nil)))))

(srce/defplugin plugin
  {:name :mode-server
   :inject [:sessionRegistry]
   :apply serve})
