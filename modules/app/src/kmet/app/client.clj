(ns kmet.app.client
  "The in-process protocol client: EDN commands in, EDN records out, over the
   session registry.

   A client is a connection-scoped value. It owns no engine object: commands
   are maps with `:type`, responses are `kmet.app.protocol` maps, and events
   arrive as the registry's stamped session records. The socket transport in
   `kmet.app.client.socket` carries the same shapes.

   The client starts detached. `create-session`, `load-session` or `attach`
   binds it to one session; `detach` drops the subscription without touching the
   agent. The session registry owns lazy agents, replay and approvals; this
   namespace only translates the protocol. The command table covers the session
   list and lifecycle, prompts and their queues, state/entries replay, the
   tool/resource/command views, model/thinking/run-option settings, tool
   selection and reload operations, session moves, approvals (`respond`) and
   extension UI records (`ui!`). A dialog goes the other way: `:request!` (and
   the protocol's client-originated `:dialog` command) publishes a
   `:ui-request` on the session stream and blocks until a `:respond` resolves
   it, with timeout and dismissal semantics; a client dialog defaults to
   `:initiator` delivery (visible and answerable only on this connection) and
   an explicit `:scope :session` broadcasts. The receive side — bounded record
   ring, listener lane and its gap, replay-on-subscribe, reset-gap adoption —
   is `kmet.app.client.stream`, shared with the socket client."

  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [kmet.ai.models :as models]
            [kmet.app.config :as cfg]
            [kmet.app.libs.edit-diff :as edit-diff]
            [kmet.app.share :as share]
            [kmet.app.client.stream :as stream]
            [kmet.app.debug :as debug]
            [kmet.app.client.world :as world]
            [kmet.app.protocol :as protocol]
            [kmet.host.concurrent :as concurrent]
            [kmet.app.session.core :as session]
            [kmet.app.session.listing :as listing]
            [kmet.app.session.resume :as session-resume]
            [kmet.app.session.runtime :as runtime]
            [kmet.app.session.submission :as submission]
            [kmet.app.session.views :as views]
            [kmet.srce.core :as srce]))

(def ui-request-timeout-ms
  "How long an in-process dialog request waits for an answer before the caller
   is released with the cancel/default answer. Matches the server's extension
   dialog deadline."
  300000)

(defn- deliver!
  "Adopt a session move, then append RECORD (projected to EDN for the protocol
   boundary) to CLIENT's received records and offer it to its listener lane. A
   non-EDN record is dropped, as is a non-response stream record from another
   session after a move, so the ring stays scoped to the current attachment."
  [client record]
  (if-let [record (protocol/wire-record record)]
    (let [record (stream/adopt-gap! client record)
          session (:session record)]
      (if (or (= :response (:type record))
              (nil? session)
              (= session (:session @client)))
        (stream/deliver! client record)
        (debug/log "client: dropping a stream record from another session")))
    (debug/log "client: dropping a record that cannot cross the protocol wire")))

(defn- subscriber
  "The registry subscriber for CLIENT. During attach, records go to BUFFER so a
   truncation gap can precede the replay; after that they go straight to the
   client. LOCK makes the replaying flag and the buffer one transition, so a
   record that lands while attach drains cannot be lost or overtake the replay."
  [client lock buffer replaying?]
  {:id (:id @client)
   :send! (fn [record]
            (let [direct? (locking lock
                            (if @replaying?
                              (do (swap! buffer conj record) false)
                              true))]
              (when direct?
                (deliver! client record))))})

(defn- respond!
  "DELIVER as the response to COMMAND, carrying the command's id and session.
   The response is projected to EDN; a response that cannot be projected
   becomes a correlated failure response instead of breaking the wire."
  [client command response]
  (let [session (or (:session command) (:session @client))
        safe (try
               (protocol/project-record
                (protocol/correlated
                 (protocol/with-session response session)
                 (:id command)))
               (catch Throwable t
                 (protocol/failure-response
                  (:type command) (:id command) session
                  (str "response is not EDN-safe: "
                       (or (ex-message t) (str t))))))]
    (deliver! client safe)))

(defn- failure-target
  "The EDN-safe command fields a failure response echoes. A non-EDN
   `:type`, `:id` or `:session` is dropped so the failure stays EDN."
  [command]
  (if (map? command)
    (into {}
          (keep (fn [k]
                  (when-some [v (protocol/edn-part (get command k))]
                    [k v])))
          [:type :id :session])
    {}))

(defn- fail!
  [client command message]
  (let [command (failure-target command)]
    (respond! client command (protocol/failure (:type command) message))))

(defn- on-session
  "Run F with the command's session, or answer a failure when none is attached.
   The hub's session context is bound around F, so extension commands and event
   handlers the operation invokes read this session's surface."
  [client command f]
  (if-let [session (or (:session command) (:session @client))]
    (let [with-context (:with-context (:registry @client))]
      (if with-context
        (with-context session #(f session))
        (f session)))
    (fail! client command (str (name (:type command)) " requires an attached session"))))

(defn- request-ui!
  "Publish REQUEST as a pending interaction on SESSION through the registry and
   wait for its answer map. Returns `{:request-id :answer :value}`, or nil when
   the registry cannot queue it. The request id is always server-minted so a
   caller cannot collide with or overwrite another pending request. A timeout
   (the request's :timeout-ms/:timeout or the client default), connection close
   or attachment change dismisses the pending request with the matching cause
   and answers the interaction default."
  [client session request]
  (when (and session (map? request))
    (let [registry (:registry @client)
          request-id (str "ui-" (random-uuid))
          request (assoc request :id request-id)
          timeout-ms (protocol/interaction-timeout-ms
                      request ui-request-timeout-ms)]
      (when-let [promise (when-let [request! (:request! registry)]
                           (request! session request {:origin (:id @client)}))]
        (let [deadline (+ (concurrent/monotonic-ms) (long timeout-ms))
              cause (loop []
                      (cond
                        (realized? promise) nil
                        (:closed? @client) :cancelled
                        (not= session (:session @client)) :cancelled
                        (>= (concurrent/monotonic-ms) deadline) :timeout
                        :else
                        (do
                          (try (Thread/sleep 20)
                               (catch InterruptedException _ nil))
                          (recur))))]
          (when (and cause (not (realized? promise)))
            (when-let [respond! (:respond! registry)]
              (try (respond! session {:id request-id
                                      :cause cause
                                      :answer {:cancelled true :value nil}}
                             (:id @client))
                   (catch Throwable _ nil))))
          (let [answer (if (realized? promise)
                         @promise
                         {:cancelled true :value nil})]
            {:request-id request-id
             :answer answer
             :value (protocol/ui-request-answer answer request)}))))))

(defn- answer-dialog-command
  "Serve a client-originated `:dialog` command: publish the interaction
   descriptor on the attached session, wait for the first `:respond`, and
   answer with the answer map, its scalar value and the generated request id."
  [client command]
  (on-session
   client command
   (fn [session]
     (let [request (:request command)]
       (cond
         (not= session (:session @client))
         (fail! client command
                "request targets a session this client is not attached to")

         (not (map? request))
         (fail! client command ":dialog requires a :request map")

         (not (contains? protocol/interaction-kinds (:kind request)))
         (fail! client command
                ":dialog :kind is not a known interaction kind")

         :else
         (if-let [{:keys [request-id answer value]}
                  (request-ui! client session request)]
           (respond! client command
                     (protocol/success :dialog
                                       {:request-id request-id
                                        :answer answer
                                        :value value}))
           (fail! client command
                  "no attached client can answer this request")))))))

(defn- session-summary
  [attached]
  {:session-id (get-in attached [:session :id])
   :session-file (get-in attached [:session :file])
   :leaf-id (get-in attached [:session :leaf-id])
   :seq (:seq attached)
   :replayed (:replayed attached)
   :truncated? (:truncated? attached)})

(defn- attach-client!
  "Subscribe CLIENT to SESSION from SINCE. Replay is buffered so a truncation
   gap is delivered before the records it hides, not after them. The receive
   ring resets for the new attachment, so replay never shows the previous
   session's records. A client holds one session; the previous attachment is
   dropped only after the new one succeeds, so a failed attach leaves a working
   client attached."
  [client session since]
  (let [lock (Object.)
        buffer (atom [])
        replaying? (atom true)
        attached ((:attach! (:registry @client))
                  session (subscriber client lock buffer replaying?)
                  {:since since})]
    (when-let [previous (:session @client)]
      (when (not= previous session)
        ((:detach! (:registry @client)) previous (:id @client))))
    (swap! client assoc :session (:id (:session attached)))
    (stream/reset-session! client)
    (when (:truncated? attached)
      (let [dropped (max 0 (- (:first-seq attached) (inc (or since 0))))]
        (deliver! client (protocol/with-session
                           {:type :stream-gap :dropped dropped}
                           (:id (:session attached))))))
    (locking lock
      (doseq [record @buffer] (deliver! client record))
      (reset! replaying? false))
    attached))

(defn- attach-and-respond!
  "Attach CLIENT to SESSION and answer COMMAND with its summary."
  [client command type session keys]
  (let [attached (attach-client! client (:id session) 0)]
    (respond! client command
              (protocol/success type (select-keys (session-summary attached) keys)))))

(defn- detach!
  [client command]
  (on-session client command
              (fn [id]
                ((:detach! (:registry @client)) id (:id @client))
                (swap! client assoc :session nil)
                (stream/reset-session! client)
                (respond! client command (protocol/success :detach nil)))))

(defn- prompt!
  [client command]
  (on-session client command
              (fn [id]
                (let [registry (:registry @client)
                      result (case (:streaming-behavior command)
                               :steer ((:steer! registry) id (:message command))
                               :follow-up ((:follow-up! registry) id (:message command))
                               ((:submit! registry) id (:message command)
                                                    (cond-> {:images (:images command)}
                                                      (:expand? command) (assoc :expand? true))))]
                  (respond! client command
                            (protocol/success :prompt {:disposition result}))))))

(defn- abort!
  [client command]
  (on-session client command
              (fn [id]
                (let [registry (:registry @client)
                      idle? (not= :running (:status ((:state registry) id)))]
                  ((:cancel! registry) id {:kind :user})
                  (respond! client command
                            (protocol/success :abort {:idle idle?}))))))

(defn- setting!
  "The settings commands that answer {:value (OP id ARGS...)}. The registry's
   dispatch ensures the session's lazy agent, so a setting may create it."
  [client command op args]
  (on-session client command
              (fn [id]
                (respond! client command
                          (protocol/success (:type command)
                                            {:value (apply (get (:registry @client) op)
                                                           id args)})))))

(defn- cycle-model!
  [client command]
  (let [direction (:direction command)]
    (setting! client command :cycle-model!
              (if (some? direction) [direction] []))))

(defn- setting-handler
  "A settings command whose single argument is COMMAND's FIELD."
  [client op field]
  (fn [command]
    (setting! client command op [(get command field)])))

(defn- query
  "A read command answered with DATA-FN's value for the attached session."
  [client type data-fn]
  (fn [command]
    (on-session client command
                (fn [id]
                  (respond! client command
                            (protocol/success type (data-fn id)))))))

(defn- disposition!
  "A queue command (steer/follow-up) answered with the delivery disposition."
  [client command op]
  (on-session client command
              (fn [id]
                (respond! client command
                          (protocol/success
                           (:type command)
                           {:disposition ((get (:registry @client) op)
                                          id (:message command))})))))

(defn- result-session
  "The Session a lifecycle op returned, or nil for a cancellation/error map."
  [result]
  (cond
    (and (map? result) (contains? result :session)) (:session result)
    (and (map? result) (:id result)) result
    :else nil))

(defn- wire-result
  "The EDN answer for a session-move result: the Session record becomes its
   summary, so a response never carries atoms or a record."
  [result]
  (if-let [session (result-session result)]
    (assoc (if (and (map? result) (contains? result :session))
             (dissoc result :session)
             {})
           :session (views/session-info session))
    result))

(defn- follow-session!
  "Move the client's registry entry and attachment after a session op that
   moved the live session: rekey the entry to the new session (resetting its
   stream) and attach from zero. A rekey whose target id is already registered
   merges into that entry, so one session keeps at most one live agent. RESULT
   is the op's return value; a cancellation or an error moves nothing."
  [client result]
  (when-let [session (result-session result)]
    (world/check-session! (:world @client) session)
    (let [registry (:registry @client)
          old-id (:session @client)
          new-id (:id session)]
      (when (not= old-id new-id)
        ((:rekey! registry) old-id session)
        (swap! client assoc :session new-id)
        (attach-client! client new-id 0))))
  result)

(defn- move!
  "A session-moving command: run OP, follow the moved session (rekey and
   reattach) and answer with the EDN result."
  [client command op args]
  (on-session client command
              (fn [id]
                (respond! client command
                          (protocol/success
                           (:type command)
                           {:value (wire-result
                                    (follow-session!
                                     client (apply (get (:registry @client) op)
                                                   id args)))})))))

(defn- cwd-key
  "PATH canonicalized on the hub for cwd identity comparisons, or its
   absolutized spelling when it cannot be resolved."
  [path]
  (when (some? path)
    (let [p (str (fs/absolutize (fs/expand-home (str path))))]
      (try (str (fs/canonicalize p))
           (catch Throwable _ p)))))

(defn- scoped-sessions
  "The registry's sessions for COMMAND's :dir, scoped to the project's
   cwd-encoded and legacy directories and filtered to the recorded cwd when
   :cwd is present. The cwd comparison runs on the hub's filesystem; the
   client sends the cwd and trusts the answer."
  [registry {:keys [dir cwd]}]
  (if cwd
    (let [wanted (cwd-key cwd)
          same-cwd? (fn [info]
                      (let [c (:cwd info)]
                        (and (some? c)
                             (or (= cwd c)
                                 (= wanted (cwd-key c))))))]
      (->> (distinct [(session/session-dir-for-cwd dir cwd)
                      (session/legacy-session-dir-for-cwd dir cwd)])
           (mapcat #((:list registry) %))
           distinct
           (filter same-cwd?)
           (sort-by #(long (or (:modified %) 0)) >)
           vec))
    ((:list registry) dir)))

(defn- list-sessions-response
  "The `:list-sessions` success response: the scoped registry sessions,
   progressively dropping the largest transcript/message/name text when the
   full correlated response would exceed the protocol record bound so a large
   history still lists."
  [client registry command]
  (let [sessions (scoped-sessions registry command)
        text-fields [:all-messages-text :first-message :name]
        field-chars (fn [field]
                      (reduce + 0
                              (map #(count (or (get % field) "")) sessions)))
        drop-order (sort-by field-chars > text-fields)
        total-chars (reduce + 0 (map field-chars text-fields))
        session (or (:session command) (:session @client))
        fits? (fn [candidate]
                (let [record (-> (protocol/success :list-sessions
                                                   {:sessions candidate})
                                 (protocol/with-session session)
                                 (protocol/correlated (:id command)))]
                  (some? (protocol/wire-record record))))]
    (loop [candidate sessions
           fields drop-order
           chars total-chars]
      (cond
        (or (and (< chars protocol/max-record-bytes) (fits? candidate))
            (empty? fields))
        (protocol/success :list-sessions {:sessions candidate})

        :else
        (let [field (first fields)]
          (recur (mapv #(dissoc % field) candidate)
                 (rest fields)
                 (- chars (field-chars field))))))))

(defn- session-op!
  "Run REGISTRY's OP for COMMAND with its EVENT-KEYS and answer the session
   `:value` under the command's type."
  [client registry command op event-keys]
  (on-session
   client command
   (fn [id]
     (respond! client command
               (protocol/success
                (:type command)
                {:value ((get registry op) id
                                           (select-keys command event-keys))})))))

(defn- check-stored-cwd!
  "Refuse a stored session's existing recorded cwd outside the connection's
   allowed roots before a move applies it (untrusted connections only)."
  [world path]
  (when (and (map? world)
             (not (:trusted? world))
             (:dir world)
             (string? path))
    (when-let [header (listing/read-session-header path)]
      (world/check-session-cwd! world (get-in header [:cwd]))))
  nil)

(defn- move-stored!
  "Move the attached session through stored PATH, refusing a recorded cwd
   outside the connection's allowed roots first."
  [client command op]
  (check-stored-cwd! (:world @client) (:path command))
  (move! client command op [(:path command)]))

(def ^:private client-setting-paths
  "Global settings paths a protocol client may persist: session run
   preferences and display settings the TUI panel writes. Hub-owned keys
   (permissions, allowed-roots, session-dir, resources, shell, ...) are not
   in this set and are refused."
  #{[:auto-compact]
    [:provider]
    [:model]
    [:eval-only]
    [:steering-mode]
    [:follow-up-mode]
    [:tree-filter-mode]
    [:thinking]
    [:thinking-loop-guard-enabled]
    [:http-idle-timeout-ms]
    [:http-total-timeout-ms]
    [:http-transport]
    [:retry :enabled]
    [:retry :max-retries]
    [:retry :base-delay-ms]
    [:loop-guard :enabled]
    [:loop-guard :threshold]
    [:enabled-models]
    [:images :block-images]
    [:enable-skill-commands]
    [:thinking-mode]
    [:tool-display-mode]
    [:terminal :show-images]
    [:terminal :image-width-cells]
    [:terminal :clear-on-shrink]
    [:show-hardware-cursor]
    [:show-terminal-progress]
    [:show-cache-miss-notices]
    [:show-reasoning-drop-notices]
    [:output-pad]
    [:editor-padding-x]
    [:autocomplete-max-visible]
    [:theme]})

(defn- model-map
  "A Model record as plain EDN data."
  [model]
  (into {} model))

(defn- models-view
  "The hub model catalog: every available Model as plain data, plus the
   requested scoped IDs resolved against the hub catalog."
  [{:keys [ids]}]
  (let [resolved (keep (fn [id]
                         (when (string? id)
                           (when-let [slash (str/index-of id "/")]
                             (some-> (models/get-model
                                      (keyword (subs id 0 slash))
                                      (subs id (inc slash)))
                                     model-map))))
                       ids)]
    {:available (mapv model-map (models/get-available))
     :resolved (vec resolved)}))

(defn- save-setting-command
  "Persist PATH=VALUE in the hub global settings file after checking PATH
   against the client-writable allowlist."
  [client command]
  (let [path (:path command)
        value (:value command)]
    (if (contains? client-setting-paths path)
      (do
        (if-let [save! (:save-setting! (:registry @client))]
          (save! path value)
          (cfg/save-setting! path value))
        (respond! client command
                  (protocol/success :save-setting {:path path :value true})))
      (fail! client command
             (str "this connection cannot set " (pr-str path)
                  "; allowed settings: "
                  (pr-str (vec (sort client-setting-paths))))))))

(defn- edit-preview-command
  "Compute the edit preview on the hub filesystem for PATH at CWD with EDITS,
   enforcing the connection allowed-roots policy."
  [client command]
  (let [raw (:path command)
        cwd (or (:cwd command) (get-in @client [:world :cwd]) (str (fs/cwd)))]
    (if-not (string? raw)
      (fail! client command "edit-preview requires a string :path")
      (let [resolved (if (fs/absolute? raw)
                       (str (fs/absolutize raw))
                       (str (fs/normalize (fs/path cwd raw))))
            checked (world/check-file-path! (:world @client) resolved
                                            "edit-preview :path")]
        (respond! client command
                  (protocol/success
                   :edit-preview
                   (edit-diff/preview-edit raw checked (:edits command))))))))

(defn- command-handlers
  "The client's command table: one small handler per `kmet.app.protocol/client-commands`
   type. The table is built per connection because every handler answers this
   client and its registry."
  [client registry]
  {:list-sessions
   (fn [command]
     (respond! client command
               (list-sessions-response client registry command)))

   :create-session
   (fn [command]
     ;; :dir is the connection's session root; the file lives in the cwd's
     ;; encoded subdirectory, the layout the engine and resume hint assume.
     (let [cwd (or (:cwd command) (str (fs/cwd)))
           dir (some-> (:dir command) (session/session-dir-for-cwd cwd))
           created ((:create! registry) {:dir dir
                                         :cwd (:cwd command)
                                         :create-opts (:create-opts command)})]
       (world/check-session! (:world @client) created)
       (attach-and-respond! client command :create-session created
                            [:session-id :session-file :leaf-id])))

   :load-session
   (fn [command]
     (let [loaded (if-let [opts (:create-opts command)]
                    ((:load! registry) (:path command) opts)
                    ((:load! registry) (:path command)))]
       (world/check-session! (:world @client) loaded)
       (attach-and-respond! client command :load-session loaded
                            [:session-id :session-file :leaf-id :seq
                             :replayed :truncated?])))

   :resolve-session
   (fn [command]
     (let [resolved (if-let [opts (:create-opts command)]
                      ((:resolve! registry) (:path command) (:base-dir command) opts)
                      ((:resolve! registry) (:path command) (:base-dir command)))]
       (world/check-session! (:world @client) resolved)
       (attach-and-respond! client command :resolve-session resolved
                            [:session-id :session-file :leaf-id :seq
                             :replayed :truncated?])))

   :attach
   (fn [command]
     (if-let [id (:session command)]
       (do
         (world/check-session! (:world @client) ((:session registry) id))
         (respond! client command
                   (protocol/success :attach
                                     (session-summary
                                      (attach-client! client id (:since command))))))
       (fail! client command "attach requires :session")))

   :detach (fn [command] (detach! client command))
   :prompt (fn [command] (prompt! client command))
   :steer (fn [command] (disposition! client command :steer!))
   :follow-up (fn [command] (disposition! client command :follow-up!))
   :abort (fn [command] (abort! client command))
   :extension-command? (fn [command]
                         (respond! client command
                                   (protocol/success
                                    :extension-command?
                                    {:extension-command?
                                     (submission/hub-command? (:message command)
                                                              (:frontend command))})))
   :execute-extension-command
   (fn [command]
     (on-session client command
                 (fn [id]
                   ((:execute-command! registry) id
                                                 (:message command)
                                                 (:frontend command)
                                                 (:world @client)
                                                 {:origin (:id @client)})
                   (respond! client command
                             (protocol/success
                              :execute-extension-command nil)))))
   :dialog (fn [command] (answer-dialog-command client command))
   :session-start
   (fn [command]
     (session-op! client registry command :session-start!
                  [:reason :previous-session-file]))
   :session-shutdown
   (fn [command]
     (session-op! client registry command :session-shutdown!
                  [:reason :target-session-file]))
   :session-before-tree
   (fn [command]
     (session-op! client registry command :session-before-tree!
                  [:preparation]))
   :user-bash
   (fn [command]
     (session-op! client registry command :user-bash!
                  [:command :exclude-from-context? :cwd]))

   :bash
   (fn [command]
     (on-session client command
                 (fn [id]
                   (respond! client command
                             (protocol/success
                              :bash
                              ((:start-bash! registry)
                               id (:command command)
                               (:exclude-from-context? command)))))))

   :abort-bash
   (fn [command]
     (on-session client command
                 (fn [id]
                   (respond! client command
                             (protocol/success
                              :abort-bash
                              {:value ((:abort-bash! registry) id)})))))
   :ui (fn [command]
         (on-session client command
                     (fn [id]
                       (respond! client command
                                 (protocol/success
                                  :ui
                                  {:value ((:ui! registry) id (:record command))})))))
   :continue (fn [command]
               (on-session client command
                           (fn [id]
                             (respond! client command
                                       (protocol/success
                                        :continue
                                        {:disposition ((:send! registry)
                                                       id nil {:target :next-turn})})))))
   :send (fn [command]
           (on-session client command
                       (fn [id]
                         (respond! client command
                                   (protocol/success
                                    :send
                                    {:disposition
                                     ((:send! registry) id (:message command)
                                                        (select-keys command [:target]))})))))
   :get-state (query client :get-state (fn [id] ((:state registry) id)))
   :get-live-state (query client :get-live-state
                          (fn [id] (views/live-state ((:handle registry) id))))
   :get-ui-state (query client :get-ui-state
                        (fn [id] {:snapshot ((:ui-state registry) id)}))
   :get-system-prompt (query client :get-system-prompt
                             (fn [id]
                               {:system-prompt
                                (some-> ((:handle registry) id)
                                        runtime/system-prompt)}))
   :get-system-prompt-options
   (query client :get-system-prompt-options
          (fn [id] ((:system-prompt-options registry) id)))
   :get-active-tools (query client :get-active-tools
                            (fn [id] (views/active-tools-view
                                      ((:handle registry) id))))
   :get-session (fn [command]
                  (on-session client command
                              (fn [id]
                                (respond! client command
                                          (protocol/success
                                           :get-session
                                           (views/session-view
                                            ((:session registry) id)
                                            (:since command 0)))))))
   :set-entry-label (fn [command]
                      (on-session client command
                                  (fn [id]
                                    (respond! client command
                                              (protocol/success
                                               :set-entry-label
                                               {:value ((:set-entry-label! registry)
                                                        id
                                                        (:entry-id command)
                                                        (:label command))})))))
   :get-entries (query client :get-entries
                       (fn [id] {:entries ((:entries registry) id)}))
   :get-commands (fn [command]
                   (on-session client command
                               (fn [id]
                                 (respond! client command
                                           (protocol/success
                                            :get-commands
                                            {:commands ((:commands registry)
                                                        id (:frontend command))})))))
   :get-tools (query client :get-tools (fn [id] ((:tools registry) id)))
   :get-models (fn [command]
                 (respond! client command
                           (protocol/success :get-models
                                             (models-view command))))
   :save-setting (fn [command] (save-setting-command client command))
   :edit-preview (fn [command] (edit-preview-command client command))
   :share-session (fn [command]
                    (on-session client command
                                (fn [id]
                                  (respond! client command
                                            (protocol/success
                                             :share-session
                                             (share/share-html!
                                              ((:render-html! registry) id)))))))
   :get-loaded-resources (query client :get-loaded-resources
                                (fn [id] ((:loaded-resources registry) id)))
   :reload (fn [command]
             (on-session client command
                         (fn [id]
                           (respond! client command
                                     (protocol/success
                                      :reload ((:reload! registry) id))))))
   :get-resources (query client :get-resources
                         (fn [id] ((:resources registry) id)))
   :add-context-message (setting-handler client :add-context-message! :message)
   :add-bash-result (fn [command]
                      (setting! client command :add-bash-result!
                                [(:shell-command command) (:result command)
                                 (:exclude-from-context command)]))
   :refresh-resources (setting-handler client :refresh-resources! :kinds)
   :branch-summary (fn [command]
                     (on-session client command
                                 (fn [id]
                                   (let [request-id (:id command)
                                         signal (atom (boolean (:aborted? command)))]
                                     (swap! client assoc-in
                                            [:branch-summaries request-id] signal)
                                     (try
                                       (respond! client command
                                                 (protocol/success
                                                  :branch-summary
                                                  {:value
                                                   ((:branch-summary! registry)
                                                    id (:entries command)
                                                    (:custom-instructions command)
                                                    signal
                                                    (:replace-instructions? command))}))
                                       (finally
                                         (swap! client update :branch-summaries
                                                dissoc request-id)))))))
   :abort-branch-summary (fn [command]
                           (on-session client command
                                       (fn [_id]
                                         (when-let [signal (get-in @client
                                                                   [:branch-summaries
                                                                    (:request-id command)])]
                                           (reset! signal true))
                                         (respond! client command
                                                   (protocol/success
                                                    :abort-branch-summary nil)))))
   :set-resource (fn [command]
                   (on-session client command
                               (fn [id]
                                 (respond! client command
                                           (protocol/success
                                            :set-resource
                                            {:changed ((:set-resource! registry)
                                                       id (select-keys command
                                                                       [:kind :name
                                                                        :scope :value]))})))))
   :set-active-tools (fn [command]
                       (on-session client command
                                   (fn [id]
                                     ((:set-active-tools registry) id (:names command))
                                     (respond! client command
                                               (protocol/success :set-active-tools nil)))))
   :respond (fn [command]
              (let [attached (:session @client)
                    answer (protocol/respond-answer command)]
                (cond
                  (nil? attached)
                  (fail! client command "respond requires an attached session")

                  (and (:session command) (not= (:session command) attached))
                  (fail! client command
                         "respond targets a session this client is not attached to")

                  (not (map? answer))
                  (fail! client command "respond :answer must be an EDN map")

                  :else
                  (respond! client command
                            (protocol/success
                             :respond
                             {:answered ((:respond! registry) attached command
                                                              (:id @client))})))))

   :set-model (fn [command]
                (setting! client command :set-model-by-id!
                          [(:provider command) (:model-id command)]))
   :switch-model (fn [command]
                   (setting! client command :switch-model-by-id!
                             [(:provider command) (:model-id command)
                              (:thinking-level command)]))
   :cycle-model (fn [command] (cycle-model! client command))
   :set-thinking-level (setting-handler client :set-thinking-level! :level)
   :cycle-thinking-level (fn [command]
                           (setting! client command :cycle-thinking-level! []))
   :set-config (setting-handler client :set-config! :config)
   :set-scoped-models (setting-handler client :set-scoped-models! :models)
   :set-run-options (setting-handler client :set-run-options! :options)
   :set-auto-compact (fn [command]
                       (setting! client command :set-auto-compaction!
                                 [(:enabled command)]))
   :set-steering-mode (setting-handler client :set-steering-mode! :mode)
   :set-follow-up-mode (setting-handler client :set-follow-up-mode! :mode)
   :set-block-images (setting-handler client :set-block-images! :blocked?)
   :set-http-idle-timeout (setting-handler client :set-http-idle-timeout-ms! :ms)
   :set-http-total-timeout (setting-handler client :set-http-total-timeout-ms! :ms)
   :refresh-loop-stages (fn [command]
                          (setting! client command :refresh-loop-stages! []))
   :apply-run-tools (setting-handler client :apply-run-tools! :entries)
   :clear-queues (fn [command]
                   (setting! client command :clear-queues! []))
   :queue-compaction-message (fn [command]
                               (setting! client command :queue-compaction-message!
                                         [(:message command) (:mode command)]))
   :abort-compaction (fn [command]
                       (setting! client command :abort-compaction! []))
   :clear-compaction-queue (fn [command]
                             (setting! client command :clear-compaction-queue! []))
   :set-session-name (setting-handler client :set-session-name! :name)
   :rename-session (fn [command]
                     (respond! client command
                               (protocol/success
                                :rename-session
                                {:value ((:rename-session! registry)
                                         (:path command) (:name command)
                                         (:base-dir command))})))
   :delete-session (fn [command]
                     (respond! client command
                               (protocol/success
                                :delete-session
                                ((:delete-session! registry) (:path command)
                                                             (:base-dir command)))))
   :export-session (fn [command]
                     (on-session client command
                                 (fn [id]
                                   (respond! client command
                                             (protocol/success
                                              :export-session
                                              {:path
                                               ((:export! registry) id
                                                                    (select-keys command
                                                                                 [:format :path]))})))))
   :rebuild-system-prompt
   (fn [command]
     (setting! client command :rebuild-system-prompt!
               [(select-keys command [:custom-prompt :append-prompt :cwd
                                      :context-files :prompt-guidelines])]))
   :new-session (fn [command]
                  (move! client command :new-session!
                         (let [opts (cond-> (select-keys command [:cwd])
                                      (seq (:create-opts command))
                                      (assoc :create-opts (:create-opts command)))]
                           (when (seq opts) [opts]))))
   :import-session (fn [command]
                     (move-stored! client command :import-session!))
   :fork (fn [command] (move! client command :fork! [(:entry-id command)]))
   :fork-from (fn [command] (move! client command :fork-from! [(:path command)]))
   :plan-session-import
   (fn [command]
     (on-session client command
                 (fn [id]
                   (let [plan ((:plan-session-import registry) id (:path command))]
                     (check-stored-cwd! (:world @client) (:source plan))
                     (respond! client command
                               (protocol/success
                                :plan-session-import
                                {:plan plan}))))))
   :folder-completions
   (fn [command]
     (respond! client command
               (protocol/success
                :folder-completions
                {:items (world/folder-completions (:world @client)
                                                  (:prefix command))})))
   :clone (fn [command] (move! client command :clone! []))
   :switch-session (fn [command]
                     (move-stored! client command :resume-session!))
   :branch-session
   (fn [command]
     (on-session client command
                 (fn [id]
                   (respond! client command
                             (protocol/success
                              :branch-session
                              {:value
                               ((:branch-session! registry) id
                                                            (select-keys command
                                                                         [:old-leaf :target-leaf
                                                                          :summary-result :label
                                                                          :from-extension?]))})))))
   :compact (fn [command]
              (setting! client command :request-compaction!
                        [(:custom-instructions command)
                         {:keep-user-turns (:keep-user-turns command)}]))
   :read-session-header
   (fn [command]
     (let [header ((:read-session-header registry)
                   (:path command) (:base-dir command))]
       (respond! client command
                 (protocol/success :read-session-header
                                   {:header header
                                    :missing-cwd (views/missing-cwd header)}))))
   :render-session-html
   (fn [command]
     (on-session client command
                 (fn [id]
                   (respond! client command
                             (protocol/success :render-session-html
                                               {:html ((:render-html! registry) id)})))))
   :resume-command
   (fn [command]
     (on-session client command
                 (fn [id]
                   (let [info ((:resume-info registry) id)]
                     (respond! client command
                               (protocol/success
                                :resume-command
                                {:resume info
                                 :value (when (and (:tty? command) info)
                                          (session-resume/format-args
                                           (:argv info)))}))))))
   :get-tree (query client :get-tree (fn [id] {:tree ((:tree registry) id)}))})

(defn- send!
  "Serve COMMAND through the client's HANDLERS table under the connection's
   world defaults and trust boundary. The command is projected to EDN-safe data
   first; a malformed command, a non-EDN payload, a refused path or create
   option and a handler that throw are that command's failure, not the
   connection's."
  [client handlers command]
  (try
    (let [projected (protocol/project-command command)
          world (:world @client)
          command (world/apply-world world projected)
          _ (when (= :set-config (:type command))
              (world/check-config! world (:config command)))]
      (if-let [handler (get handlers (:type command))]
        (handler command)
        (fail! client command
               (str "Unknown command: " (pr-str (:type command))))))
    (catch Throwable t
      (fail! client command (or (ex-message t) (str t))))))

(defn- client
  [registry world]
  (let [client (stream/state
                {:id (str "client-" (random-uuid))
                 :registry registry
                 :world world
                 :closed? false
                 :branch-summaries {}})
        handlers (command-handlers client registry)]
    (concurrent/spawn (fn [] (stream/listen! client)))
    {:id (:id @client)
     :set-world! (fn [world]
                   (swap! client assoc :world world)
                   nil)
     :protocol-version protocol/protocol-version
     :capabilities protocol/protocol-capabilities
     :send! (fn [command] (send! client handlers command))
     :request! (fn [request]
                 (let [session (when (seq (:listeners @client))
                                 (:session @client))]
                   (if-let [{:keys [value]} (request-ui! client session request)]
                     value
                     protocol/no-listener)))
     :records (fn [] (:records @client))
     :session (fn [] (:session @client))
     :set-local-ui! (fn [ui]
                      ((:set-local-ui! (:registry @client)) ui))
     :subscribe! (fn
                   ([id listener] (stream/subscribe! client id listener false))
                   ([id listener {:keys [replay?]}]
                    (stream/subscribe! client id listener replay?)))
     :remote? false
     :replay-on-subscribe? true
     :unsubscribe! (fn [id] (stream/unsubscribe! client id))
     :ui! (fn [record]
            (when-let [session (:session @client)]
              ((:ui! (:registry @client)) session record)))
     :close! (fn []
               (swap! client assoc :closed? true)
               (doseq [[_ signal] (:branch-summaries @client)]
                 (reset! signal true))
               (swap! client assoc :branch-summaries {})
               (when-let [session (:session @client)]
                 ((:detach! (:registry @client)) session (:id @client))
                 (swap! client assoc :session nil)
                 (stream/reset-session! client))
               (stream/close! client))}))

(defn service
  "The `:client` value: `:connect!` returns a fresh in-process client. The
   optional auth map carries the run's cwd and creation options and becomes
   the connection's world defaults, exactly as the socket handshake does on
   the server. DEFAULTS (a map or a 0-arg fn returning one) carries the hub
   process defaults — `:settings` with the resolved session root — merged
   under the connection's own auth, so in-process and server clients use the
   same hub root."
  ([registry] (service registry nil))
  ([registry defaults]
   (when-not (fn? (:attach! registry))
     (throw (ex-info "a client needs the :sessionRegistry service"
                     {:type :kmet.app/incomplete-service :missing :sessionRegistry})))
   (let [defaults-fn (fn []
                       (assoc (or (if (fn? defaults) (defaults) defaults) {})
                              :trusted? true))
         connect! (fn
                    ([] (client registry (world/auth-world (defaults-fn) {})))
                    ([auth] (client registry (world/auth-world (defaults-fn) auth))))]
     {:remote? false
      :connect! connect!})))

(defn- serve
  "The `:client` row: the in-process transport over the session registry. Its
   connection world uses the hub's loaded settings, the same defaults the
   server hands a socket connection."
  [ctx _config]
  (let [scope (:parent ctx)]
    (srce/provide! ctx :client
                   (service (srce/get ctx :sessionRegistry)
                            (fn [] {:settings (some-> (srce/get scope :world)
                                                      :config)}))
                   {:in scope})))

(srce/defplugin plugin
  {:name :client
   :inject [:sessionRegistry]
   :provide #{:client}
   :apply serve})
