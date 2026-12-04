(ns kmet.ui.client
  "The TUI's client boundary.

   The interactive front end reads and writes this namespace; it does not
   require the engine's runtime, lifecycle, submission or event namespaces
   directly. Stable state (config, cwd, model, thinking, scoped models, run
   options, shell) uses the attached `:client` connection's EDN projection.
   Live state, session reads, resources, active-tool prompt data, submission,
   events, branch summaries, settings, session moves, imports and prompt
   rebuilds are commands. Extension UI dialogs use the client's
   request/respond pair. The in-process extension host (its context and
   runtime functions) stays local-only by design, because it is not EDN. A test
   engine or a composition without a registry falls back to the local engine
   accessors.

   The require guard (`kmet.ui.test-client-guard`) fails when a TUI namespace
   adds a direct engine require again."
  (:require [babashka.fs :as fs]
            [kmet.ai.models :as models]
            [kmet.app.debug :as debug]
            [kmet.app.events :as events]
            [kmet.app.model-resolver :as resolver]
            [kmet.app.protocol :as protocol]
            [kmet.app.session.export :as session-export]
            [kmet.app.session.lifecycle :as lifecycle]
            [kmet.app.session.runtime :as runtime]
            [kmet.app.session.submission :as submission]
            [kmet.app.session.tree :as session-tree]))

;; ─── client state ─────────────────────────────────────────────────────────

(def ^:private state-record-types
  "Records that can change a cached stable field: the first agent start (the
   session leaves its pre-agent state and gains a model), the model/thinking
   events, a session start and an unknown stream gap. Run flags, queues, the
   system prompt and tool selection read live, so their events need no
   invalidation."
  #{:agent-start :model-select :thinking-level-select :session-start
    :stream-gap})

(defn state-record?
  "Whether RECORD can change a session-state field, so a cached view must be
   discarded before the next read."
  [record]
  (contains? state-record-types (:type record)))

(defn- reset-cache!
  [engine k]
  (when-let [cache (get engine k)]
    (reset! cache nil))
  nil)

(defn invalidate-state!
  "Drop ENGINE's cached state view; the next read asks the client."
  [engine]
  (reset-cache! engine :tui-state))

(def ^:private session-record-types
  "Records that appended session entries, so the cached session must refetch
   their suffix before a footer/tree read."
  #{:message-start :message-end :tool-execution-end :user-bash
    :model-select :thinking-level-select :compaction-end :session-compact
    :session-info-changed :session-start :session-tree :queue-update})

(defn session-record? [record]
  (contains? session-record-types (:type record)))

(defn invalidate-session!
  "Mark ENGINE's cached session stale; the next read refetches the appended
   entries."
  [engine]
  (when-let [cache (:tui-session engine)]
    (swap! cache (fn [v] (assoc (or v {}) :dirty? true))))
  nil)

(defn reset-session!
  "Drop ENGINE's cached session (a session move); the next read fetches the
   new session from zero."
  [engine]
  (reset-cache! engine :tui-session))

(defn- client-conn [engine] (:tui-client engine))

(defn remote-service?
  "Whether CLIENT is a remote transport service (the socket row), rather than
   the in-process client over this process's registry."
  [client]
  (true? (:remote? client)))

(defn remote?
  "Whether ENGINE reads through a remote connection."
  [engine]
  (true? (:remote? (client-conn engine))))

(def no-client
  "The value `request!` answers when no attached client can answer a UI
   request; the caller's local dialog surface answers instead."
  ::no-client)

(defn request!
  "Ask the attached client to answer a UI request (a dialog) and block for its
   answer. `no-client` when no client is attached or no listener can answer."
  [engine request]
  (if-let [conn (client-conn engine)]
    (if-let [request! (:request! conn)]
      (let [answer (request! request)]
        (if (= answer protocol/no-listener) no-client answer))
      no-client)
    no-client))

(defn- client-data
  "COMMAND's :data when the attached client succeeds; nil on failure or no
   client."
  [engine command]
  (when-let [conn (client-conn engine)]
    (let [response ((:send! conn) command)]
      (when (:success response)
        (:data response)))))

(defn- command-failure [response]
  (throw (ex-info (str "client command failed: "
                       (pr-str (:command response)) " " (:error response))
                  {:type :kmet.ui/command-failed
                   :command (:command response)
                   :error (:error response)})))

(defn- state-view
  "The attached client's EDN session state, refreshing it when the cache was
   invalidated. Nil when ENGINE has no client attachment (a test engine or a
   composition without a registry), so the local engine fallback stays in use."
  [engine]
  (when-let [cache (:tui-state engine)]
    (or @cache
        (when-let [data (client-data engine {:type :get-state})]
          (reset! cache data)
          data))))

(defn- view-read
  "KEY from the client state view, or FALLBACK when no client is attached."
  [engine key fallback]
  (if-let [view (state-view engine)]
    (get view key)
    (fallback)))

(defn- live-view
  "The run's live fields from the attached client, or nil when it fails."
  [engine]
  (client-data engine {:type :get-live-state}))

(defn- live-read
  "KEY from the client's live view, or FALLBACK without a client."
  [engine key fallback]
  (if-let [view (live-view engine)]
    (get view key)
    (fallback)))

(defn- mutate!
  "Send COMMAND through the attached client and return its :value; FALLBACK
   is the local engine call for a composition without a client."
  [engine command fallback]
  (if-let [conn (client-conn engine)]
    (let [response ((:send! conn) command)]
      (invalidate-state! engine)
      (if (:success response)
        (do (invalidate-session! engine)
            (get-in response [:data :value]))
        (command-failure response)))
    (fallback)))

(defn- mutate-nil!
  "MUTATE! COMMAND, discarding its value."
  [engine command fallback]
  (mutate! engine command fallback)
  nil)

(defn- command-data!
  "COMMAND's :data through the attached client; a failure throws."
  [engine command]
  (let [response ((:send! (client-conn engine)) command)]
    (if (:success response)
      (:data response)
      (command-failure response))))

(def ^:private setting-specs
  "The one-value settings commands: setting -> [command type, field, local fn]."
  {:set-active-tools! [:set-active-tools :names runtime/set-active-tools!]
   :set-auto-compact! [:set-auto-compact :enabled runtime/set-auto-compact!]
   :set-block-images! [:set-block-images :blocked? runtime/set-block-images!]
   :set-compactor! [:set-compactor :compactor runtime/set-compactor!]
   :set-config! [:set-config :config runtime/set-config!]
   :set-follow-up-mode! [:set-follow-up-mode :mode runtime/set-follow-up-mode!]
   :set-http-idle-timeout-ms! [:set-http-idle-timeout :ms
                               runtime/set-http-idle-timeout-ms!]
   :set-http-total-timeout-ms! [:set-http-total-timeout :ms
                                runtime/set-http-total-timeout-ms!]
   :set-run-options! [:set-run-options :options runtime/set-run-options!]
   :set-scoped-models! [:set-scoped-models :models runtime/set-scoped-models!]
   :set-session-name! [:set-session-name :name runtime/set-session-name!]
   :set-steering-mode! [:set-steering-mode :mode runtime/set-steering-mode!]
   :set-thinking-level! [:set-thinking-level :level runtime/set-thinking-level!]})

(defn- set-cmd!
  "Send SETTING with VALUE through the attached client and return its value."
  [engine setting value]
  (let [[type field local] (setting-specs setting)]
    (mutate! engine (assoc {:type type} field value) #(local engine value))))

;; runtime: state and settings
(defn active-tools
  "The active tools' prompt-facing fields, or the live Tool records without a
   client. `/reload` only needs names, snippets and guidelines."
  [engine]
  (if (client-conn engine)
    (command-data! engine {:type :get-active-tools})
    (runtime/active-tools engine)))

(defn add-bash-result! [engine command result exclude-from-context?]
  (mutate! engine {:type :add-bash-result :shell-command command
                   :result result :exclude-from-context exclude-from-context?}
           #(runtime/add-bash-result! engine command result exclude-from-context?))
  nil)

(defn add-context-message! [engine message]
  (mutate-nil! engine {:type :add-context-message :message message}
               #(runtime/add-context-message! engine message)))
(defn agent-ctx
  "The ctx local extensions run on: the root a remote TUI was booted on,
   else the live agent's child ctx."
  [engine]
  (if (remote? engine)
    (:ctx engine)
    (runtime/agent-ctx engine)))

(defn apply-run-tools! [engine entries]
  (mutate! engine {:type :apply-run-tools :entries entries}
           #(runtime/apply-run-tools! engine entries)))

(defn cancel-signal [engine]
  (live-read engine :cancel-signal #(runtime/cancel-signal engine)))

(defn clear-compaction-queue! [engine]
  (mutate-nil! engine {:type :clear-compaction-queue}
               #((:clear-compaction-queue! engine))))

(defn clear-queues! [engine]
  (mutate-nil! engine {:type :clear-queues}
               #(runtime/clear-queues! engine)))

(defn abort! [engine]
  (if (client-conn engine)
    (command-data! engine {:type :abort})
    ((:cancel! engine) nil)))

(defn abort-compaction! [engine]
  (mutate-nil! engine {:type :abort-compaction}
               #((:abort-compaction! engine))))

(defn compacting? [engine]
  (boolean (live-read engine :compacting?
                      #(runtime/compacting? engine))))

(defn compaction-queued [engine]
  (or (live-read engine :compaction-queued
                 #(runtime/compaction-queued engine))
      []))

(defn config [engine]
  (view-read engine :config #(runtime/config engine)))

(defn cwd [engine]
  (view-read engine :cwd #(runtime/cwd engine)))

(defn continue-run! [engine]
  (if (client-conn engine)
    (:disposition (command-data! engine {:type :continue}))
    ((:send! engine) nil {:target :next-turn})))

(defn cycle-model!
  ([engine] (cycle-model! engine 1))
  ([engine direction]
   (mutate! engine {:type :cycle-model :direction direction}
            #(runtime/cycle-model! engine direction))))

(defn cycle-thinking-level! [engine]
  (mutate! engine {:type :cycle-thinking-level}
           #(runtime/cycle-thinking-level! engine)))

(defn- client-tools
  "The live tool view from the attached client, or nil when it fails."
  [engine]
  (client-data engine {:type :get-tools}))

(defn tools-view
  "The live tool table (name -> metadata) and enabled names. Read through the
   client, not the cached state: an extension can change the session selection
   without a state-affecting event."
  [engine]
  (if-let [{:keys [tools enabled]} (client-tools engine)]
    {:table (into {} (map (juxt :name identity)) tools)
     :enabled (set enabled)}
    {:table (or (runtime/tool-table engine) {})
     :enabled (set (or (runtime/enabled-tool-names engine) #{}))}))

(defn ensure-cwd-session-dir [base-dir cwd]
  (runtime/ensure-cwd-session-dir base-dir cwd))
(defn extension-context
  "The extension context over the remote client's state, or the live local
   engine's when the connection is in-process/none."
  [engine]
  (if (remote? engine)
    (let [view (state-view engine)
          provider (:provider view)
          model-id (:model view)]
      {:model (or (when (and provider model-id)
                    (models/get-model provider model-id))
                  (:model-record view))
       :scoped-models (resolver/scoped-models-for-context
                       (:scoped-models view) provider)
       :thinking-level (:thinking-level view)})
    (runtime/extension-context engine)))
(defn extension-runtime [engine] (runtime/extension-runtime engine))
(defn find-recent-session [base-dir cwd] (runtime/find-recent-session base-dir cwd))

(defn generate-branch-summary
  [engine entries custom-instructions signal replace-instructions?]
  (if (client-conn engine)
    (let [request-id (str (random-uuid))
          abort! (fn [_ _ _ value]
                   (when value
                     (try
                       (command-data! engine {:type :abort-branch-summary
                                              :request-id request-id})
                       (catch Throwable t
                         (debug/log "branch-summary abort failed: " t)))))]
      (try
        (add-watch signal request-id abort!)
        (get-in (command-data! engine {:type :branch-summary
                                       :id request-id
                                       :aborted? (boolean @signal)
                                       :entries entries
                                       :custom-instructions custom-instructions
                                       :replace-instructions? replace-instructions?})
                [:value])
        (finally
          (remove-watch signal request-id))))
    (runtime/generate-branch-summary engine entries custom-instructions signal
                                     replace-instructions?)))

(defn has-queued-messages? [engine]
  (boolean (live-read engine :has-queued-messages?
                      #(runtime/has-queued-messages? engine))))

(defn model [engine]
  (view-read engine :model #(runtime/model engine)))

(defn model-record [engine]
  (view-read engine :model-record #(runtime/model-record engine)))

(defn provider [engine]
  (view-read engine :provider #(runtime/provider engine)))

(defn queue-compaction-message! [engine message mode]
  (mutate! engine {:type :queue-compaction-message
                   :message message :mode mode}
           #((:queue-compaction-message! engine) message mode))
  nil)

(defn- drop-record-listener!
  [conn id]
  (when-let [unsubscribe (:unsubscribe! conn)]
    (unsubscribe id))
  nil)

(defn- compaction-listener
  "A one-shot listener for REMOTE's `:compaction-end` record. It reports the
   same outcome the local request's callbacks do and removes itself."
  [conn id on-complete on-error]
  (let [done? (atom false)
        finish! (fn [f]
                  (when (compare-and-set! done? false true)
                    (drop-record-listener! conn id)
                    (try (f)
                         (catch Throwable t
                           (debug/log "compaction callback failed: " t)))))]
    (fn [record]
      (when (and (= :compaction-end (:type record))
                 (= :manual (:reason record)))
        (cond
          (:aborted record)
          (finish! #(when on-complete (on-complete :aborted)))

          (:error-message record)
          (finish! #(when on-error
                      (on-error (ex-info (:error-message record)
                                         {:type :compaction-failed}))))

          (some? (:result record))
          (finish! #(when on-complete (on-complete true)))

          :else
          (finish! #(when on-complete (on-complete false))))))))

(defn request-compaction!
  "Request a compaction. The in-process path calls the engine directly; a
   remote path sends the serializable request and bridges the completion
   callbacks from the session's `:compaction-end` record."
  [engine custom-instructions opts]
  (if (remote? engine)
    (let [conn (client-conn engine)
          callbacks? (or (:on-complete opts) (:on-error opts))
          listener-id (str "compact-" (random-uuid))
          listener (when callbacks?
                     (compaction-listener conn listener-id
                                          (:on-complete opts) (:on-error opts)))]
      (when listener
        ((:subscribe! conn) listener-id listener))
      (try
        (let [result (mutate! engine
                              (cond-> {:type :compact
                                       :custom-instructions custom-instructions}
                                (some? (:keep-user-turns opts))
                                (assoc :keep-user-turns (:keep-user-turns opts)))
                              #((:request-compaction! engine) custom-instructions opts))]
          ;; `:compacting` starts nothing; the caller reports the refusal.
          (when (and listener (= :compacting result))
            (drop-record-listener! conn listener-id))
          result)
        (catch Throwable t
          (when listener (drop-record-listener! conn listener-id))
          (throw t))))
    ((:request-compaction! engine) custom-instructions opts)))

(defn queues [engine]
  (live-read engine :queues #(runtime/queues engine)))

(defn refresh-loop-stages! [engine]
  (mutate-nil! engine {:type :refresh-loop-stages}
               #(runtime/refresh-loop-stages! engine)))

(defn refresh-resources! [engine kinds]
  (mutate-nil! engine {:type :refresh-resources :kinds kinds}
               #(runtime/refresh-resources! engine kinds)))

(defn reset-resources! [engine]
  (reset-cache! engine :tui-resources))

(defn- resource-rows [data kind]
  (filterv #(= kind (:type %)) (:available data)))

(defn resources
  "The client's `:resources` service shape over the projected catalog, so the
   in-process config/autocomplete selectors use the same reads and writes a
   remote client will. A composition without a client keeps the live service."
  [engine]
  (if-let [cache (:tui-resources engine)]
    (let [load! (fn []
                  (let [data (command-data! engine {:type :get-resources})]
                    (reset! cache data)
                    data))
          data (fn [] (or @cache (load!)))
          row (fn [kind name]
                (some #(when (= name (:name %)) %) (resource-rows (data) kind)))
          write! (fn [command] (command-data! engine command) (load!))]
      {:catalog (fn [kind] (resource-rows (data) kind))
       :unavailable (fn [kind scope]
                      (filterv #(= kind (:type %))
                               (get-in (data) [:unavailable scope])))
       :available? (fn [kind name] (some? (row kind name)))
       :global-selected? (fn [kind name] (boolean (:global? (row kind name))))
       :project-state (fn [kind name]
                        (or (:project-state (row kind name)) :inherit))
       :selected? (fn [kind name] (boolean (:selected? (row kind name))))
       :selected-names (fn [kind names]
                         (into #{} (filter #(:selected? (row kind %))) names))
       :enabled? (fn [kind name] (boolean (:enabled? (row kind name))))
       :enabled-names (fn [kind]
                        (into #{} (map :name)
                              (filter :enabled? (resource-rows (data) kind))))
       :set-global! (fn [kind name value]
                      (write! {:type :set-resource :kind kind :name name
                               :scope :global :value value}))
       :set-project! (fn [kind name value]
                       (write! {:type :set-resource :kind kind :name name
                                :scope :project :value value}))})
    (runtime/resources engine)))

(defn run-options [engine]
  (view-read engine :run-options #(runtime/run-options engine)))

(defn scoped-models [engine]
  (view-read engine :scoped-models #(runtime/scoped-models engine)))

(declare client-session)

(defn- fetch-session!
  "Refetch SESSION-CACHE's suffix (or the whole session when CURRENT is nil)
   and return the client-side session map."
  [engine current]
  (when-let [conn (client-conn engine)]
    (let [since (or (:count current) 0)
          response ((:send! conn) {:type :get-session :since since})]
      (when (:success response)
        (let [{:keys [session header entries leaf-id count]} (:data response)
              old (:record current)
              same? (= (:id old) (:id session))]
          (if (and old (not same?) (pos? since))
            (do (reset! (:tui-session engine) nil)
                (client-session engine))
            (let [record (if same?
                           (do (swap! (:entries old) into entries)
                               (reset! (:leaf-id old) leaf-id)
                               (assoc old :header header :file (:file session)))
                           {:id (:id session)
                            :file (:file session)
                            :header header
                            :entries (atom (vec entries))
                            :leaf-id (atom leaf-id)
                            :lock (Object.)})]
              (reset! (:tui-session engine)
                      {:record record :count count :dirty? false})
              record)))))))

(defn- client-session [engine]
  (when-let [cache (:tui-session engine)]
    (let [current @cache]
      (if (and current (not (:dirty? current)))
        (:record current)
        (fetch-session! engine current)))))

(defn session [engine]
  (or (client-session engine) (runtime/session engine)))

(defn live-session
  "The engine's current session for move orchestration: the remote session
   snapshot a remote engine keeps, else the live local engine's."
  [engine]
  (if (remote? engine)
    (or (some-> engine :session deref) (session engine))
    (runtime/session engine)))

(defn front-end-session
  "The session a front end installs after a move: a freshly fetched client
   session over a remote connection, else the local engine's live session."
  [engine]
  (if (remote? engine)
    (do (reset-session! engine)
        (session engine))
    (live-session engine)))

(defn- end-move!
  "Consume ENGINE's move marker after COMMAND's response. A gap seen before
   the response already made the gap handler skip; a gap after it matches the
   moved id. Either way the initiator must not replay the move again. A move
   that keeps the session id (a branch) leaves no marker."
  [engine result previous-id]
  (when-let [move (:session-move engine)]
    (let [id (get-in result [:session :id])]
      (cond
        (= :seen @move) (reset! move nil)
        (and id (not= id previous-id)) (reset! move id)
        :else (reset! move nil))))
  result)

(defn- move-command!
  "A session-moving command through the attached client, or FALLBACK on a
   composition without one. The client follows the move itself; the session
   cache is dropped because the moved session replays from zero. A remote TUI
   marks the move so the reset gap does not replay the same move a second
   time."
  [engine command fallback]
  (let [move (:session-move engine)
        conn (client-conn engine)
        previous-id (when-let [session (:session conn)] (session))]
    (when move (reset! move :pending))
    (let [result (try
                   (if conn
                     (mutate! engine command fallback)
                     (fallback))
                   (catch Throwable t
                     (when move (reset! move nil))
                     (throw t)))]
      (end-move! engine result previous-id)
      (invalidate-state! engine)
      (reset-session! engine)
      result)))

(defn client-attached?
  "Whether ENGINE reads and mutates through an attached client."
  [engine]
  (boolean (client-conn engine)))

(defn new-session!
  "Start a new session. OPTS may carry `:create-opts`, persisted on the new
   session's header; without a client it passes to the local engine call."
  ([engine] (new-session! engine nil))
  ([engine opts]
   (move-command! engine
                  (cond-> {:type :new-session}
                    opts (assoc :create-opts opts))
                  #((:new-session! engine) opts))))

(defn fork!
  "Fork at ENTRY-ID and follow the fork."
  [engine entry-id]
  (move-command! engine {:type :fork :entry-id entry-id}
                 #((:fork! engine) entry-id)))

(defn clone!
  "Clone the live session at its current leaf and follow the clone."
  [engine]
  (move-command! engine {:type :clone} #((:clone! engine))))

(defn switch-session!
  "Load PATH, switch to it, and follow the switch."
  [engine path]
  (move-command! engine {:type :switch-session :path path}
                 #((:resume-session! engine) path)))

(defn import-session!
  "Copy PATH into the active session's directory and follow the imported
   session. The engine owns the copy, the before-switch event and the switch;
   the TUI keeps the confirmation and the local replay."
  [engine path]
  (if (client-conn engine)
    (move-command! engine {:type :import-session :path path}
                   #(lifecycle/import! engine path))
    (lifecycle/import! engine path)))

(defn branch-session!
  "Branch the live session to OPTS' leaf and follow the branch."
  [engine opts]
  (move-command! engine (assoc opts :type :branch-session)
                 #((:branch-session! engine) opts)))

(defn send-next-turn! [engine message]
  (if (client-conn engine)
    (:disposition (command-data! engine {:type :send :message message
                                         :target :next-turn}))
    ((:send! engine) message {:target :next-turn})))

(defn set-active-tools! [engine names] (set-cmd! engine :set-active-tools! names))
(defn set-auto-compact! [engine enabled?] (set-cmd! engine :set-auto-compact! enabled?))
(defn set-block-images! [engine blocked?] (set-cmd! engine :set-block-images! blocked?))
(defn set-compactor! [engine compactor] (set-cmd! engine :set-compactor! compactor))
(defn set-config! [engine config] (set-cmd! engine :set-config! config))
(defn set-follow-up-mode! [engine mode] (set-cmd! engine :set-follow-up-mode! mode))
(defn set-http-idle-timeout-ms! [engine ms] (set-cmd! engine :set-http-idle-timeout-ms! ms))
(defn set-http-total-timeout-ms! [engine ms] (set-cmd! engine :set-http-total-timeout-ms! ms))
(defn set-run-options! [engine options] (set-cmd! engine :set-run-options! options) nil)
(defn set-scoped-models! [engine models] (set-cmd! engine :set-scoped-models! models))
(defn set-session-name! [engine name] (set-cmd! engine :set-session-name! name))
(defn set-steering-mode! [engine mode] (set-cmd! engine :set-steering-mode! mode))

(defn set-entry-label! [engine entry-id label]
  (mutate! engine {:type :set-entry-label :entry-id entry-id :label label}
           #(session-tree/set-label! (runtime/session engine) entry-id label)))

(defn rebuild-system-prompt!
  "Rebuild the live system prompt from EDN OPTS; the engine adds its resources
   service and active tool records. Returns the prompt."
  [engine opts]
  (if-let [conn (client-conn engine)]
    (let [response ((:send! conn) (assoc opts :type :rebuild-system-prompt))]
      (if (:success response)
        (get-in response [:data :value])
        (command-failure response)))
    (lifecycle/rebuild-system-prompt! engine opts)))

(defn set-thinking-level! [engine level]
  (set-cmd! engine :set-thinking-level! level))

(defn shell [engine] (view-read engine :shell #(runtime/shell engine)))

(defn submit!
  "TEXT through the server's input chain; opts carries :expand? and :images."
  [engine text opts]
  (if (client-conn engine)
    (:disposition
     (command-data! engine
                    (cond-> {:type :prompt :message text}
                      (:expand? opts) (assoc :expand? true)
                      (:images opts) (assoc :images (:images opts)))))
    ((:submit! engine) text opts)))

(defn switch-model! [engine model explicit-level]
  (mutate! engine {:type :switch-model
                   :provider (:provider model)
                   :model-id (:id model)
                   :thinking-level explicit-level}
           #(runtime/switch-model! engine model explicit-level)))

(defn system-prompt [engine]
  (if (client-conn engine)
    (:system-prompt (command-data! engine {:type :get-system-prompt}))
    (runtime/system-prompt engine)))

(defn thinking-level [engine]
  (view-read engine :thinking-level #(runtime/thinking-level engine)))

(defn turn-running? [engine]
  (boolean (live-read engine :turn-running?
                      #(runtime/turn-running? engine))))

;; lifecycle and submission: the session moves and the input chain
(defn emit-session-start-async! [engine payload]
  (if (client-conn engine)
    (command-data! engine {:type :emit-session-start :event payload})
    (lifecycle/emit-session-start-async! engine payload)))

(defn execute-extension-command! [engine text]
  (if (client-conn engine)
    (let [value (get-in (command-data! engine
                                       {:type :execute-extension-command
                                        :message text})
                        [:value])]
      (invalidate-session! engine)
      value)
    (submission/execute-extension-command! text)))

(defn extension-command? [engine text]
  (if (client-conn engine)
    (boolean (get-in (command-data! engine {:type :extension-command?
                                            :message text})
                     [:extension-command?]))
    (submission/extension-command? text)))

;; events: the TUI's subscription and emission seam
(defn emit! [engine event]
  (if (client-conn engine)
    (:value (command-data! engine {:type :emit-event :event event}))
    (events/emit! (runtime/agent-ctx engine) event)))

(defn on-every [ctx listener]
  (events/on-every ctx listener))

(defn unsubscribe!
  "Release a subscription: an event subscription record, or the close fn a
   client attachment returns."
  [subscription]
  (if (fn? subscription)
    (subscription)
    (events/unsubscribe! subscription)))

;; client: the session transport the TUI attaches through
(defn connect!
  "Open CLIENT. The two-arity form passes auth overrides (a remote run's
   loaded config) to the transport."
  ([client] ((:connect! client)))
  ([client auth] ((:connect! client) auth)))
(defn send! [conn command] ((:send! conn) command))

(defn session-from-view
  "Build the session map the TUI's reads expect from a `get-session` response's
   data: id, file, header and the entry/leaf atoms. A remote session has no
   local file to load, so the client's view is the front end's session."
  [{:keys [session header entries leaf-id]}]
  {:id (:id session)
   :file (:file session)
   :header header
   :entries (atom (vec entries))
   :leaf-id (atom leaf-id)
   :lock (Object.)})

(defn- session-view
  "CONN's session view (from zero), or a command failure."
  [conn]
  (let [response ((:send! conn) {:type :get-session :since 0})]
    (if (:success response)
      (:data response)
      (command-failure response))))

(defn session-for-command!
  "Send COMMAND (create/load/resolve session) on CONN and return the session
   view the TUI renders from. A refused command throws."
  [conn command]
  (let [response ((:send! conn) command)]
    (if (:success response)
      (session-from-view (session-view conn))
      (throw (ex-info (str "remote session failed: " (:error response))
                      {:type :kmet.app/remote-session-failed
                       :command command
                       :error (:error response)})))))

(defn export-session!
  "Export the attached session on the server, or the local engine when no
   client is attached. OPTS: `:format` (`:html`/`:ednl`) and `:path`."
  [engine {:keys [format path]}]
  (if (client-conn engine)
    (get-in (command-data! engine {:type :export-session
                                   :format (or format :html)
                                   :path path})
            [:path])
    (if (= :ednl format)
      (session-export/export-to-ednl! (runtime/session engine) path)
      (runtime/export-html! engine {:path path}))))

(defn session-loaders
  "The resume selector's loaders over a remote client, or nil for the local
   engine. CWD is the project the current scope lists; the server's session
   info carries its recorded cwd. The map also carries the remote rename and
   delete operations so the selector edits the server's log, not a local
   file."
  [engine cwd]
  (when (remote? engine)
    (let [conn (client-conn engine)
          list! (fn []
                  (let [response ((:send! conn) {:type :list-sessions})]
                    (if (:success response)
                      (get-in response [:data :sessions] [])
                      [])))
          canonical (try (str (fs/canonicalize cwd))
                         (catch Throwable _ cwd))
          current? (fn [info]
                     (let [c (:cwd info)]
                       (or (= cwd c) (= canonical c))))
          send! (fn [command]
                  (let [response ((:send! conn) command)]
                    (if (:success response)
                      (:data response)
                      (command-failure response))))]
      {:current (fn [_ _] (filterv current? (list!)))
       :all (fn [_ _] (list!))
       :rename (fn [path name]
                 (let [value (:value (send! {:type :rename-session
                                             :path path :name name}))]
                   (invalidate-session! engine)
                   value))
       :delete (fn [path]
                 (send! {:type :delete-session :path path}))})))

(defn subscribe! [conn id listener]
  (if (:replay-on-subscribe? conn)
    ((:subscribe! conn) id listener {:replay? true})
    ((:subscribe! conn) id listener)))

(defn close! [conn] ((:close! conn)))
(defn ui!
  "Publish an extension UI record on CONN's session stream. Delivery is
   best-effort: a protocol failure must not break the extension call that the
   local UI already rendered."
  [conn record]
  (try
    ((:ui! conn) record)
    (catch Throwable t
      (debug/log "extension UI record not published: " t)
      nil)))
