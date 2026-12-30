(ns kmet.app.session.views
  "EDN projections of a live session for the protocol.

   The session registry owns the live agent; a client reads plain data through
   these functions. Nothing here returns an atom, a function, a record or a
   backend object: a snapshot is what the wire carries, and a fake handle (no
   `:agent-state`) yields the session-only subset rather than an error."

  (:require [babashka.fs :as fs]
            [kmet.app.commands :as commands]
            [kmet.app.config :as cfg]
            [kmet.app.project-context :as project-context]
            [kmet.app.prompts :as prompts]
            [kmet.app.resources :as resources]
            [kmet.app.session.core :as session]
            [kmet.app.session.runtime :as runtime]
            [kmet.app.session.tree :as session-tree]
            [kmet.app.session.world :as world]
            [kmet.app.skills :as skills]
            [kmet.srce.core :as srce]))

(defn session-info
  "The EDN summary of SESSION: identity, file, cwd, leaf, message count and
   whether the session file is persisted, plus the display name when it has
   one. No atoms or backend objects."
  [sess]
  (let [name (session/get-session-name sess)]
    (cond-> {:id (:id sess)
             :file (:file sess)
             :cwd (session/session-cwd sess)
             :persisted? (boolean (and (:file sess)
                                       (fs/exists? (:file sess))))
             :leaf-id @(:leaf-id sess)
             :message-count (session/get-message-count sess)}
      name (assoc :name name))))

(defn missing-cwd
  "The recorded cwd in HEADER when it no longer exists on the hub, else nil.
   The check runs on the session's own filesystem, so a client reads the
   answer rather than probing its local paths."
  [header]
  (when-let [cwd (get-in header [:cwd])]
    (when (and (seq (str cwd))
               (nil? (session/session-cwd {:header header})))
      (str cwd))))

(defn- live?
  "True when HANDLE has the live agent state the runtime accessors read."
  [handle]
  (some? (:agent-state handle)))

(defn- model-view
  "A model record as a plain map (nil when the registry does not know it)."
  [model-record]
  (when model-record
    (into {} model-record)))

(defn- session-state
  "The config-derived state a session has before its agent is created: the
   model, provider, thinking level, scoped models and run options the session
   would start with. CONFIG, when given, is the pre-derived config for the
   session cwd and CREATE-OPTS overrides; a client reads the saved settings
   before the first prompt creates the agent."
  [create-opts cwd config]
  (let [config (or config (runtime/create-opts-config create-opts cwd))
        {:keys [provider model model-record thinking]}
        (runtime/model-selection config nil)]
    {:model model
     :provider provider
     :model-record (model-view model-record)
     :thinking-level thinking
     :scoped-models (runtime/config-scoped-models config)
     :config config
     :run-options (runtime/config-run-options config model-record)}))

(defn state
  "The session's EDN state: BASE is the session summary, HANDLE is the live
   agent (nil before the first send), ATTACHED is the subscriber count and
   STATUS is the handle's run status. CREATE-OPTS supplies the config a
   session-only entry still has, from which the pre-agent state projects the
   model, thinking level and run options the session starts with. :repo-root
   and :git-branch are hub filesystem answers for the session cwd."
  ([base handle attached status create-opts]
   (state base handle attached status create-opts nil))
  ([base handle attached status create-opts config]
   (let [live (live? handle)
         cwd (or (when live (runtime/cwd handle)) (:cwd base))]
     (merge base
            {:live? (some? handle)
             :attached attached
             :cwd cwd
             :repo-root (when cwd (project-context/repo-root cwd))
             :git-branch (when cwd (project-context/git-branch cwd))}
            (if live
              {:status status
               :model (runtime/model handle)
               :provider (runtime/provider handle)
               :model-record (model-view (runtime/model-record handle))
               :thinking-level (runtime/thinking-level handle)
               :scoped-models (runtime/scoped-models handle)
               :config (or (runtime/config handle) (:config create-opts))
               :run-options (runtime/run-options handle)
               :queues (runtime/queues handle)
               :turn-running? (runtime/turn-running? handle)
               :compacting? (runtime/compacting? handle)
               :has-queued-messages? (runtime/has-queued-messages? handle)
               :compaction-queued (runtime/compaction-queued handle)
               :system-prompt (runtime/system-prompt handle)
               :shell (runtime/shell handle)
               :enabled-tool-names (vec (sort (or (runtime/enabled-tool-names handle) #{})))
               :active-tools (mapv #(select-keys % [:name :description])
                                   (runtime/active-tools handle))}
              (session-state create-opts (:cwd base) config))))))

(defn session-view
  "SESSION as EDN for a client: its summary, header, entries after SINCE
   and the total entry count. Entries are the append-only log, so a client
   refetches only the suffix after an entry event."
  ([session] (session-view session 0))
  ([session since]
   (let [entries @(:entries session)
         n (min (max 0 (or since 0)) (count entries))]
     {:session (session-info session)
      :header (:header session)
      :entries (subvec entries n)
      :leaf-id @(:leaf-id session)
      :count (count entries)})))

(defn active-tools-view
  "The active tools' prompt-facing fields. The executable Tool records stay on
   the engine; the prompt only reads names, snippets and guidelines."
  [handle]
  (mapv #(select-keys % [:name :prompt-snippet :prompt-guidelines])
        (runtime/active-tools handle)))

(defn live-state
  "The run's live fields a front end polls separately from the stable session
   state: the turn/compaction flags, queues, cancel signal and prompt. A nil
   HANDLE is an idle session with no live agent."
  [handle]
  (if-not handle
    {:turn-running? false
     :compacting? false
     :queues {:steering [] :follow-up []}
     :compaction-queued []
     :has-queued-messages? false
     :cancel-signal false}
    {:turn-running? (runtime/turn-running? handle)
     :compacting? (runtime/compacting? handle)
     :queues (runtime/queues handle)
     :compaction-queued (runtime/compaction-queued handle)
     :has-queued-messages? (runtime/has-queued-messages? handle)
     :cancel-signal (runtime/cancel-signal handle)}))

(defn- command-view
  "One command in the shape a client builds a palette from: the source, and
   the description and argument hint when the command has them."
  [source c]
  (cond-> {:name (:name c) :source source}
    (:description c) (assoc :description (:description c))
    (:argument-hint c) (assoc :argument-hint (:argument-hint c))))

(defn commands-view
  "The commands a client can dispatch, for FRONTEND: the registry's builtins
   and extension commands, then the session world's enabled prompt templates
   and skills. PWORLD is the session world for an idle session whose handle has
   no live agent yet; nil falls back to the live handle's world or the global
   registries."
  ([handle frontend] (commands-view handle frontend nil))
  ([handle frontend pworld]
   (let [sw (or pworld
                (when (live? handle) (runtime/session-world handle)))
         res (or (when sw (:resources sw))
                 (when (live? handle) (runtime/resources handle)))
         templates (if sw (world/prompts sw) (prompts/get-prompt-templates))
         skill-list (if sw (world/skills sw) (skills/get-skills))]
     (vec (concat
           (map (fn [c]
                  (command-view (if (:extension-handler c) :extension :builtin) c))
                (remove commands/frontend-only? (commands/get-commands frontend)))
           (map #(command-view :prompt %)
                (prompts/enabled-command-maps res templates))
           (map #(command-view :skill %)
                (skills/enabled-command-maps res skill-list)))))))

(defn- session-world-of
  "HANDLE's live session world, or PWORLD for an idle entry."
  [handle pworld]
  (or (when (live? handle) (runtime/session-world handle))
      pworld))

(defn- context-file-paths
  [sw]
  (vec (keep :path (:context-files sw))))

(defn system-prompt-options
  "The hub-resolved system prompt inputs for a session: its custom and
   append prompt text, runtime cwd and project context files. HANDLE is the
   live agent (nil before the first send); PWORLD is the session world for an
   idle entry; CONFIG supplies the prompt settings when the handle has none."
  [handle pworld config]
  (let [live (live? handle)
        sw (session-world-of handle pworld)
        cwd (or (when live (runtime/cwd handle))
                (:cwd sw))
        config (or (when live (runtime/config handle)) config)]
    {:custom-prompt (cfg/get-custom-prompt config)
     :append-prompt (cfg/get-append-system-prompt config)
     :cwd cwd
     :context-files (context-file-paths sw)}))

(defn loaded-resources-view
  "The loaded-resources panel data for a session: context file paths and the
   session world's skill and prompt template entries. PWORLD is the world for
   an idle session whose handle has no live agent yet."
  [handle pworld]
  (let [sw (session-world-of handle pworld)
        skills (if sw (world/skills sw) (skills/get-skills))
        templates (if sw (world/prompts sw) (prompts/get-prompt-templates))]
    {:context-files (context-file-paths sw)
     :skills (mapv #(select-keys % [:name :file-path :location]) skills)
     :prompts (mapv #(select-keys % [:name :file-path :location]) templates)}))

(defn tools-view
  "The live tool table as plain metadata, marking the active and enabled
   names. Empty when the session has no agent yet."
  [handle]
  (if-not (live? handle)
    {:tools [] :enabled []}
    (let [active (set (map :name (runtime/active-tools handle)))
          enabled (set (or (runtime/enabled-tool-names handle) #{}))]
      {:tools (->> (runtime/tool-table handle)
                   (map (fn [[name tool]]
                          {:name name
                           :description (:description tool)
                           :active? (contains? active name)
                           :enabled? (contains? enabled name)}))
                   (sort-by :name)
                   vec)
       :enabled (vec (sort enabled))})))

(defn- verb-entries
  [handle]
  (when-let [eval-service (some-> (:ctx handle) (srce/get :eval))]
    (when-let [verbs-fn (:verbs eval-service)]
      (->> (verbs-fn {:cwd (runtime/cwd handle)})
           (map (fn [[name entry]] (assoc entry :name (str name))))
           vec))))

(defn- stored-selection
  "RES's raw stored selection keyed by scope and kind, or nil when the service
   does not expose one."
  [res]
  (when (fn? (:stored res))
    (into {}
          (for [scope [:global :project]]
            [scope (into {}
                         (for [kind [:tool :skill :prompt :verb]]
                           [kind ((:stored res) scope kind)]))]))))

(defn resources-view
  "The available resource rows plus the stored-but-unavailable rows for both
   scopes. Rows are the `kmet.app.resources` maps (plain data); eval verbs are
   read from the live sandbox when the composition mounted one. :stored carries
   the raw stored selection keyed by kind and scope, and :paths the hub's
   settings files, so /config never reads the client filesystem. PWORLD is the
   session world for an idle session whose handle has no live agent yet."
  ([handle] (resources-view handle nil))
  ([handle pworld]
   (if-let [res (or (when (live? handle) (runtime/resources handle))
                    (:resources pworld))]
     (let [verbs (or (when (live? handle) (verb-entries handle)) [])
           available (vec (concat
                           (mapcat #((:catalog res) %) [:tool :skill :prompt])
                           (resources/external-catalog :verb verbs)))
           unavailable (into {}
                             (for [scope [:global :project]]
                               [scope (vec (concat
                                            (mapcat #((:unavailable res) % scope)
                                                    [:tool :skill :prompt])
                                            (resources/external-unavailable
                                             :verb scope (mapv :name verbs))))]))
           stored (stored-selection res)]
       (cond-> {:available available :unavailable unavailable}
         stored (assoc :stored stored)
         (fn? (:paths res)) (assoc :paths ((:paths res)))))
     {:available [] :unavailable {:global [] :project []}})))

(defn tree-view
  "The session's branch tree (empty when the session has no entries)."
  [session]
  (session-tree/get-tree session))
