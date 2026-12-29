(ns kmet.app.modes.server
  "Server mode as a row: the session protocol over a socket.

   A connection is a protocol client over the process's `:sessionRegistry`:
   the same EDN commands the in-process TUI uses. It authenticates first,
   creates, loads or attaches its own sessions, and receives the registry's
   stamped stream. Closing the socket detaches the client; the run survives.

   The transport rules live in `docs/serve.md`: the handshake and token, the
   auth world merged into `create-session`, the per-connection bounded lane and
   its `:stream-gap`, the session cap, the idle reaper, and the unix fallback."
  (:require [clojure.java.io :as io]
            [kmet.app.client :as client]
            [kmet.app.client.world :as world]
            [kmet.app.commands.builtins :as builtins]
            [kmet.app.config :as cfg]
            [kmet.app.invocation :as invocation]
            [kmet.app.modes.out :as out]
            [kmet.app.modes.rpc :as rpc]
            [kmet.app.packages :as packages]
            [kmet.app.protocol :as protocol]
            [kmet.app.version :as version]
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
  "RECORD on CONN's wire after projecting it to EDN. The write is an **offer**,
   never a write: the lane is bounded and the writer thread is the only thread
   that touches the socket, so a run's thread can hand over a record for a
   client that stopped reading and go on with its turn. A non-EDN command
   response is replaced by an EDN failure by `protocol/outbound-record`; any
   other record that cannot cross is dropped, never written as an unreadable
   line or allowed to tear the connection down."
  [conn record]
  (when-not @(:dead? conn)
    (if-let [record (protocol/outbound-record record)]
      (concurrent/offer! (:outq conn) record)
      (log-conn! conn :warn "server: dropping a non-EDN stream record" nil)))
  nil)

(defn- write-record!
  "CONN's writer puts RECORD on the socket; false when the socket is gone. The
   record is projected to EDN here too: a record that cannot cross is skipped
   rather than written as an unreadable line or closing a healthy connection."
  [conn record]
  (try
    (if-let [record (protocol/wire-record record)]
      (do (out/record! (:out conn) record)
          true)
      (do (log-conn! conn :warn "server: skipped a non-EDN record before writing" nil)
          true))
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
   thread the queue exists for: it parks in a read and never touches the kernel.
   The inbound budget pauses it when the connection already has LIMIT
   lines/commands outstanding, applying backpressure instead of growing the
   queue without bound; a line over `protocol/max-line-bytes` is discarded and
   answered without closing the connection."
  [q conn]
  (try
    (with-open [rdr (:in conn)]
      (loop []
        (let [outcome (protocol/read-line-bounded rdr protocol/max-line-bytes)]
          (cond
            (:error outcome)
            (do (protocol/discard-line rdr)
                (send! conn (protocol/failure
                             :parse
                             (str "line exceeds max-line-bytes ("
                                  protocol/max-line-bytes ")")))
                (recur))

            (some? (:line outcome))
            (when (acquire-inbound! conn)
              (if (concurrent/put! q {:op :line :conn conn :line (:line outcome)})
                (recur)
                (do (release-inbound! conn)
                    nil)))

            :else nil))))
    (catch Throwable t
      (log-conn! conn :warn "server: connection read failed" t)))
  (concurrent/put! q {:op :close :conn conn})
  nil)

(def ^:private cancel-commands
  "Commands that cancel or answer in-flight work. They run on their own lane,
   so `:abort-branch-summary` reaches a running `:branch-summary` and a
   `:respond` is never parked behind the command it answers."
  #{:abort :abort-bash :abort-branch-summary :abort-compaction :clear-queues
    :clear-compaction-queue :respond :detach})

(def ^:private control-commands
  "Session-binding and session-moving commands. They run on their own lane so
   an attach or session move does not queue behind a blocking command."
  #{:create-session :load-session :resolve-session :attach :new-session
    :switch-session :import-session :fork :clone :branch-session})

(defn- command-lane
  "The lane COMMAND is served on: cancels and responses, session controls, or
   the connection's serial command worker."
  [command]
  (let [type (:type command)]
    (cond
      (contains? cancel-commands type) :cancels
      (contains? control-commands type) :controls
      :else :commands)))

(defn- lane-queue
  [conn lane]
  (get-in conn [:lanes lane]))

(defn- close-lanes!
  "Close every command lane. Buffered commands stay readable but a closing
   connection skips them; each worker releases its inbound slot as it drains."
  [conn]
  (doseq [q (vals (:lanes conn))]
    (concurrent/close! q))
  nil)

(defn- connection
  "The server's view of one accepted client: the transport's streams and close,
   its three command lanes (serial, session controls, cancellation/response),
   the writer thread that drains its wire, and the clock the reaper reads. The
   client value comes at authentication; the writer and the event listener hold
   this map from before it exists, so the value is shared through an atom."
  [accepted depth log!]
  (let [conn (assoc accepted
                    :id (str (random-uuid))
                    :log! log!
                    :dead? (atom false)
                    :released? (atom false)
                    :client (atom nil)
                    :world (atom nil)
                    :interactive? (atom false)
                    :client-capabilities (atom nil)
                    :closing? (atom false)
                    :workers (atom 0)
                    :lanes {:commands (concurrent/queue)
                            :controls (concurrent/queue)
                            :cancels (concurrent/queue)}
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
  (close-lanes! conn)
  (concurrent/close! (:outq conn))
  (swap! (:conns server) dissoc (:id conn))
  nil)

(defn- detach-client!
  [server conn]
  (when-let [client @(:client conn)]
    (try ((:close! client))
         (catch Throwable t
           (srce/log! (:scope server) :error "connection client detach failed" t)))))

(defn- release-connection!
  "Release CONN once: detach its client, close its lanes and socket. Runs on
   the connection's last worker, so a close cannot race a command still using
   the client."
  [server conn]
  (when (compare-and-set! (:released? conn) false true)
    (reset! (:dead? conn) true)
    (swap! (:conns server) dissoc (:id conn))
    (detach-client! server conn)
    (close-lanes! conn)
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
    (try ((:send! client) command)
         (catch Throwable t
           (srce/log! (:scope server) :error "server command failed" t)))))

(defn- finish-lane!
  "One worker is done; the last worker releases CONN."
  [server conn]
  (when (zero? (swap! (:workers conn) dec))
    (release-connection! server conn)))

(defn- run-lane!
  "Serve CONN's LANE serially. The three lanes are independent: a blocking
   serial command does not stop cancellation, response or session-move
   controls. A closing connection drops queued commands; each still releases
   the inbound slot it took."
  [server conn lane]
  (loop []
    (let [item (concurrent/take! (lane-queue conn lane))]
      (if (= concurrent/closed item)
        (finish-lane! server conn)
        (do
          (when-not @(:closing? conn)
            (execute-command! server conn item))
          (release-inbound! conn)
          (recur))))))

(defn- server-limits
  [server]
  (protocol/limits {:max-in-flight-commands (:queue-depth server)}))

(defn- handshake-error
  "The refusal message for AUTH's version or capabilities, or nil when the
   handshake is acceptable. The exact build version is required on both sides:
   a missing or mismatched `:kmet-version` is refused with no compatibility
   shim."
  [server command]
  (let [protocol-version (or (:protocol-version command) protocol/protocol-version)
        kmet-version (:kmet-version command)
        expected (:kmet-version server)
        requested (:capabilities command)]
    (cond
      (not (and (string? kmet-version) (seq kmet-version)))
      ":auth requires the exact string :kmet-version"

      (not= kmet-version expected)
      (str "incompatible kmet version " (pr-str kmet-version)
           "; this build is " (pr-str expected))

      (not= protocol-version protocol/protocol-version)
      (str "unsupported protocol version " (pr-str protocol-version)
           "; this server speaks " protocol/protocol-version)

      (and (some? requested)
           (not (and (set? requested) (every? keyword? requested))))
      "auth :capabilities must be a set of keywords")))

(defn- authenticate!
  "CONN's first record: an `:auth` carrying the process's token creates the
   protocol client and answers `:ready`; every other first record is a refusal
   and a close. The auth record's `:interactive?` marks a human-attended client
   the idle reaper leaves alone."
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
    (if-let [error (handshake-error server command)]
      (refuse! server conn {:type :error :error error})
      (let [requested (:capabilities command)]
        (try
          (let [world (world/auth-world {:settings (:settings server)
                                         :create-opts (:create-opts server)}
                                        command)
                client ((:connect! (client/service (:registry server))))
                accepted (if (some? requested)
                           (set (filter protocol/protocol-capabilities requested))
                           protocol/protocol-capabilities)]
            (when-let [set-world! (:set-world! client)]
              (set-world! world))
            ((:subscribe! client) "server" (fn [record] (send! conn record)))
            (reset! (:client conn) client)
            (reset! (:client-capabilities conn) accepted)
            (reset! (:world conn) world)
            (reset! (:interactive? conn) (true? (:interactive? command)))
            (swap! (:conns server) assoc (:id conn) conn)
            (swap! (:workers conn) + (count (:lanes conn)))
            (doseq [lane (keys (:lanes conn))]
              (concurrent/spawn (fn [] (run-lane! server conn lane))))
            (send! conn {:type :ready
                         :client-id (:id client)
                         :protocol-version protocol/protocol-version
                         :kmet-version (:kmet-version server)
                         :capabilities protocol/protocol-capabilities
                         :client-capabilities accepted
                         :limits (server-limits server)})
            conn)
          (catch Throwable t
            (refuse! server conn
                     {:type :error
                      :error (str "cannot create a client for this connection: "
                                  (or (ex-message t) (str t)))})))))))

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
      (send! conn (cond-> {:type :hello
                           :auth-required true
                           :protocol-version protocol/protocol-version
                           :kmet-version (:kmet-version server)
                           :capabilities protocol/protocol-capabilities
                           :limits (server-limits server)}
                    (:transport server) (assoc :transport (:transport server))
                    (:port server) (assoc :port (:port server))
                    (:socket server) (assoc :socket (:socket server))))
      nil)))

(defn- serve-line!
  "One line from a known connection. Before `:ready` only an `:auth` is
   served; after it every record is one of the protocol clients' commands,
   queued on the lane its type names. A line not turned into a queued command
   releases its inbound slot here; `run-lane!` releases it after a queued
   command finishes."
  [server conn line]
  (let [{:keys [command error]} (protocol/parse-line line)
        shape-error (when-not error
                      (try
                        (protocol/project-command command)
                        nil
                        (catch Throwable t (ex-message t))))]
    (cond
      error (do (send! conn (protocol/parse-failure error))
                (release-inbound! conn))

      shape-error
      (do (send! conn (protocol/failure-response
                       (when (map? command) (:type command))
                       (when (map? command) (:id command))
                       (when (map? command) (:session command))
                       shape-error))
          (release-inbound! conn))

      (nil? @(:client conn)) (do (authenticate! server conn command)
                                 (release-inbound! conn))

      (concurrent/put! (lane-queue conn (command-lane command)) command) nil
      :else (release-inbound! conn)))
  nil)

(defn- close-connection!
  "Forget CONN now and end its lanes. The client detaches immediately, which
   cancels its in-flight blocking work so a worker waiting on it finishes;
   the last worker then releases the connection. A connection with no worker is
   released here."
  [conn server]
  (swap! (:conns server) dissoc (:id conn))
  (reset! (:closing? conn) true)
  (detach-client! server conn)
  (if (pos? @(:workers conn))
    (close-lanes! conn)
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
   human is waiting on? An `:interactive?` client is never reaped, a run or a
   compaction keeps its connection alive, and a failed session or state lookup
   is treated as busy rather than reaped."
  [server conn now]
  (and (pos? (:idle-timeout-ms server))
       (not (true? (some-> (:interactive? conn) deref)))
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
            (do (close-lanes! conn)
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

   The user-scope skills and prompt templates load before any connection can
   create a session; each session's world derives its cwd's project resources,
   so its system prompt, expansion chain and `get-commands` see them.

   Each session's front-end surface is the hub UI provider's port, published
   on the session handle when its agent is created, so an extension dialog or
   output call travels that session's stream without a process-wide binding.

   A mode runs only when the entry point hands it somewhere to report
   (`:on-result`): `--dump-state` mounts this row without one, and a diagnostic
   mount must prove the row composes without opening a socket."
  [ctx config]
  (let [scope (:parent ctx)
        registry (srce/get ctx :sessionRegistry)
        {:keys [on-result port socket token]} config]
    (when on-result
      (let [_ (packages/load-global-resources!)
            _ (rpc/register-commands! scope)
            _ (builtins/register-hub-commands!)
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
                    :kmet-version (version/kmet-version)
                    :max-sessions cap
                    :queue-depth depth
                    :idle-timeout-ms idle-ms
                    :create-opts (invocation/create-opts config)
                    :settings (or (cfg/load-config :project-settings? false
                                                   :side-effects? false)
                                  (:config config))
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
   :inject [:sessionRegistry :ui]
   :apply serve})
