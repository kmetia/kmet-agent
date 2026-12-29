(ns kmet.ui.client
  "The TUI's protocol client boundary.

   The interactive front end reads and writes this namespace; it does not
   require the engine's runtime, lifecycle, submission or event namespaces
   directly. Stable state (config, cwd, model, thinking, scoped models, run
   options, shell) uses the attached connection's `get-state` projection.
   Live state, session reads, resources, active-tool prompt data, submission,
   events, branch summaries, settings, session moves, imports, exports and
   prompt rebuilds are protocol commands on the attached connection. There is
   no local-engine or local-dialog fallback: a read without an attached
   connection has no answer and a write is an error. The in-process extension host (its ctx and runtime
   capabilities) stays local-only by design, because it is not EDN.

   The require guard (`kmet.ui.test-client-guard`) holds the explicit
   shared/client-local allowlist and fails when a TUI namespace adds a direct
   server-runtime require or an unlisted engine namespace again."
  (:require [kmet.app.debug :as debug]
            [kmet.app.model-resolver :as resolver]))

;; ─── client state ─────────────────────────────────────────────────────────

(def ^:private state-record-types
  "Records that can change a cached stable field: the first agent start (the
   session leaves its pre-agent state and gains a model), the model/thinking
   events, a session start and an unknown stream gap. Run flags, queues, the
   system prompt and tool selection read live, so their events need no
   invalidation."
  #{:agent-start :model-select :thinking-level-select :session-info-changed
    :session-state-changed :session-start :stream-gap})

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
  "Records that appended session entries or signaled a stream gap, so the
   cached session must refetch its suffix before a footer/tree read."
  #{:message-start :message-end :tool-execution-end :user-bash
    :model-select :thinking-level-select :compaction-end :session-compact
    :session-info-changed :session-state-changed :session-start :session-tree
    :queue-update :stream-gap})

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

(defn- attached-conn
  "ENGINE's attached client connection, or a composition error."
  [engine]
  (or (client-conn engine)
      (throw (ex-info "engine has no attached client connection"
                      {:type ::no-client}))))

(defn- command-failure [response]
  (throw (ex-info (str "client command failed: "
                       (pr-str (:command response)) " " (:error response))
                  {:type :kmet.ui/command-failed
                   :command (:command response)
                   :error (:error response)})))

(defn- response-data!
  "COMMAND's :data through CONN; a failed response throws."
  [conn command]
  (let [response ((:send! conn) command)]
    (if (:success response)
      (:data response)
      (command-failure response))))

(defn- client-data
  "COMMAND's :data through the attached client; nil when no client is
   attached and a failure throws."
  [engine command]
  (when-let [conn (client-conn engine)]
    (response-data! conn command)))

(defn- state-view
  "The attached client's EDN session state, refreshing it when the cache was
   invalidated. Nil without an attached connection."
  [engine]
  (when (client-conn engine)
    (let [load! (fn [] (client-data engine {:type :get-state}))]
      (if-let [cache (:tui-state engine)]
        (or @cache
            (let [data (load!)]
              (reset! cache data)
              data))
        (load!)))))

(defn- view-read
  "KEY from the client state view."
  [engine key]
  (get (state-view engine) key))

(defn- live-read
  "KEY from the client's live view."
  [engine key]
  (get (client-data engine {:type :get-live-state}) key))

(defn- mutate!
  "Send COMMAND through the attached client and return its :value."
  [engine command]
  (let [conn (attached-conn engine)
        response ((:send! conn) command)]
    (invalidate-state! engine)
    (if (:success response)
      (do (invalidate-session! engine)
          (get-in response [:data :value]))
      (command-failure response))))

(defn- mutate-nil!
  "MUTATE! COMMAND, discarding its value."
  [engine command]
  (mutate! engine command)
  nil)

(defn- command-data!
  "COMMAND's :data through the attached client; a failure throws."
  [engine command]
  (response-data! (attached-conn engine) command))

(def ^:private setting-specs
  "The one-value settings commands: setting -> [command type, field]."
  {:set-active-tools! [:set-active-tools :names]
   :set-auto-compact! [:set-auto-compact :enabled]
   :set-block-images! [:set-block-images :blocked?]
   :set-config! [:set-config :config]
   :set-follow-up-mode! [:set-follow-up-mode :mode]
   :set-http-idle-timeout-ms! [:set-http-idle-timeout :ms]
   :set-http-total-timeout-ms! [:set-http-total-timeout :ms]
   :set-run-options! [:set-run-options :options]
   :set-scoped-models! [:set-scoped-models :models]
   :set-session-name! [:set-session-name :name]
   :set-steering-mode! [:set-steering-mode :mode]
   :set-thinking-level! [:set-thinking-level :level]})

(defn- set-cmd!
  "Send SETTING with VALUE through the attached client and return its value."
  [engine setting value]
  (let [[type field] (setting-specs setting)]
    (mutate! engine (assoc {:type type} field value))))

;; session state and settings
(defn active-tools
  "The active tools' prompt-facing fields. `/reload` only needs names,
   snippets and guidelines."
  [engine]
  (client-data engine {:type :get-active-tools}))

(defn add-bash-result! [engine command result exclude-from-context?]
  (mutate! engine {:type :add-bash-result :shell-command command
                   :result result :exclude-from-context exclude-from-context?})
  nil)

(defn run-bash!
  "Start the hub's interactive `!`/`!!` command for the attached session.
   Returns `{:started true :bash-id id}` when the hub accepted it, or
   `{:started false :reason :busy}` when another command is already running;
   output, cancel and completion arrive as session stream records."
  [engine command exclude-from-context?]
  (command-data! engine {:type :bash
                         :command command
                         :exclude-from-context? (boolean exclude-from-context?)}))

(defn abort-bash!
  "Ask the hub to cancel the attached session's running interactive bash
   command. Returns true when one was running."
  [engine]
  (boolean (:value (client-data engine {:type :abort-bash}))))

(defn add-context-message! [engine message]
  (mutate-nil! engine {:type :add-context-message :message message}))

(defn agent-ctx
  "The ctx local extensions run on: the composition root the TUI was booted
   on. Extension-host access stays local-only; it is not EDN and has no
   protocol command."
  [engine]
  (:ctx engine))

(defn apply-run-tools! [engine entries]
  (mutate! engine {:type :apply-run-tools :entries entries}))

(defn cancel-signal [engine]
  (live-read engine :cancel-signal))

(defn clear-compaction-queue! [engine]
  (mutate-nil! engine {:type :clear-compaction-queue}))

(defn clear-queues! [engine]
  (mutate-nil! engine {:type :clear-queues}))

(defn abort! [engine]
  (command-data! engine {:type :abort}))

(defn abort-compaction! [engine]
  (mutate-nil! engine {:type :abort-compaction}))

(defn compacting? [engine]
  (boolean (live-read engine :compacting?)))

(defn compaction-queued [engine]
  (or (live-read engine :compaction-queued) []))

(defn config [engine]
  (view-read engine :config))

(defn cwd [engine]
  (view-read engine :cwd))

(defn continue-run! [engine]
  (:disposition (command-data! engine {:type :continue})))

(defn cycle-model!
  ([engine] (cycle-model! engine 1))
  ([engine direction]
   (mutate! engine {:type :cycle-model :direction direction})))

(defn cycle-thinking-level! [engine]
  (mutate! engine {:type :cycle-thinking-level}))

(defn tools-view
  "The live tool table (name -> metadata) and enabled names. Read through the
   client, not the cached state: an extension can change the session selection
   without a state-affecting event."
  [engine]
  (if-let [{:keys [tools enabled]} (client-data engine {:type :get-tools})]
    {:table (into {} (map (juxt :name identity)) tools)
     :enabled (set enabled)}
    {:table {} :enabled #{}}))

(defn extension-context
  "The extension context over the attached client's state projection. The
   model record is the hub's own (the client has no model catalog)."
  [engine]
  (let [view (state-view engine)]
    {:model (:model-record view)
     :scoped-models (resolver/scoped-models-for-context
                     (:scoped-models view) (:provider view))
     :thinking-level (:thinking-level view)}))

(defn extension-runtime
  "The local extension-host capabilities for ENGINE, or nil on a client-bound
   TUI handle."
  [engine]
  (:extension-runtime engine))

(defn generate-branch-summary
  [engine entries custom-instructions signal replace-instructions?]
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
        (remove-watch signal request-id)))))

(defn has-queued-messages? [engine]
  (boolean (live-read engine :has-queued-messages?)))

(defn model [engine]
  (view-read engine :model))

(defn model-record [engine]
  (view-read engine :model-record))

(defn provider [engine]
  (view-read engine :provider))

(defn queue-compaction-message! [engine message mode]
  (mutate! engine {:type :queue-compaction-message
                   :message message :mode mode})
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
  "Request a compaction through the attached client. The completion callbacks
   are bridged from the session's `:compaction-end` record, after any
   `:context-replaced` rebuild."
  [engine custom-instructions opts]
  (let [conn (attached-conn engine)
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
                              (assoc :keep-user-turns (:keep-user-turns opts))))]
        ;; `:compacting` starts nothing; the caller reports the refusal.
        (when (and listener (= :compacting result))
          (drop-record-listener! conn listener-id))
        result)
      (catch Throwable t
        (when listener (drop-record-listener! conn listener-id))
        (throw t)))))

(defn queues [engine]
  (live-read engine :queues))

(defn refresh-loop-stages! [engine]
  (mutate-nil! engine {:type :refresh-loop-stages}))

(defn refresh-resources! [engine kinds]
  (mutate-nil! engine {:type :refresh-resources :kinds kinds}))

(defn reset-resources! [engine]
  (reset-cache! engine :tui-resources))

(defn- resource-rows [data kind]
  (filterv #(= kind (:type %)) (:available data)))

(defn commands
  "The hub session's command catalog for FRONTEND, or nil when no attached
   client answers."
  [engine frontend]
  (:commands (client-data engine {:type :get-commands :frontend frontend})))

(defn loaded-resources
  "The hub session's loaded-resource panel data (context paths, skills, prompt
   templates), or nil when no attached client answers."
  [engine]
  (client-data engine {:type :get-loaded-resources}))

(defn local-client?
  "True when CLIENT (a connection or client service) shares this process —
   the in-process transport. A socket-attached client belongs to another
   process and has no local-only surfaces (credentials, user-scope resource
   loading)."
  [client]
  (not (true? (:remote? client))))

(defn local-process?
  "True when ENGINE's client shares this process; see `local-client?`."
  [engine]
  (local-client? (client-conn engine)))

(defn repo-root
  "The hub's package root (the nearest README.md directory) for the session
   cwd, or nil."
  [engine]
  (view-read engine :repo-root))

(defn git-branch
  "The hub's checked-out git branch for the session cwd, or nil."
  [engine]
  (view-read engine :git-branch))

(defn edit-preview
  "The hub's edit preview for RAW-PATH at CWD with EDITS — the renderer's
   preview map, computed on the hub filesystem."
  [engine raw-path cwd edits]
  (client-data engine {:type :edit-preview
                       :path raw-path
                       :cwd cwd
                       :edits edits}))

(defn available-models
  "The hub's available Model records as plain maps, cached until reload or an
   in-process auth change."
  [engine]
  (let [cache (:tui-models engine)]
    (if (and cache @cache)
      @cache
      (let [models (or (:available (client-data engine {:type :get-models})) [])]
        (when cache (reset! cache models))
        models))))

(defn resolve-models
  "The hub catalog's Model records for the scoped IDS (full \"provider/id\"),
   dropping ids the hub catalog does not know."
  [engine ids]
  (if (seq ids)
    (or (:resolved (client-data engine {:type :get-models
                                        :ids (vec ids)}))
        [])
    []))

(defn invalidate-models!
  "Drop ENGINE's cached hub model catalog (a credential or account-alias
   mutation broadcasts a models state change)."
  [engine]
  (reset-cache! engine :tui-models))

(defn save-setting!
  "Persist PATH=VALUE in the hub's global settings file (the hub owns the
   settings files; the client writes none)."
  [engine path value]
  (mutate-nil! engine {:type :save-setting :path path :value value}))

(defn save-default-model!
  "Persist PROVIDER/MODEL-ID as the hub settings default model."
  [engine provider model-id]
  (save-setting! engine [:provider] provider)
  (save-setting! engine [:model] (str model-id)))

(defn share-session!
  "Share the attached session's rendered HTML as a secret gist from the hub:
   {:url} on success, or {:status …} / {:error …}."
  [engine]
  (client-data engine {:type :share-session}))

(defn ui-state
  "The hub's current stateful extension UI snapshot for the attached session,
   or nil. A client calls this after a transport stream-gap to resync output
   state the gap dropped."
  [engine]
  (:snapshot (client-data engine {:type :get-ui-state})))

(defn reload!
  "Reload the hub's process state (extensions, models.edn, global resources) and
   this session's world/prompt; returns the reload summary map."
  [engine]
  (let [conn (attached-conn engine)
        response ((:send! conn) {:type :reload})]
    (invalidate-state! engine)
    (invalidate-session! engine)
    (reset-resources! engine)
    (reset-cache! engine :tui-models)
    (if (:success response)
      (:data response)
      (command-failure response))))

(defn resources
  "The client's `:resources` service shape over the projected catalog, so the
   config/autocomplete selectors use the same reads and writes in every
   transport."
  [engine]
  (when-let [_ (client-conn engine)]
    (let [cache (:tui-resources engine)
          load! (fn []
                  (let [data (client-data engine {:type :get-resources})]
                    (when cache (reset! cache data))
                    data))
          data (fn [] (if cache (or @cache (load!)) (load!)))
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
       :stored (fn [scope kind]
                 (get-in (data) [:stored scope kind]))
       :settings-paths (fn [] (:paths (data)))
       :set-global! (fn [kind name value]
                      (write! {:type :set-resource :kind kind :name name
                               :scope :global :value value}))
       :set-project! (fn [kind name value]
                       (write! {:type :set-resource :kind kind :name name
                                :scope :project :value value}))})))

(defn run-options [engine]
  (view-read engine :run-options))

(defn scoped-models [engine]
  (view-read engine :scoped-models))

(declare client-session)

(defn- view->record
  "Build the session map the TUI reads from a `get-session` response's data.
   `:cwd` is the hub's resolved working directory (nil when the recorded one
   is gone); `:persisted?` is the hub's file-existence answer."
  [{:keys [session header entries leaf-id]}]
  {:id (:id session)
   :file (:file session)
   :cwd (:cwd session)
   :persisted? (:persisted? session)
   :header header
   :entries (atom (vec entries))
   :leaf-id (atom leaf-id)
   :lock (Object.)})

(defn- fetch-session!
  "Refetch SESSION-CACHE's suffix (or the whole session when CURRENT is nil)
   and return the client-side session map. Nil without a client or session."
  [engine current]
  (when-let [{:keys [session header entries leaf-id count]}
             (client-data engine {:type :get-session
                                  :since (or (:count current) 0)})]
    (when (:id session)
      (let [old (:record current)
            same? (and old (= (:id old) (:id session)))]
        (if (and old (not same?) (pos? (:count current 0)))
          (do (reset-session! engine)
              (fetch-session! engine nil))
          (let [record (if same?
                         (do (swap! (:entries old) into entries)
                             (reset! (:leaf-id old) leaf-id)
                             (assoc old :header header :file (:file session)
                                    :cwd (:cwd session)
                                    :persisted? (:persisted? session)))
                         (view->record {:session session :header header
                                        :entries entries :leaf-id leaf-id}))]
            (when-let [cache (:tui-session engine)]
              (reset! cache {:record record :count count :dirty? false}))
            record))))))

(defn- client-session [engine]
  (when (client-conn engine)
    (when-let [cache (:tui-session engine)]
      (let [current @cache]
        (if (and current (not (:dirty? current)))
          (:record current)
          (fetch-session! engine current))))))

(defn session [engine]
  (or (client-session engine)
      (fetch-session! engine nil)))

(defn live-session
  "The engine's current session view from the attached client."
  [engine]
  (session engine))

(defn front-end-session
  "The session a front end installs after a move: a freshly fetched client
   session."
  [engine]
  (reset-session! engine)
  (session engine))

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
  "A session-moving command through the attached client. The client follows
   the move itself; the session cache is dropped because the moved session
   replays from zero. The TUI marks the move so the reset gap does not replay
   the same move a second time."
  [engine command]
  (let [move (:session-move engine)
        conn (attached-conn engine)
        previous-id (when-let [session (:session conn)] (session))]
    (when move (reset! move :pending))
    (let [result (try
                   (mutate! engine command)
                   (catch Throwable t
                     (when move (reset! move nil))
                     (throw t)))]
      (end-move! engine result previous-id)
      (invalidate-state! engine)
      (reset-session! engine)
      result)))

(defn new-session!
  "Start a new session. OPTS may carry `:cwd` (the folder the new session
   starts in) and `:create-opts` (persisted on the new session's header)."
  ([engine] (new-session! engine nil))
  ([engine {:keys [cwd create-opts]}]
   (move-command! engine
                  (cond-> {:type :new-session}
                    create-opts (assoc :create-opts create-opts)
                    cwd (assoc :cwd cwd)))))

(defn fork!
  "Fork at ENTRY-ID and follow the fork."
  [engine entry-id]
  (move-command! engine {:type :fork :entry-id entry-id}))

(defn clone!
  "Clone the live session at its current leaf and follow the clone."
  [engine]
  (move-command! engine {:type :clone}))

(defn switch-session!
  "Load PATH, switch to it, and follow the switch."
  [engine path]
  (move-command! engine {:type :switch-session :path path}))

(defn import-session!
  "Copy PATH into the active session's directory and follow the imported
   session. The engine owns the copy, the before-switch event and the switch;
   the TUI keeps the confirmation and the local replay."
  [engine path]
  (move-command! engine {:type :import-session :path path}))

(defn plan-session-import
  "The hub's import plan for PATH: `:source`, `:path`, `:already-stored?` and
   `:missing-cwd` (the recorded cwd when it no longer exists on the hub). A
   refused path throws the hub's reason."
  [engine path]
  (:plan (command-data! engine {:type :plan-session-import :path path})))

(defn fork-from!
  "Copy the stored session at PATH into the runtime cwd as a new session on
   the hub and follow the fork; `{:cancelled true}` when an extension vetoed
   the switch."
  [engine path]
  (move-command! engine {:type :fork-from :path path}))

(defn branch-session!
  "Branch the live session to OPTS' leaf and follow the branch."
  [engine opts]
  (move-command! engine (assoc opts :type :branch-session)))

(defn send-next-turn! [engine message]
  (:disposition (command-data! engine {:type :send :message message
                                       :target :next-turn})))

(defn set-active-tools! [engine names] (set-cmd! engine :set-active-tools! names))
(defn set-auto-compact! [engine enabled?] (set-cmd! engine :set-auto-compact! enabled?))
(defn set-block-images! [engine blocked?] (set-cmd! engine :set-block-images! blocked?))
(defn set-config! [engine config] (set-cmd! engine :set-config! config))
(defn set-follow-up-mode! [engine mode] (set-cmd! engine :set-follow-up-mode! mode))
(defn set-http-idle-timeout-ms! [engine ms] (set-cmd! engine :set-http-idle-timeout-ms! ms))
(defn set-http-total-timeout-ms! [engine ms] (set-cmd! engine :set-http-total-timeout-ms! ms))
(defn set-run-options! [engine options] (set-cmd! engine :set-run-options! options) nil)
(defn set-scoped-models! [engine models] (set-cmd! engine :set-scoped-models! models))
(defn set-session-name! [engine name] (set-cmd! engine :set-session-name! name))
(defn set-steering-mode! [engine mode] (set-cmd! engine :set-steering-mode! mode))

(defn set-entry-label! [engine entry-id label]
  (mutate! engine {:type :set-entry-label :entry-id entry-id :label label}))

(defn rebuild-system-prompt!
  "Rebuild the live system prompt from EDN OPTS; the engine adds its resources
   service and active tool records. Returns the prompt."
  [engine opts]
  (let [response ((:send! (attached-conn engine))
                  (assoc opts :type :rebuild-system-prompt))]
    (if (:success response)
      (get-in response [:data :value])
      (command-failure response))))

(defn set-thinking-level! [engine level]
  (set-cmd! engine :set-thinking-level! level))

(defn shell [engine] (view-read engine :shell))

(defn submit!
  "TEXT through the server's input chain; opts carries :expand? and :images."
  [engine text opts]
  (:disposition
   (command-data! engine
                  (cond-> {:type :prompt :message text}
                    (:expand? opts) (assoc :expand? true)
                    (:images opts) (assoc :images (:images opts))))))

(defn switch-model! [engine model explicit-level]
  (mutate! engine {:type :switch-model
                   :provider (:provider model)
                   :model-id (:id model)
                   :thinking-level explicit-level}))

(defn system-prompt [engine]
  (:system-prompt (client-data engine {:type :get-system-prompt})))

(defn thinking-level [engine]
  (view-read engine :thinking-level))

(defn turn-running? [engine]
  (boolean (live-read engine :turn-running?)))

;; lifecycle and submission: the session moves and the input chain
(defn execute-extension-command!
  "Execute a hub-owned slash command (an extension command or a hub builtin)
   through the attached connection. The hub binds the session's extension
   context and emits command output as session UI records."
  [engine text]
  (let [value (get-in (command-data! engine
                                     {:type :execute-extension-command
                                      :message text
                                      :frontend :interactive})
                      [:value])]
    (invalidate-state! engine)
    (invalidate-session! engine)
    value))

(defn set-local-ui!
  "Install ENGINE's in-process terminal UI capability map on its attached
   connection. Remote transports carry no local UI capabilities, so this is a
   no-op there."
  [engine ui]
  (when-let [conn (client-conn engine)]
    (when-let [set-ui! (:set-local-ui! conn)]
      (set-ui! ui)))
  nil)

(defn extension-command?
  "True when TEXT names a hub-owned slash command available to the
   interactive front end. The protocol keys keep their extension-era names;
   the check covers extension commands and hub builtins."
  [engine text]
  (boolean (get-in (command-data! engine {:type :extension-command?
                                          :message text
                                          :frontend :interactive})
                   [:extension-command?])))

;; events: the TUI's emission and subscription seam
(defn- session-event!
  "Send EVENT's EVENT-KEYS as a hub session event of TYPE and return its
   `:value`."
  [engine type event event-keys]
  (:value (command-data! engine
                         (assoc (select-keys event event-keys)
                                :type type))))

(defn session-start!
  "Ask the hub to emit :session-start for the attached session and run
   resource discovery with that session's extension context."
  [engine event]
  (session-event! engine :session-start event
                  [:reason :previous-session-file]))

(defn session-shutdown!
  "Ask the hub to emit :session-shutdown for the attached session."
  [engine event]
  (session-event! engine :session-shutdown event
                  [:reason :target-session-file]))

(defn session-before-tree!
  "Ask the hub to emit :session-before-tree for the attached session; returns
   the collect-last extension result map."
  [engine event]
  (session-event! engine :session-before-tree event [:preparation]))

(defn user-bash!
  "Ask the hub to emit :user-bash for the attached session."
  [engine event]
  (session-event! engine :user-bash event
                  [:command :exclude-from-context? :cwd]))

(defn unsubscribe!
  "Release a subscription: the close fn a client attachment returns, or a
   late-bound atom holding one."
  [subscription]
  (cond
    (fn? subscription) (subscription)
    (instance? clojure.lang.IAtom subscription)
    (when-let [f (first (reset-vals! subscription nil))]
      (f)))
  nil)

;; client: the session transport the TUI attaches through
(defn connect!
  "Open CLIENT. The two-arity form passes auth options — the run's config,
   cwd and creation defaults — to the transport."
  ([client] ((:connect! client)))
  ([client auth] ((:connect! client) auth)))
(defn send! [conn command] ((:send! conn) command))

(defn session-from-view
  "Build the session map the TUI's reads expect from a `get-session` response's
   data: id, file, header and the entry/leaf atoms. The client's view is the
   front end's session; it reads no local file."
  [data]
  (view->record data))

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
      (throw (ex-info (str "session failed: " (:error response))
                      {:type :kmet.app/remote-session-failed
                       :command command
                       :error (:error response)})))))

(defn export-session!
  "Export the attached session on the server. OPTS: `:format` (`:html`/
   `:ednl`) and `:path`."
  [engine {:keys [format path]}]
  (get-in (command-data! engine {:type :export-session
                                 :format (or format :html)
                                 :path path})
          [:path]))

(defn render-session-html
  "The attached session's HTML export as a string; the hub renders it so a
   remote client can write or upload its own local copy."
  [engine]
  (:html (command-data! engine {:type :render-session-html})))

(defn read-session-header-info
  "The stored session header and hub-side missing-cwd answer for PATH, or nil
   when there is no such session or it cannot be read."
  [engine path]
  (client-data engine {:type :read-session-header :path path}))

(defn read-session-header
  "The header of the stored session at PATH on the connection's side, or nil
   when there is no such session or it cannot be read."
  [engine path]
  (:header (read-session-header-info engine path)))

(defn missing-session-cwd
  "The recorded cwd of the session at PATH when it no longer exists on the
   hub, else nil; a path the hub refuses reads as no opinion."
  [engine path]
  (:missing-cwd (read-session-header-info engine path)))

(defn folder-completions
  "Directory argument completions for PREFIX from the hub's filesystem, or nil
   when no client is attached."
  [engine prefix]
  (when-let [conn (client-conn engine)]
    (try
      (vec (or (:items (response-data! conn {:type :folder-completions
                                             :prefix prefix}))
               []))
      (catch Throwable _ []))))

(defn resume-command
  "The shell text that resumes the attached session when TTY? is true; nil
   otherwise or when the session has no persisted file."
  [engine tty?]
  (:value (command-data! engine {:type :resume-command
                                 :tty? (boolean tty?)})))

(defn list-sessions
  "The attached client's stored sessions, newest first, or an empty list when
   the listing fails. When CWD is given the hub scopes the listing to its
   cwd-encoded and legacy directories and filters the recorded cwds
   canonically on its own filesystem."
  [conn cwd]
  (let [command (cond-> {:type :list-sessions}
                  cwd (assoc :cwd cwd))
        response ((:send! conn) command)]
    (if (:success response)
      (or (get-in response [:data :sessions]) [])
      [])))

(defn session-loaders
  "The resume selector's loaders over the attached client, or nil without a
   connection. CWD is the project the current scope lists. The map also
   carries the rename and delete operations so the selector edits the session
   log through the client."
  [engine cwd]
  (when-let [conn (client-conn engine)]
    {:current (fn [_ _] (list-sessions conn cwd))
     :all (fn [_ _] (list-sessions conn nil))
     :rename (fn [path name]
               (let [data (response-data! conn {:type :rename-session
                                                :path path :name name})]
                 (invalidate-session! engine)
                 (:value data)))
     :delete (fn [path]
               (response-data! conn {:type :delete-session :path path}))}))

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
