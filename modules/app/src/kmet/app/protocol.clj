(ns kmet.app.protocol
  "The transport-neutral shape of kmet's EDN protocol.

   A command is one EDN map with a `:type` and an optional `:id` the matching
   response repeats. A response is `{:type :response :command ... :success ...}`
   and carries the request's id when it had one. A run is a stream of event
   records, each the wire projection of a session event (`kmet.app.wire`).

   The rpc and server rows are transports over this namespace: they parse a
   line here and build their answers here; the rpc row supplies the handler
   table the server reuses. Delivery stays theirs — the rpc row writes to
   stdout, a server connection to its bounded wire.

   **Session addressing is the target shape.** A session command carries
   `:session`; every session-stream record carries `:session` plus the
   session's monotonic `:seq`, while a command response is a connection
   record that names its session but is never replayed. The server row serves
   this shape through the session registry; the rpc row remains
   connection-scoped (one agent per process) and adds no `:seq`. The skeleton
   and its conformance client pin the shape both consume; `docs/serve.md`
   owns the connection rules.

   **Handshake and bounds.** `:hello`/`:ready` advertise `protocol-version`,
   capabilities and `:limits`; `:auth` may offer a version and client
   capabilities (unknown capabilities and record types are tolerated). Known
   record shapes are validated by `project-record`, and `read-line-bounded` /
   `encoded-line-size` enforce the advertised line and record bounds."
  (:require [clojure.edn :as edn]))

(def protocol-version
  "The protocol version this build speaks. A server advertises it in `:hello`
   and `:ready`; a client may send it in `:auth` and an incompatible value is
   refused."
  1)

(def max-line-bytes
  "The largest inbound protocol line (in UTF-8 bytes) a connection accepts.
   The server and the socket client advertise the same bound in their
   handshakes and stop reading a line past it."
  8388608)

(def max-record-bytes
  "The largest projected record (in UTF-8 bytes) either side puts on a wire.
   A response that exceeds it becomes a correlated failure response; any other
   record is dropped rather than written unbounded."
  8388608)

(def max-pending-requests
  "How many unanswered approval/UI requests one session keeps pending. A
   request past the bound is refused (the approval policy's no-approver answer
   or the UI default) instead of growing the pending map without bound."
  128)

(def dialog-kinds
  "The UI request kinds a dialog can carry: confirm, select, input, editor and
   the ABI's custom default. Unknown kinds are invalid; every answer uses the
   kind's default when unanswered."
  #{:confirm :select :input :editor :custom})

(def protocol-capabilities
  "Protocol features a peer advertises. Unknown capabilities are ignored, so a
   newer peer can add one without breaking an older reader."
  #{:session-stream :ui-request :ui-output :ui-state :approvals
    :extension-commands})

(defn limits
  "The protocol limits a peer advertises in its handshake. MAX-IN-FLIGHT-COMMANDS
   is the connection's concurrency bound; the rest are protocol constants."
  [{:keys [max-in-flight-commands]
    :or {max-in-flight-commands 256}}]
  {:max-line-bytes max-line-bytes
   :max-record-bytes max-record-bytes
   :max-pending-requests max-pending-requests
   :max-in-flight-commands (long max-in-flight-commands)})

(defn- utf8-char-bytes
  "The UTF-8 byte length of one UTF-16 code unit, conservatively (a surrogate
   pair counts as six rather than four — still a bound)."
  [c]
  (cond
    (< c 0x80) 1
    (< c 0x800) 2
    (< c 0x10000) 3
    :else 4))

(defn- utf8-size
  [s]
  (reduce (fn [n c] (+ n (utf8-char-bytes (int c)))) 0 s))

(defn- line-too-long [max-bytes]
  {:error :line-too-long :max-bytes max-bytes})

(defn- append-cr!
  "Append a pending CR when it fits MAX-BYTES; returns the new byte count."
  [^StringBuilder sb bytes max-bytes]
  (let [n (inc bytes)]
    (when (<= n max-bytes)
      (.append sb \return)
      n)))

(defn- append-line-char!
  "Append C and return the new UTF-8 byte count, or nil past MAX-BYTES."
  [^StringBuilder sb c bytes max-bytes]
  (let [n (+ bytes (utf8-char-bytes c))]
    (when (<= n max-bytes)
      (.append sb (char c))
      n)))

(defn read-line-bounded
  "Read one LF-terminated line from RDR with at most MAX-BYTES UTF-8 bytes.
   Returns nil at EOF with nothing read, `{:line s}` for a line, or
   `{:error :line-too-long :max-bytes n}` when the bound is crossed. A CR
   immediately before LF is dropped, matching a buffered line reader; any
   other CR is line content and counts toward the bound."
  [rdr max-bytes]
  (let [sb (StringBuilder.)]
    (loop [bytes 0 cr? false]
      (let [c (.read rdr)]
        (cond
          (neg? c)
          (if cr?
            (if (append-cr! sb bytes max-bytes)
              {:line (str sb)}
              (line-too-long max-bytes))
            (when (pos? (.length sb)) {:line (str sb)}))

          (= c 10) {:line (str sb)}

          (= c 13)
          (if cr?
            (if-let [n (append-cr! sb bytes max-bytes)]
              (recur n true)
              (line-too-long max-bytes))
            (recur bytes true))

          :else
          (let [flushed (if cr?
                          (append-cr! sb bytes max-bytes)
                          bytes)]
            (if flushed
              (if-let [n (append-line-char! sb c flushed max-bytes)]
                (recur n false)
                (line-too-long max-bytes))
              (line-too-long max-bytes))))))))

(defn encoded-line-size
  "UTF-8 byte size of RECORD as one newline-terminated protocol line."
  [record]
  (utf8-size (str (pr-str record) \newline)))

(defn discard-line
  "Read and discard RDR until the next newline or EOF, without buffering."
  [rdr]
  (loop []
    (let [c (.read rdr)]
      (cond
        (neg? c) nil
        (= c 10) nil
        :else (recur)))))

(defn- record-too-large!
  [record]
  (when (> (utf8-size (pr-str record)) max-record-bytes)
    (throw (ex-info (str "record exceeds max-record-bytes (" max-record-bytes ")")
                    {:type ::record-too-large
                     :max-record-bytes max-record-bytes}))))

(defn- non-empty-string? [x]
  (and (string? x) (seq x)))

(defn- positive-int? [x]
  (and (integer? x) (pos? x)))

(defn- valid-limits? [record]
  (let [limits (:limits record)]
    (and (map? limits) (every? positive-int? (vals limits)))))

(def ^:private shape-rules
  "Ordered [predicate error-message] checks per known record type. Unknown
   record types have no entry and pass through (tolerance)."
  {:response
   [[#(contains? % :command) ":response requires :command"]
    [#(boolean? (:success %)) ":response requires boolean :success"]
    [#(or (true? (:success %)) (string? (:error %)))
     ":response failure requires string :error"]]

   :hello
   [[#(boolean? (:auth-required %)) ":hello requires boolean :auth-required"]
    [#(positive-int? (:protocol-version %)) ":hello requires :protocol-version"]
    [#(set? (:capabilities %)) ":hello requires :capabilities set"]
    [valid-limits? ":hello requires positive :limits"]]

   :ready
   [[#(non-empty-string? (:client-id %)) ":ready requires :client-id"]
    [#(positive-int? (:protocol-version %)) ":ready requires :protocol-version"]
    [#(set? (:capabilities %)) ":ready requires :capabilities set"]
    [#(set? (:client-capabilities %)) ":ready requires :client-capabilities set"]
    [valid-limits? ":ready requires positive :limits"]]

   :error
   [[#(or (string? (:error %)) (contains? % :message))
     ":error requires string :error (or a stream :message)"]]

   :stream-gap
   [[#(or (true? (:reset? %))
          (and (integer? (:dropped %)) (not (neg? (:dropped %)))))
     ":stream-gap requires non-negative :dropped or :reset? true"]]

   :request
   [[#(non-empty-string? (:id %)) ":request requires string :id"]
    [#(keyword? (:method %)) ":request requires keyword :method"]]

   :ui-request
   [[#(non-empty-string? (:id %)) ":ui-request requires string :id"]
    [#(or (keyword? (:method %)) (keyword? (:kind %)))
     ":ui-request requires keyword :method or :kind"]
    [#(or (nil? (:kind %)) (contains? dialog-kinds (:kind %)))
     ":ui-request :kind is not a dialog kind"]]

   :request-resolved
   [[#(non-empty-string? (:id %)) ":request-resolved requires string :id"]
    [#(keyword? (:reason %)) ":request-resolved requires keyword :reason"]]

   :ui-state
   [[#(map? (:statuses %)) ":ui-state requires map :statuses"]
    [#(map? (:widgets %)) ":ui-state requires map :widgets"]
    [#(contains? % :title) ":ui-state requires :title"]]})

(defn- record-shape-error
  "The shape error for a known protocol record, or nil. Unknown record types
   are tolerated (nil): a newer peer may send one, and every consumer ignores
   records it does not understand."
  [record]
  (some (fn [[valid? message]]
          (when-not (valid? record) message))
        (get shape-rules (:type record))))

(defn shape-error
  "The shape error for RECORD as a known protocol record, or nil when it is
   valid or an unknown record type (unknown-record tolerance)."
  [record]
  (record-shape-error record))

(def session-commands
  "The session-addressed commands the skeleton defines for the session
   server. The fake transport exercises create-session, attach and detach,
   and the server serves the same lifecycle; list-sessions is vocabulary for
   the session server. The rpc command types are the rpc handler table's
   (`kmet.app.modes.rpc/command-types`), not a second list here."
  #{:create-session
    :list-sessions
    :attach
    :detach})

(def client-commands
  "The in-process client's command vocabulary (`kmet.app.client`). It grows
   with the TUI's protocol coverage; `session-commands` stays the smaller set
   the session-server skeleton pins."
  #{:list-sessions :create-session :load-session :resolve-session :attach
    :detach :prompt :steer :follow-up :abort :continue :send
    :extension-command? :execute-extension-command
    :session-start :session-shutdown :session-before-tree :user-bash
    :get-state :get-live-state :get-ui-state :get-system-prompt
    :ui
    :get-entries :get-session :set-entry-label :get-active-tools
    :get-commands :get-loaded-resources :get-tools :get-models
    :save-setting :edit-preview :share-session
    :get-resources :set-resource :set-active-tools :add-context-message
    :add-bash-result
    :dialog :respond :rebuild-system-prompt :plan-session-import
    :import-session :fork-from :folder-completions
    :set-model :switch-model :cycle-model :set-thinking-level
    :cycle-thinking-level :set-config :set-scoped-models :set-run-options
    :set-auto-compact :set-steering-mode :set-follow-up-mode
    :set-block-images :set-http-idle-timeout :set-http-total-timeout
    :refresh-loop-stages :apply-run-tools :refresh-resources
    :branch-summary :abort-branch-summary
    :clear-queues :queue-compaction-message :abort-compaction
    :clear-compaction-queue :set-session-name :rename-session :delete-session
    :export-session :new-session :fork
    :clone :switch-session :branch-session :compact :get-tree :read-session-header :render-session-html :resume-command :reload})

(def no-listener
  "The answer a transport's `:request!` gives when no attached client can
   answer a UI request. A caller with a local dialog surface falls back to it."
  ::no-listener)

(defn success
  "A success response carrying DATA as its `:data` payload; nil DATA omits the
   key (pi's data-less success responses)."
  [command data]
  (cond-> {:type :response :command command :success true}
    (some? data) (assoc :data data)))

(defn failure
  "A failure response: COMMAND names the command that failed (nil when the
   record carried none), MESSAGE is the reason a client can read."
  [command message]
  {:type :response :command command :success false :error (str message)})

(defn correlated
  "Attach the request's `:id` when it had one (an absent id stays absent)."
  [record id]
  (cond-> record (some? id) (assoc :id id)))

(defn parse-failure
  "The response a line that is not one EDN map answers: a parse failure carrying
   no id, because there is nothing to correlate it with."
  [error]
  (failure :parse (str "Failed to parse command: " error)))

(defn response?
  "Whether RECORD is a protocol response."
  [record]
  (= :response (:type record)))

(defn next-seq
  "The next sequence number for SESSION-ID from SEQS, an atom of
   session-id -> last-seq. A session's first record is 1. The read and write
   are one `swap!`, so two emitters cannot mint the same number."
  [seqs session-id]
  (get (swap! seqs update session-id (fnil inc 0)) session-id))

(defn with-session
  "RECORD carrying the session it concerns, when it concerns one. A connection
   response names its session so a client can correlate it but is never
   replayed; a stream record goes through `stamp` for its `:seq` as well."
  [record session-id]
  (cond-> record (some? session-id) (assoc :session session-id)))

(defn stamp
  "A session-stream RECORD carrying SESSION-ID and its next `:seq` from SEQS.
   A record without a session (a transport hello, an authentication refusal)
   passes through untouched: there is no session stream to number it on."
  [record seqs session-id]
  (if (some? session-id)
    (assoc (with-session record session-id) :seq (next-seq seqs session-id))
    record))

(defn- edn-scalar? [value]
  (or (nil? value) (boolean? value) (string? value) (keyword? value)
      (symbol? value) (char? value) (number? value)
      (instance? java.util.UUID value)
      (instance? java.util.Date value)))

(defn- project-edn-value
  [value path]
  (cond
    (edn-scalar? value)
    value

    (map? value)
    (into {}
          (map (fn [[k v]]
                 [(project-edn-value k (conj path k))
                  (project-edn-value v (conj path k))]))
          value)

    (sequential? value)
    (mapv #(project-edn-value % (conj path %)) value)

    (set? value)
    (into #{} (map #(project-edn-value % path)) value)

    :else
    (throw (ex-info (str "value is not EDN-safe at " (pr-str path)
                         ": " (pr-str value))
                    {:type ::non-edn
                     :path path
                     :value value}))))

(defn project-edn
  "VALUE as plain EDN data: records become maps, sequences become vectors,
   and every nested value is checked. Throws ex-info with `:type ::non-edn`
   for a value that cannot cross a protocol wire (an atom, function, promise
   or host object)."
  [value]
  (project-edn-value value []))

(defn edn-part
  "VALUE when it projects to EDN, else nil. Failure responses echo command
   metadata with this, so an invalid payload cannot poison the response."
  [value]
  (try (project-edn value)
       (catch Throwable _ nil)))

(defn- typed-map
  "VALUE validated as a map with a `:type`; throws ex-info with ERROR-TYPE and
   the matching message."
  [value error-type no-map no-type]
  (when-not (map? value)
    (throw (ex-info no-map {:type error-type})))
  (when (nil? (:type value))
    (throw (ex-info no-type {:type error-type})))
  value)

(defn project-record
  "RECORD in its wire shape: a map with a `:type` whose nested values are
   projected to EDN with `project-edn`, validated against the known record
   shapes and bounded by `max-record-bytes`. Throws ex-info with `:type
   ::invalid-record` (malformed envelope), `::invalid-record-shape` (known
   record with a bad shape), `::non-edn`, or `::record-too-large`. Unknown
   record types pass through as long as they project to EDN."
  [record]
  (let [projected (project-edn (typed-map record ::invalid-record
                                          "A protocol record must be an EDN map"
                                          "A protocol record requires a :type"))]
    (when-let [error (shape-error projected)]
      (throw (ex-info error {:type ::invalid-record-shape
                             :record-type (:type projected)})))
    (record-too-large! projected)
    projected))

(defn wire-record
  "RECORD projected to EDN for the wire, or nil when it cannot cross (a
   malformed record or a nested non-EDN value)."
  [record]
  (try (project-record record)
       (catch Throwable _ nil)))

(defn failure-response
  "A correlated EDN failure response for a payload that cannot cross the wire:
   COMMAND-TYPE, ID and SESSION ride when they are EDN-safe, and MESSAGE is the
   reason a client reads."
  [command-type id session message]
  (correlated
   (with-session (failure (edn-part command-type) message)
     (edn-part session))
   (edn-part id)))

(defn outbound-record
  "RECORD as the transport writes it. A valid record projects to EDN; a response
   that cannot be projected or is over `max-record-bytes` becomes a correlated
   EDN failure response carrying its EDN `:command`/`:id`/`:session`, so a bad
   payload never writes an unreadable or unbounded line and the waiting client
   still gets its correlated answer. Any other record that cannot be projected
   answers nil (the transport drops it)."
  ([record] (outbound-record record "response is not EDN-safe"))
  ([record message]
   (try
     (project-record record)
     (catch Throwable t
       (when (and (map? record) (= :response (:type record)))
         (let [reason (if (= ::record-too-large (:type (ex-data t)))
                        (ex-message t)
                        message)]
           (failure-response (:command record) (:id record) (:session record)
                             reason)))))))

(defn project-command
  "COMMAND projected to EDN-safe data; validates the map/:type/keyword
   envelope and the record-size bound. Throws ex-info with `:type
   ::invalid-command` for a malformed command, `::non-edn` for a value no wire
   can carry, and `::record-too-large` past `max-record-bytes`."
  [command]
  (let [projected (project-edn (typed-map command ::invalid-command
                                          "A command must be an EDN map"
                                          "A command record requires a :type"))]
    (when-not (keyword? (:type projected))
      (throw (ex-info "A command :type must be a keyword"
                      {:type ::invalid-command :value (:type projected)})))
    (record-too-large! projected)
    projected))

(defn project-ui-record
  "A UI RECORD projected to its wire shape: transport-owned keys (`:type`,
   `:id`, `:signal`) are dropped and nested values are projected to EDN.
   Throws ex-info with `:type ::invalid-ui-record` for a non-map and
   `:type ::non-edn` for a value no wire can carry."
  [record]
  (when-not (map? record)
    (throw (ex-info "A UI record must be an EDN map"
                    {:type ::invalid-ui-record})))
  (project-edn (dissoc record :type :id :signal)))

(defn ui-request
  "An extension UI record for a session: the EDN shape an extension's UI call
   takes on the wire (`:notify`, `:set-status`, `:set-title`, `:chat-info`,
   `:set-editor-text`, `:set-widget`, …). The record is projected to EDN and
   transport-owned keys are replaced; ID correlates the record and is
   generated when the caller has none."
  ([record] (ui-request record (str (random-uuid))))
  ([record id]
   (assoc (project-ui-record record)
          :type :ui-request
          :id (project-edn id))))

(defn ui-request-answer
  "The scalar answer from a registry UI reply map for REQUEST. A cancelled or
   missing confirm is false, matching the terminal's default."
  [reply request]
  (let [value (cond
                (contains? reply :confirmed) (:confirmed reply)
                (:cancelled reply) nil
                :else (:value reply))]
    (if (and (= :confirm (:kind request)) (nil? value)) false value)))

(defn handle-command
  "Handle one parsed command through HANDLERS, a map of command type -> (fn
   [command] -> response). The response is nil only for the one command whose
   answer is silence (`:respond`). A malformed command and a handler that throws
   are that command's failure, not the transport's."
  [handlers command]
  (cond
    (not (map? command))
    (failure nil "A command must be an EDN map")

    (nil? (:type command))
    (failure nil "A command record requires a :type")

    :else
    (try
      (let [command (project-command command)]
        (if-let [handler (get handlers (:type command))]
          (handler command)
          (failure (:type command)
                   (str "Unknown command: " (pr-str (:type command))))))
      (catch Throwable t
        (failure (edn-part (:type command))
                 (or (ex-message t) (str t)))))))

(defn handle-record
  "RECORD — already parsed — served through HANDLERS, with the request's `:id`
   echoed when it carried one. The transport parses and this answers: a line
   crossing a wire is parsed once, by whoever read it (`handle-line` for stdio,
   the server for a socket, which must classify the record before serving it)."
  [handlers record]
  (when-let [response (handle-command handlers record)]
    (correlated response
                (when (map? record) (edn-part (:id record))))))

(defn parse-line
  "Parse one line as exactly one EDN form (pi: JSON.parse rejects trailing
   content); returns `{:command value}` or `{:error message}`. Public because the
   server mode asks what a record *is* before dispatching it: a `:response` from
   a client answers a dialog, every other record is a command."
  [line]
  (try
    (let [rdr (java.io.PushbackReader. (java.io.StringReader. line))
          value (edn/read {:eof ::eof} rdr)]
      (cond
        (= ::eof value) {:error "EOF while reading"}
        (= ::eof (edn/read {:eof ::eof} rdr)) {:command value}
        :else {:error "Unexpected content after the command record"}))
    (catch Throwable t
      {:error (or (ex-message t) (str t))})))

(defn handle-line
  "LINE served through HANDLERS — one record out, whatever LINE was: the
   command's response, a parse failure, or a command answered with the `:id` it
   carried. nil for the silent one (`:respond`), which writes nothing."
  [handlers line]
  (let [{:keys [command error]} (parse-line line)]
    (if error
      (parse-failure error)
      (handle-record handlers command))))
