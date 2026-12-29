(ns kmet.app.commands.settings
  "Hub-owned selection and settings forms: `/tools`, `/scoped-models`,
   `/config` and `/settings`."
  (:require [kmet.ai.models :as models]
            [kmet.app.commands :as commands]
            [kmet.app.commands.common :refer [ask-form hub-call
                                              hub-config hub-save model-full-id
                                              safe! start-flow!]]
            [kmet.app.config :as cfg]
            [kmet.app.model-resolver :as resolver]
            [kmet.app.session.runtime :as runtime]))

;; ── selection and settings commands ─────────────────────────────────────

(defn- boolean-field [id label description value]
  (cond-> {:id id :label label :kind :boolean :default (boolean value)}
    description (assoc :description description)))

(defn- select-field [id label description items value]
  (cond-> {:id id :label label :kind :select :items items :default value}
    description (assoc :description description)))

;; /tools

(defn- handle-tools [ctx _]
  (let [ui (:ui ctx)
        runtime (:runtime ctx)
        table (or (when runtime (runtime/tool-table runtime)) {})
        enabled (or (when runtime (runtime/enabled-tool-names runtime)) #{})
        tools (->> (vals table)
                   (sort-by :name)
                   vec)]
    (if (empty? tools)
      (commands/call-ui ui :info "Tools" "No tools available.")
      (start-flow!
       ctx "Tools"
       (fn [flow]
         (let [fields (mapv (fn [{:keys [name description]}]
                              (boolean-field name (str name) description
                                             (contains? enabled name)))
                            tools)]
           (when-let [{:keys [values]} (ask-form flow
                                                 {:title "Tools"
                                                  :message "session selection"
                                                  :fields fields
                                                  :actions [{:id :apply :label "Apply"}]})]
             (let [names (vec (sort (keep (fn [[k on?]]
                                            (when on? (name k)))
                                          values)))]
               (safe! ctx "Tools"
                      #(hub-call ctx :set-active-tools names))))))))))

;; /scoped-models

(defn- resolve-enabled-patterns [patterns available]
  (loop [ps patterns acc [] warnings []]
    (if-let [p (first ps)]
      (let [{:keys [model]} (resolver/parse-model-pattern p available)]
        (if model
          (recur (rest ps) (conj acc (model-full-id model)) warnings)
          (recur (rest ps) (conj acc (str p))
                 (conj warnings (str "No models match pattern \"" p "\"")))))
      {:ids (vec (distinct acc)) :warnings warnings})))

(defn- handle-scoped-models [ctx _]
  (let [ui (:ui ctx)
        runtime (:runtime ctx)
        config (hub-config ctx)
        available (vec (models/get-available))
        available-ids (set (map model-full-id available))
        session-scoped (when runtime (runtime/scoped-models runtime))
        patterns (cfg/get-enabled-models config)
        configured (when (seq patterns)
                     (resolve-enabled-patterns patterns available))
        initial (cond
                  (seq session-scoped) (vec session-scoped)
                  (seq patterns) (:ids configured)
                  :else nil)]
    (if (empty? available)
      (commands/call-ui ui :info "Scoped Models" "No models available.")
      (start-flow!
       ctx "Scoped Models"
       (fn [flow]
         (doseq [w (:warnings configured)]
           (commands/call-ui ui :warning w))
         (let [fields (mapv (fn [m]
                              (let [id (model-full-id m)]
                                (boolean-field id id
                                               (str (:name m))
                                               (if (nil? initial)
                                                 true
                                                 (contains? (set initial) id)))))
                            available)]
           (when-let [{:keys [values action]}
                      (ask-form flow
                                {:title "Scoped Models"
                                 :message "Enable/disable models for Ctrl+P cycling"
                                 :fields fields
                                 :actions [{:id :apply :label "Apply to session"}
                                           {:id :save :label "Apply and save default"}]})]
             (let [enabled-ids (vec (sort (keep (fn [[k on?]]
                                                  (when on? (name k)))
                                                values)))
                   some-enabled? (some available-ids enabled-ids)
                   all-enabled? (and (seq available)
                                     (every? (set enabled-ids) available-ids))
                   session-models (if (and some-enabled? (not all-enabled?))
                                    enabled-ids
                                    [])]
               (safe! ctx "Scoped Models"
                      #(hub-call ctx :set-scoped-models! session-models))
               (when (= :save action)
                 (let [save-ids (filterv available-ids enabled-ids)
                       all? (or (nil? enabled-ids)
                                (= available-ids (set save-ids)))]
                   (safe! ctx "Scoped Models"
                          #(hub-save ctx [:enabled-models]
                                     (when-not all? save-ids)))
                   (commands/call-ui ui :info "Scoped Models"
                                     "Model selection saved to settings.")))))))))))

;; /config

(defn- resource-field-id [prefix kind resource-name]
  (str prefix "|" (name kind) "|" resource-name))

(defn- resource-fields
  "Build /config's form from a resources view: available rows get global and
   project fields; stored-unavailable rows get a forget field per scope."
  [{:keys [available unavailable]}]
  (let [project-options [{:value :inherit :label "inherit"}
                         {:value :enabled :label "load"}
                         {:value :disabled :label "unload"}]
        available-result
        (reduce
         (fn [{:keys [fields meta]} row]
           (let [{:keys [type display-name global? project-state]} row
                 resource-name (:name row)
                 label (str (name type) "/" (or display-name resource-name))
                 gid (resource-field-id "global" type resource-name)
                 pid (resource-field-id "project" type resource-name)]
             {:fields (conj fields
                            (boolean-field gid (str "[global] " label) nil global?)
                            (select-field pid (str "[project] " label) nil
                                          project-options project-state))
              :meta (assoc meta
                           gid {:scope :global :kind type :name resource-name
                                :initial global?}
                           pid {:scope :project :kind type :name resource-name
                                :initial project-state})}))
         {:fields [] :meta {}}
         available)
        unavailable-entries
        (for [scope [:global :project]
              row (get unavailable scope)
              :let [resource-name (:name row)
                    type (:type row)
                    display-name (:display-name row)
                    id (resource-field-id (str (name scope) "|forget")
                                          type resource-name)
                    label (str "[" (name scope) "] " (name type) "/"
                               (or display-name resource-name)
                               " (unavailable; forget)")]]
          {:id id
           :field (boolean-field id label nil false)
           :meta {:scope scope :kind type :name resource-name
                  :initial false :forget? true}})]
    {:fields (into (:fields available-result) (map :field) unavailable-entries)
     :meta (into (:meta available-result)
                 (map (juxt :id :meta)) unavailable-entries)}))

(defn- handle-config [ctx _]
  (let [ui (:ui ctx)
        view-fn (get-in ctx [:hub :resources-view])]
    (if-not view-fn
      (commands/call-ui ui :warning "Config"
                        "The composition mounted no :resources service.")
      (let [{:keys [fields meta]} (resource-fields (view-fn))]
        (if (empty? fields)
          (commands/call-ui ui :info "Config" "No selectable resources.")
          (start-flow!
           ctx "Config"
           (fn [flow]
             (when-let [{:keys [values]}
                        (ask-form flow
                                  {:title "Resources"
                                   :message "Global and project resource selection"
                                   :fields fields
                                   :actions [{:id :submit :label "Apply"}]})]
               (safe!
                ctx "Config"
                (fn []
                  (doseq [[id {:keys [scope kind name initial forget?]}] meta
                          :let [value (get values id)]
                          :when (and (contains? values id) (not= value initial))]
                    ((get-in ctx [:hub :set-resource!])
                     {:scope scope :kind kind :name name
                      :value (if forget? :inherit value)}))
                  (commands/call-ui ui :info "Config"
                                    "Resource selection updated.")))))))))))

;; /settings

(def ^:private http-idle-choices
  [{:label "30 sec" :ms 30000}
   {:label "1 min" :ms 60000}
   {:label "2 min" :ms 120000}
   {:label "5 min" :ms 300000}
   {:label "disabled" :ms 0}])

(def ^:private http-total-choices
  (conj http-idle-choices {:label "use idle" :ms nil}))

(defn- value-options [values]
  (mapv (fn [v] {:value v :label (str v)}) values))

(defn- keyword-options [values]
  (mapv (fn [v] {:value v :label (name v)}) values))

(defn- timeout-options [choices]
  (mapv (fn [{:keys [label ms]}] {:value ms :label label}) choices))

(defn- settings-spec
  "The settings form's fields and initial values from the hub session."
  [ctx]
  (let [runtime (:runtime ctx)
        config (hub-config ctx)
        run-opts (or (when runtime (runtime/run-options runtime)) {})
        model (when runtime (runtime/model-record runtime))
        levels (if model (vec (models/get-supported-thinking-levels model)) [:off])
        current-thinking (or (when runtime (runtime/thinking-level runtime))
                             (cfg/get-config-setting config :thinking :off))
        current-thinking (if (contains? (set levels) current-thinking)
                           current-thinking
                           (or (first levels) :off))
        retry (cfg/get-retry-settings config)
        lg (cfg/get-loop-guard-settings config)
        steering (or (:steering-mode run-opts)
                     (cfg/get-config-setting config :steering-mode :all))
        follow-up (or (:follow-up-mode run-opts)
                      (cfg/get-config-setting config :follow-up-mode :one-at-a-time))
        idle-ms (or (cfg/get-config-setting config :http-idle-timeout-ms 120000)
                    120000)
        total-ms (cfg/get-config-setting config :http-total-timeout-ms 0)
        fields
        [(boolean-field :auto-compact "Auto-compact"
                        "Automatically compact context when it gets too large"
                        (:auto-compact run-opts (get config :auto-compact true)))
         (boolean-field :block-images "Block images"
                        "Prevent images from being sent to LLM providers"
                        (:block-images run-opts (cfg/get-block-images config)))
         (boolean-field :eval-only "Eval-only mode"
                        "Enable only the eval tool; tool rows and extension tools stay off"
                        (:eval-only run-opts (cfg/get-eval-only config)))
         (boolean-field :skill-commands "Skill commands"
                        "Register skills as /skill:name commands"
                        (cfg/get-enable-skill-commands-snapshot config))
         (select-field :steering-mode "Steering mode"
                       "Enter while streaming queues steering messages"
                       (keyword-options [:one-at-a-time :all]) steering)
         (select-field :follow-up-mode "Follow-up mode"
                       "Ctrl+Enter queues follow-up messages until the agent stops"
                       (keyword-options [:one-at-a-time :all]) follow-up)
         (select-field :http-idle-timeout "HTTP idle timeout"
                       "Maximum idle gap while waiting for an HTTP response"
                       (timeout-options http-idle-choices) idle-ms)
         (select-field :http-total-timeout "HTTP total timeout"
                       "Whole-request deadline"
                       (timeout-options http-total-choices) total-ms)
         (select-field :http-transport "HTTP transport"
                       "Outbound HTTP transport"
                       (keyword-options [:platform :curl])
                       (cfg/get-http-transport config))
         (boolean-field :cache-miss-notices "Cache miss notices"
                        "Show transcript notices for cache costs and provider recovery diagnostics"
                        (cfg/get-show-cache-miss-notices-snapshot config))
         (boolean-field :reasoning-drop-notices "Reasoning drop notices"
                        "Show a notice when a provider withholds replayed reasoning"
                        (cfg/get-show-reasoning-drop-notices-snapshot config))
         (select-field :tree-filter-mode "Tree filter mode"
                       "Default filter when opening /tree"
                       (keyword-options [:default :no-tools :user-only :labeled-only :all])
                       (cfg/get-tree-filter-mode config))
         (select-field :thinking "Thinking level"
                       "Thinking level for the current model"
                       (keyword-options levels) current-thinking)
         (select-field :thinking-mode "Thinking display"
                       "Thinking blocks: visible, live tail while thinking, or hidden"
                       (keyword-options [:visible :stream-last :hidden])
                       (cfg/get-thinking-mode config))
         (select-field :tool-display-mode "Tool display"
                       "How tool calls render: collapsed, expanded, or quiet"
                       (keyword-options [:collapsed :expanded :quiet])
                       (cfg/get-tool-display-mode config))
         (select-field :editor-padding "Editor padding"
                       "Horizontal padding for input editor (0-3)"
                       (value-options [0 1 2 3])
                       (cfg/get-editor-padding-x config))
         (select-field :output-padding "Output padding"
                       "Horizontal padding for messages and thinking"
                       (value-options [0 1])
                       (cfg/get-output-pad config))
         (select-field :autocomplete-max-visible "Autocomplete max items"
                       "Max visible items in autocomplete dropdown (3-20)"
                       (value-options [3 5 7 10 15 20])
                       (cfg/get-autocomplete-max-visible config))
         (boolean-field :terminal-progress "Terminal progress"
                        "Show OSC 9;4 progress indicators in the terminal tab bar"
                        (cfg/get-show-terminal-progress-snapshot config))
         (boolean-field :show-hardware-cursor "Show hardware cursor"
                        "Show the terminal cursor while positioning it for IME support"
                        (cfg/get-show-hardware-cursor config))
         (boolean-field :clear-on-shrink "Clear on shrink"
                        "Clear empty rows when content shrinks"
                        (cfg/get-clear-on-shrink-snapshot config))
         (boolean-field :show-images "Show images"
                        "Render images inline in terminal"
                        (cfg/get-show-images config))
         (select-field :image-width-cells "Image width"
                       "Preferred inline image width in terminal cells"
                       (value-options [60 80 120])
                       (cfg/get-image-width-cells config))
         (boolean-field :auto-retry "Auto retry"
                        "Retry failed provider calls automatically"
                        (:enabled retry))
         (select-field :max-retries "Max retries"
                       "Maximum retry attempts"
                       (value-options [0 1 2 3 5 8 10])
                       (:max-retries retry))
         (select-field :base-delay-ms "Base delay (ms)"
                       "Initial retry delay (exponential backoff)"
                       (value-options [500 1000 2000 4000 8000])
                       (:base-delay-ms retry))
         (boolean-field :loop-guard-enabled "Repeat guard"
                        "Abort repeated identical tool calls (repeat-loop guard)"
                        (:enabled lg))
         (select-field :loop-guard-threshold "Repeat threshold"
                       "Repeated calls before the guard fires"
                       (value-options [2 3 4 5])
                       (:threshold lg))
         (boolean-field :thinking-loop-guard-enabled "Thinking repeat guard"
                        "Also abort repeated identical thinking"
                        (:thinking-loop-guard-enabled run-opts false))]]
    {:fields fields
     :initial (into {} (map (juxt :id :default)) fields)
     :retry retry
     :loop-guard lg}))

(defn- apply-settings! [ctx spec values]
  (let [initial (:initial spec)
        changed? (fn [id] (and (contains? values id)
                               (not= (get values id) (get initial id))))
        save! (fn [path v] (hub-save ctx path v))
        live {:auto-compact [#(hub-call ctx :set-auto-compaction! %)
                             [:auto-compact]]
              :block-images [#(hub-call ctx :set-block-images! %)
                             [:images :block-images]]
              :eval-only [#(do (hub-call ctx :set-run-options! {:eval-only %})
                               (hub-call ctx :set-active-tools nil))
                          [:eval-only]]
              :steering-mode [#(hub-call ctx :set-steering-mode! %)
                              [:steering-mode]]
              :follow-up-mode [#(hub-call ctx :set-follow-up-mode! %)
                               [:follow-up-mode]]
              :http-idle-timeout [#(hub-call ctx :set-http-idle-timeout-ms! %)
                                  [:http-idle-timeout-ms]]
              :http-total-timeout [#(hub-call ctx :set-http-total-timeout-ms! %)
                                   [:http-total-timeout-ms]]
              :thinking [#(hub-call ctx :set-thinking-level! %) [:thinking]]}
        save-only {:skill-commands [:enable-skill-commands]
                   :http-transport [:http-transport]
                   :cache-miss-notices [:show-cache-miss-notices]
                   :reasoning-drop-notices [:show-reasoning-drop-notices]
                   :tree-filter-mode [:tree-filter-mode]
                   :thinking-mode [:thinking-mode]
                   :tool-display-mode [:tool-display-mode]
                   :editor-padding [:editor-padding-x]
                   :output-padding [:output-pad]
                   :autocomplete-max-visible [:autocomplete-max-visible]
                   :terminal-progress [:show-terminal-progress]
                   :show-hardware-cursor [:show-hardware-cursor]
                   :clear-on-shrink [:terminal :clear-on-shrink]
                   :show-images [:terminal :show-images]
                   :image-width-cells [:terminal :image-width-cells]}]
    (doseq [[id [apply! path]] live :when (changed? id)]
      (let [value (get values id)]
        (apply! value)
        (save! path value)))
    (doseq [[id path] save-only :when (changed? id)]
      (save! path (get values id)))
    (when (some changed? [:auto-retry :max-retries :base-delay-ms])
      (let [retry (assoc (:retry spec)
                         :enabled (get values :auto-retry)
                         :max-retries (get values :max-retries)
                         :base-delay-ms (get values :base-delay-ms))]
        (when (changed? :auto-retry) (save! [:retry :enabled] (:enabled retry)))
        (when (changed? :max-retries) (save! [:retry :max-retries] (:max-retries retry)))
        (when (changed? :base-delay-ms)
          (save! [:retry :base-delay-ms] (:base-delay-ms retry)))
        (hub-call ctx :set-run-options!
                  {:max-retries (if (:enabled retry) (:max-retries retry) 0)
                   :base-delay-ms (:base-delay-ms retry)
                   :max-agent-delay-ms (:max-agent-delay-ms retry)})))
    (when (some changed? [:loop-guard-enabled :loop-guard-threshold])
      (let [lg (assoc (:loop-guard spec)
                      :enabled (get values :loop-guard-enabled)
                      :threshold (get values :loop-guard-threshold))]
        (when (changed? :loop-guard-enabled)
          (save! [:loop-guard :enabled] (:enabled lg)))
        (when (changed? :loop-guard-threshold)
          (save! [:loop-guard :threshold] (:threshold lg)))
        (hub-call ctx :set-run-options!
                  {:loop-guard-enabled (:enabled lg)
                   :loop-guard-threshold (:threshold lg)})))
    (when (changed? :thinking-loop-guard-enabled)
      (hub-call ctx :set-run-options!
                {:thinking-loop-guard-enabled
                 (get values :thinking-loop-guard-enabled)})
      (save! [:thinking-loop-guard-enabled]
             (get values :thinking-loop-guard-enabled)))))

(defn- handle-settings [ctx _]
  (let [ui (:ui ctx)
        spec (settings-spec ctx)]
    (start-flow!
     ctx "Settings"
     (fn [flow]
       (when-let [{:keys [values]} (ask-form flow
                                             {:title "Settings"
                                              :fields (:fields spec)
                                              :actions [{:id :submit :label "Apply"}]})]
         (safe! ctx "Settings"
                (fn []
                  (apply-settings! ctx spec values)
                  (commands/call-ui ui :info "Settings" "Settings updated."))))))))

;; ── registration ─────────────────────────────────────────────────────────

(defn- register-command! [cmd]
  (commands/register-builtin!
   (merge {:frontend :interactive
           :scope :hub}
          cmd)))

(defn register-commands!
  "Register the hub-owned selection and settings interactive commands on the
   process command registry."
  []
  (register-command!
   {:name "scoped-models"
    :description "Enable/disable models for Ctrl+P cycling"
    :handler handle-scoped-models})
  (register-command!
   {:name "tools"
    :description "Select tools for this session"
    :handler handle-tools})
  (register-command!
   {:name "config"
    :description "Select tools, skills, prompts, and eval verbs for global and project scope"
    :handler handle-config})
  (register-command!
   {:name "settings"
    :description "Open settings menu"
    :handler handle-settings})
  nil)
