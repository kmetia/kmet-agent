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
   owns the connection rules."
  (:require [clojure.edn :as edn]))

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
    :get-state :get-live-state :get-system-prompt
    :ui
    :get-entries :get-session :set-entry-label :get-active-tools
    :get-commands :get-tools
    :get-resources :set-resource :set-active-tools :add-context-message
    :add-bash-result
    :respond :rebuild-system-prompt :import-session
    :set-model :switch-model :cycle-model :set-thinking-level
    :cycle-thinking-level :set-config :set-scoped-models :set-run-options
    :set-auto-compact :set-steering-mode :set-follow-up-mode
    :set-block-images :set-http-idle-timeout :set-http-total-timeout
    :refresh-loop-stages :apply-run-tools :refresh-resources
    :branch-summary :abort-branch-summary
    :clear-queues :queue-compaction-message :abort-compaction
    :clear-compaction-queue :set-session-name :rename-session :delete-session
    :export-session :new-session :fork
    :clone :switch-session :branch-session :compact :get-tree :read-session-header :render-session-html :resume-command})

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

(defn- project-edn-value
  [value path]
  (cond
    (or (nil? value) (boolean? value) (string? value) (keyword? value)
        (symbol? value) (char? value) (number? value)
        (instance? java.util.UUID value)
        (instance? java.util.Date value))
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
   projected to EDN with `project-edn`. Throws ex-info with `:type
   ::invalid-record` for a record that is not a typed map and `::non-edn` for a
   value no wire can carry."
  [record]
  (project-edn (typed-map record ::invalid-record
                          "A protocol record must be an EDN map"
                          "A protocol record requires a :type")))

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
   that cannot be projected becomes an EDN failure response carrying its EDN
   `:command`/`:id`/`:session`, so a bad payload never writes an unreadable
   line and the waiting client still gets its correlated answer. Any other
   record that cannot be projected answers nil (the transport drops it)."
  ([record] (outbound-record record "response is not EDN-safe"))
  ([record message]
   (or (wire-record record)
       (when (and (map? record) (= :response (:type record)))
         (failure-response (:command record) (:id record) (:session record)
                           message)))))

(defn project-command
  "COMMAND projected to EDN-safe data; validates the map/:type envelope.
   Throws ex-info with `:type ::invalid-command` for a malformed command and
   `:type ::non-edn` for a value no wire can carry."
  [command]
  (project-edn (typed-map command ::invalid-command
                          "A command must be an EDN map"
                          "A command record requires a :type")))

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
