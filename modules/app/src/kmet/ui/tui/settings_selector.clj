(ns kmet.ui.tui.settings-selector
  "Settings selector panel (pi: showSettingsSelector +
   settings-selector.ts) — pi's rows backed by kmet machinery: thinking
   level (the current model's available levels), thinking display, auto-compact,
   inline images (show-images / image-width, terminal-gated, plus the
   ungated block-images), steering/follow-up queue modes, HTTP idle/total timeouts, cache-miss notices,
   tree filter mode, editor/output padding, autocomplete max items, hardware
   cursor, the retry block (settings.edn :retry — enabled / max-retries /
   base-delay-ms, applied live to the agent), the repeat-loop guard
   (settings.edn :loop-guard — enabled / threshold, plus the thinking
   repeat guard toggle), the HTTP transport row (:platform http-client vs
   :curl, applied live to kmet.net.http), and a theme row."
  (:require [kmet.ui.client :as runtime]
            [kmet.ui.tui.theme-controller :as theme-ctrl]
            [kmet.ai.models :as models]
            [kmet.ui.tui.chat-history :as chat-history]
            [kmet.ui.tui.footer :as footer]
            [kmet.ui.tui.loaded-resources :as loaded-resources]
            [kmet.ui.tui.subs :as subs]
            [kmet.ui.tui.dock :as dock]
            [kmet.ui.tui.panel-dialog :as panel-dialog]
            [kmet.ui.tui.model-selector :as model-selector]
            [kmet.ui.tui.theme-submenu :as theme-submenu]
            [kmet.app.config :as cfg]
            [kmet.net.http :as http]
            [kmet.tui.terminal-image :as timg]
            [kmet.tui.components.expandable-text :as expandable-text]
            [kmet.hikap.core :as engine]
            [kmet.tui.hikap :as h]
            [kmet.tui.core :as tui]
            [kmet.tui.protocols :as protocols]
            [kmet.tui.theme :as th]))

;; pi: HTTP_IDLE_TIMEOUT_CHOICES (http-dispatcher.ts)
(def ^:private http-idle-timeout-choices
  [{:label "30 sec" :ms 30000}
   {:label "1 min" :ms 60000}
   {:label "2 min" :ms 120000}
   {:label "5 min" :ms 300000}
   {:label "disabled" :ms 0}])

;; The default (nil) is "use idle" rendered as its own choice; 0 is a
;; separate choice that disables the whole-request deadline.
(def ^:private http-total-timeout-choices
  (conj http-idle-timeout-choices {:label "use idle" :ms nil}))

(defn- format-idle-timeout
  "pi: formatHttpIdleTimeoutMs — a known choice shows its label; anything
   else renders as \"N sec\"."
  [ms]
  (or (:label (some #(when (= ms (:ms %)) %) http-idle-timeout-choices))
      (str (quot ms 1000) " sec")))

(defn- format-total-timeout
  "pi: formatHttpIdleTimeoutMs — a known choice shows its label; nil renders
   the default 'use idle'; anything else renders as \"N sec\"."
  [ms]
  (if (nil? ms)
    "use idle"
    (format-idle-timeout ms)))

(defn- set-editor-setting!
  "Apply an editor live setting via APPLY! to the app editor and, when it
   is protocol-backed and different, to the currently mounted editor
   (pi applies to the active editor)."
  [cs apply!]
  (when-let [ed (:editor cs)]
    (apply! ed))
  (let [cur (some-> cs :current-editor-atom deref)]
    (when (and cur (not= cur (:editor cs))
               (protocols/satisfies-protocol? protocols/IEditorComponent cur))
      (apply! cur))))

(defn- enabled-value?
  "A boolean row's chosen value — pi's boolean rows carry the \"true\" /
   \"false\" strings."
  [value]
  (= value "true"))

(defn- value-handler
  "Build a row handler: PARSE the row value, then hand the result to APPLY!
   and SAVE!."
  ([parse f] (fn [value] (f (parse value))))
  ([parse apply! save!]
   (fn [value]
     (let [v (parse value)]
       (apply! v)
       (save! v)))))

(defn- bool-handler
  "Build a row handler for pi's \"true\"/\"false\" rows: F receives the
   boolean; the 3-arity parses once for APPLY! and SAVE!."
  ([f] (value-handler enabled-value? f))
  ([apply! save!] (value-handler enabled-value? apply! save!)))

(defn- keyword-handler
  "Build a row handler for a keyword-valued row: F receives the keyword; the
   3-arity parses once for APPLY! and SAVE!."
  ([f] (value-handler keyword f))
  ([apply! save!] (value-handler keyword apply! save!)))

(defn- hub-save!
  "A path/value persistence callback on the hub for ENGINE."
  [engine]
  (fn [path value] (runtime/save-setting! engine path value)))

(defn- swap-save-handler
  "Build a handler that stores the parsed value at KEY in STATE-ATOM and
   persists it under PATH."
  ([state-atom key path save!]
   (swap-save-handler state-atom key path save! identity))
  ([state-atom key path save! parse]
   (value-handler parse
                  #(swap! state-atom assoc key %)
                  #(save! path %))))

(defn- editor-setting-handler
  "Build a handler that applies VALUE with SETTER to every mounted editor
   and persists it under PATH on the hub."
  [cs setter path]
  (value-handler identity
                 (fn [value]
                   (set-editor-setting! cs #(setter % value)))
                 #(runtime/save-setting! (:engine cs) path %)))

(defn- timeout-handler
  "Build a handler that maps a timeout label to its :ms choice and applies
   and persists it on the hub."
  [engine choices apply! path]
  (value-handler (fn [value]
                   (:ms (some #(when (= value (:label %)) %) choices)))
                 apply!
                 #(runtime/save-setting! engine path %)))

(defn- save-setting-and-apply!
  "Persist PATH=VALUE on the hub, then re-apply the dependent runtime state
   with APPLY!."
  [engine apply! path value]
  (runtime/save-setting! engine path value)
  (apply!))

(defn- bool-row
  "A true/false toggle row (pi: values [\"true\" \"false\"]).
   DESCRIPTION is the muted line pi shows under the selected row."
  ([id label v] (bool-row id label v nil))
  ([id label v description]
   (cond-> {:id id :label label
            :value (if v "true" "false")
            :values ["true" "false"]}
     description (assoc :description description))))

(defn- image-rows
  "Settings rows for inline images (pi: only shown when the terminal
   supports images): the show-images toggle and the image-width choices,
   with values from the live image-settings atom."
  []
  (when (:images (timg/get-capabilities))
    [{:id :show-images
      :label "Show images"
      :description "Render images inline in terminal"
      :value (if (:show-images @subs/image-settings-atom) "true" "false")
      :values ["true" "false"]}
     {:id :image-width-cells
      :label "Image width"
      :description "Preferred inline image width in terminal cells"
      :value (str (:image-width-cells @subs/image-settings-atom))
      :values ["60" "80" "120"]}]))

(defn- save-only
  "A row handler that persists its value to PATH through SAVE!."
  [save! path]
  (fn [value] (save! path value)))

(defn- display-row-handlers
  "Settings rows that touch the display stack: images, transcript
   rendering, padding, and the hardware cursor. Each applies live and
   persists the value through the hub settings command."
  [{:keys [cs engine]}]
  (let [save! (hub-save! engine)]
    {:show-images
     (swap-save-handler subs/image-settings-atom :show-images
                        [:terminal :show-images] save! enabled-value?)

     :image-width-cells
     (swap-save-handler subs/image-settings-atom :image-width-cells
                        [:terminal :image-width-cells] save! parse-long)

     :block-images
     (bool-handler #(runtime/set-block-images! engine %)
                   (save-only save! [:images :block-images]))

     :skill-commands
     ;; the autocomplete provider reads the hub config live when it opens
     ;; (pi: setupAutocompleteProvider on change)
     (bool-handler (save-only save! [:enable-skill-commands]))

     :clear-on-shrink
     (bool-handler #(tui/tui-set-clear-on-shrink! (:tui cs) %)
                   (save-only save! [:terminal :clear-on-shrink]))

     :terminal-progress
     (bool-handler (save-only save! [:show-terminal-progress]))

     :thinking-mode
     (keyword-handler
      #(chat-history/chat-history-set-thinking-mode! (:chat-history cs) %)
      (save-only save! [:thinking-mode]))

     :tool-display-mode
     (keyword-handler
      #(chat-history/chat-history-set-tool-display-mode! (:chat-history cs) %)
      (fn [mode]
        (save! [:tool-display-mode] mode)
        (when-let [hdr (:header-comp cs)]
          (expandable-text/expandable-text-set-expanded!
           hdr (= :expanded mode)))
        (when-let [lr (:loaded-resources-comp cs)]
          (loaded-resources/loaded-resources-set-expanded!
           lr (= :expanded mode)))
        (when (:tui cs)
          (tui/tui-request-render (:tui cs) true))))

     :editor-padding
     (editor-setting-handler cs protocols/editor-set-padding-x!
                             [:editor-padding-x])

     :output-padding
     (value-handler
      identity
      #(chat-history/chat-history-set-output-pad! (:chat-history cs) %)
      (save-only save! [:output-pad]))

     :autocomplete-max-visible
     (editor-setting-handler cs protocols/editor-set-autocomplete-max-visible!
                             [:autocomplete-max-visible])

     :show-hardware-cursor
     (bool-handler #(tui/tui-set-show-hardware-cursor! (:tui cs) %)
                   (save-only save! [:show-hardware-cursor]))

     ;; read from the hub session config at emit time — no runtime state needed
     :cache-miss-notices
     (bool-handler (save-only save! [:show-cache-miss-notices]))

     :reasoning-drop-notices
     (bool-handler (save-only save! [:show-reasoning-drop-notices]))}))

(defn- agent-row-handlers
  "Settings rows that change the agent runtime's live options and persist
   them on the hub."
  [{:keys [cs engine]}]
  (let [save! (hub-save! engine)]
    {:auto-compact
     (bool-handler
      #(runtime/set-auto-compact! engine %)
      (fn [on?]
        (save! [:auto-compact] on?)
        (when-let [f (:footer-comp cs)]
          (footer/footer-set-auto-compact! f on?))))

     :eval-only
     (bool-handler (fn [enabled?]
                     (runtime/set-run-options! engine {:eval-only enabled?})
                     (runtime/set-active-tools! engine nil))
                   (save-only save! [:eval-only]))

     :steering-mode
     (keyword-handler #(runtime/set-steering-mode! engine %)
                      (save-only save! [:steering-mode]))

     :follow-up-mode
     (keyword-handler #(runtime/set-follow-up-mode! engine %)
                      (save-only save! [:follow-up-mode]))

     :tree-filter-mode
     (keyword-handler (save-only save! [:tree-filter-mode]))

     :thinking
     (keyword-handler
      #(runtime/set-thinking-level! engine %)
      (fn [level]
        (save! [:thinking] level)
        (model-selector/sync-footer-model! cs)))

     :thinking-loop-guard-enabled
     (value-handler boolean
                    #(runtime/set-run-options!
                      engine {:thinking-loop-guard-enabled %})
                    (save-only save! [:thinking-loop-guard-enabled]))}))

(defn- http-row-handlers
  "The HTTP transport rows: the timeouts and the transport mode."
  [{:keys [engine]}]
  {:http-idle-timeout
   (timeout-handler engine http-idle-timeout-choices
                    #(runtime/set-http-idle-timeout-ms! engine %)
                    [:http-idle-timeout-ms])

   :http-total-timeout
   (timeout-handler engine http-total-timeout-choices
                    #(runtime/set-http-total-timeout-ms! engine %)
                    [:http-total-timeout-ms])

   :http-transport
   (keyword-handler identity
                    #(runtime/save-setting! engine [:http-transport] %))})

(defn- retry-row-handlers
  "The retry and repeat-loop-guard rows: the panel's volatiles hold the
   edited block, its saver applies and persists it."
  [{:keys [retry-atom save-retry! lg-atom save-lg!]}]
  {:auto-retry
   (swap-save-handler retry-atom :enabled [:retry :enabled]
                      save-retry! boolean)

   :max-retries
   (swap-save-handler retry-atom :max-retries [:retry :max-retries]
                      save-retry!)

   :base-delay-ms
   (swap-save-handler retry-atom :base-delay-ms [:retry :base-delay-ms]
                      save-retry!)

   :loop-guard-enabled
   (swap-save-handler lg-atom :enabled [:loop-guard :enabled]
                      save-lg! boolean)

   :loop-guard-threshold
   (swap-save-handler lg-atom :threshold [:loop-guard :threshold]
                      save-lg!)})

(defn- theme-row-handlers
  "pi: onThemeChange — persist the setting on the hub (a name or the
   automatic light/dark string) and apply it locally; auto settings enable
   color-scheme sync."
  [{:keys [cs engine]}]
  {:theme
   (value-handler
    identity
    #(theme-ctrl/set-theme-setting! (:theme-controller cs) %)
    #(runtime/save-setting! engine [:theme] %))})

(defn- row-handlers
  "The settings panel's per-row change handlers (pi: SettingsSelector's
   onChange): one entry per row id, each applying the value live and
   persisting it. CTX carries the panel's runtime pieces — :engine, :cs, and
   the retry / repeat-guard volatiles with their savers — so a handler never
   reads the surrounding let. Built per panel, since the volatiles are."
  [ctx]
  (merge (display-row-handlers ctx)
         (agent-row-handlers ctx)
         (http-row-handlers ctx)
         (retry-row-handlers ctx)
         (theme-row-handlers ctx)))

(defn- apply-row-change!
  "Dispatch one settings row change to its handler. An unknown row id is a
   programming error — the panel's items and the handler table derive from
   the same row set — so it fails loudly instead of silently dropping the
   change (the same IllegalArgumentException a `case` raises)."
  [handlers id value]
  (if-let [handler (get handlers id)]
    (handler value)
    (throw (IllegalArgumentException.
            (str "no settings handler for row " id)))))

(defn- settings-items
  "Rows for the settings panel: the fixed settings, the live-TUI rows,
   and the theme row when a theme controller is present. CS may omit
   :tui or :theme-controller."
  [{:keys [cs engine config retry-atom idle-ms total-ms current levels]}]
  (let [;; image rows (pi: after autocompact, only with terminal support)
        img-rows (image-rows)
        ;; the clear-on-shrink row needs the live tui (tests build a cs
        ;; without one; pi: clearOnShrink after autocomplete-max-visible)
        clear-on-shrink-row (when (:tui cs)
                              (bool-row :clear-on-shrink "Clear on shrink"
                                        (tui/tui-get-clear-on-shrink (:tui cs))
                                        "Clear empty rows when content shrinks (may cause flicker)"))
        base-items (into []
                         (concat [(bool-row :auto-compact "Auto-compact" (:auto-compact (runtime/run-options engine))
                                            "Automatically compact context when it gets too large")]
                                 img-rows
                                 [(bool-row :block-images "Block images" (:block-images (runtime/run-options engine))
                                            "Prevent images from being sent to LLM providers")
                                  (bool-row :eval-only "Eval-only mode"
                                            (:eval-only (runtime/run-options engine))
                                            "Enable only the eval tool; tool rows and extension tools stay off, eval verbs are unaffected")
                                  (bool-row :skill-commands "Skill commands"
                                            (cfg/get-enable-skill-commands-snapshot config)
                                            "Register skills as /skill:name commands")
                                  {:id :steering-mode
                                   :label "Steering mode"
                                   :description "Enter while streaming queues steering messages. 'one-at-a-time': deliver one, wait for response. 'all': deliver all at once."
                                   :value (name (:steering-mode (runtime/run-options engine)))
                                   :values ["one-at-a-time" "all"]}
                                  {:id :follow-up-mode
                                   :label "Follow-up mode"
                                   :description "Ctrl+Enter queues follow-up messages until the agent stops. 'one-at-a-time': deliver one, wait for response. 'all': deliver all at once."
                                   :value (name (:follow-up-mode (runtime/run-options engine)))
                                   :values ["one-at-a-time" "all"]}
                                  {:id :http-idle-timeout
                                   :label "HTTP idle timeout"
                                   :description "Maximum idle gap while waiting for HTTP headers or body chunks. Disable for local models that pause longer than two minutes."
                                   :value (format-idle-timeout idle-ms)
                                   :values (mapv :label http-idle-timeout-choices)}
                                  {:id :http-total-timeout
                                   :label "HTTP total timeout"
                                   :description "Whole-request deadline; 'use idle' follows the idle timeout, while 'disabled' leaves only the idle timeout."
                                   :value (format-total-timeout total-ms)
                                   :values (mapv :label http-total-timeout-choices)}
                                  {:id :http-transport
                                   :label "HTTP transport"
                                   :description "Outbound HTTP transport: platform (http-client, curl fallback) or curl for every request"
                     ;; the hub session config carries the transport the
                     ;; hub applies on a save-setting write
                                   :value (name (cfg/get-http-transport config))
                                   :values (mapv name http/transport-modes)}
                                  (bool-row :cache-miss-notices "Cache miss notices"
                                            (cfg/get-show-cache-miss-notices-snapshot config)
                                            "Show transcript notices for cache costs and provider recovery diagnostics")
                                  (bool-row :reasoning-drop-notices "Reasoning drop notices"
                                            (cfg/get-show-reasoning-drop-notices-snapshot config)
                                            "Show a notice when a provider withholds replayed reasoning or thinking")
                                  {:id :tree-filter-mode
                                   :label "Tree filter mode"
                                   :description "Default filter when opening /tree"
                                   :value (name (cfg/get-tree-filter-mode config))
                                   :values ["default" "no-tools" "user-only" "labeled-only" "all"]}
                                  {:id :thinking
                                   :label "Thinking level"
                                   :description "Thinking level for the current model"
                                   :value current
                                   :values levels}
                                  {:id :thinking-mode
                                   :label "Thinking display"
                                   :description "Thinking blocks: visible, the live tail while thinking (label after), or hidden"
                     ;; the live chat-history mode, not the startup config
                     ;; snapshot — Ctrl+T cycles it at runtime
                                   :value (name (if-let [ch (:chat-history cs)]
                                                  (chat-history/chat-history-get-thinking-mode ch)
                                                  :visible))
                                   :values ["visible" "stream-last" "hidden"]}
                                  {:id :tool-display-mode
                                   :label "Tool display"
                                   :description "How tool calls render: collapsed, expanded, or quiet"
                     ;; the live chat-history mode, not a startup snapshot
                     ;; — ctrl+o cycles it at runtime
                                   :value (name (or (when (:chat-history cs)
                                                      (chat-history/chat-history-get-tool-display-mode (:chat-history cs)))
                                                    :collapsed))
                                   :values ["collapsed" "expanded" "quiet"]}
                                  {:id :editor-padding
                                   :label "Editor padding"
                                   :description "Horizontal padding for input editor (0-3)"
                                   :value (cfg/get-editor-padding-x config)
                                   :values [0 1 2 3]}
                                  {:id :output-padding
                                   :label "Output padding"
                                   :description "Horizontal padding for user messages, assistant messages, and thinking"
                                   :value (cfg/get-output-pad config)
                                   :values [0 1]}
                                  {:id :autocomplete-max-visible
                                   :label "Autocomplete max items"
                                   :description "Max visible items in autocomplete dropdown (3-20)"
                                   :value (cfg/get-autocomplete-max-visible config)
                                   :values [3 5 7 10 15 20]}]
                                 (when clear-on-shrink-row
                                   [clear-on-shrink-row])
                                 [(bool-row :terminal-progress "Terminal progress"
                                            (cfg/get-show-terminal-progress-snapshot config)
                                            "Show OSC 9;4 progress indicators in the terminal tab bar")
                                  {:id :auto-retry
                                   :label "Auto retry"
                                   :description "Retry failed provider calls automatically"
                                   :value (:enabled @retry-atom)
                                   :values [true false]}
                                  {:id :max-retries
                                   :label "Max retries"
                                   :description "Maximum retry attempts"
                                   :value (:max-retries @retry-atom)
                                   :values [0 1 2 3 5 8 10]}
                                  {:id :base-delay-ms
                                   :label "Base delay (ms)"
                                   :description "Initial retry delay (exponential backoff)"
                                   :value (:base-delay-ms @retry-atom)
                                   :values [500 1000 2000 4000 8000]}
                                  {:id :loop-guard-enabled
                                   :label "Repeat guard"
                                   :description "Abort repeated identical tool calls (repeat-loop guard)"
                                   :value (:loop-guard-enabled (runtime/run-options engine))
                                   :values [true false]}
                                  {:id :loop-guard-threshold
                                   :label "Repeat threshold"
                                   :description "Repeated calls before the guard fires"
                                   :value (:loop-guard-threshold (runtime/run-options engine))
                                   :values [2 3 4 5]}
                                  {:id :thinking-loop-guard-enabled
                                   :label "Thinking repeat guard"
                                   :description "Also abort repeated identical thinking"
                                   :value (:thinking-loop-guard-enabled (runtime/run-options engine))
                                   :values [true false]}]))
        ;; hardware-cursor row needs the live tui, theme row the theme
        ;; controller (tests build a minimal cs without them)
        items (cond-> (if (:tui cs)
                        (conj base-items
                              (bool-row :show-hardware-cursor "Show hardware cursor"
                                        (tui/tui-get-show-hardware-cursor (:tui cs))
                                        "Show the terminal cursor while still positioning it for IME support"))
                        base-items)
                (:theme-controller cs)
                (conj {:id :theme
                       :label "Theme"
                       :description "Color theme for the interface"
                       :value (theme-ctrl/get-theme-selection (:theme-controller cs))
                       ;; pi: the Theme row opens the ThemeSubmenu (single
                       ;; names + the Automatic light/dark mode)
                       :submenu (fn [current-value done]
                                  (theme-submenu/make-theme-submenu
                                   current-value
                                   (theme-ctrl/get-terminal-theme (:theme-controller cs))
                                   (sort (keys (th/get-all-themes)))
                                   done
                                   :on-preview #(theme-ctrl/preview (:theme-controller cs) %)))}))]
    items))

(defn show-settings
  "Settings selector (pi: showSettingsSelector) — rows for every setting
   with a kmet backend; each change applies live and persists to the global
   settings.edn (pi: SettingsManager setters)."
  ([cs] (show-settings cs nil))
  ([cs on-close]
   (let [;; late binding: the escape callback disposes the frame, built below
         frame-atom (atom nil)
         engine (:engine cs)
         model (runtime/model-record engine)
         levels (if model (models/get-supported-thinking-levels model) [:off])
         current (or (some #{(keyword (runtime/thinking-level engine))} levels) (first levels))
         config (runtime/config engine)
         retry-atom (atom (cfg/get-retry-settings config))
        ;; Repeat-loop guard (kmet-specific): settings.edn :loop-guard block
         lg-atom (atom (cfg/get-loop-guard-settings config))
         apply-lg! (fn []
                     (let [lg @lg-atom]
                       (runtime/set-run-options! engine
                                                 {:loop-guard-enabled (:enabled lg)
                                                  :loop-guard-threshold (:threshold lg)})))
         save-lg! (partial save-setting-and-apply! engine apply-lg!)

        ;; or-guard: an explicit nil in settings.edn must not reach quot
         idle-ms (or (cfg/get-config-setting config :http-idle-timeout-ms 120000) 120000)
        ;; live value: nil (absent) = use idle; explicit = override
         total-ms (cfg/get-config-setting config :http-total-timeout-ms 0)
         apply-retry! (fn []
                        (let [r @retry-atom]
                          (runtime/set-run-options!
                           engine
                           {:max-retries (if (:enabled r) (:max-retries r) 0)
                            :base-delay-ms (:base-delay-ms r)
                            :max-agent-delay-ms (:max-agent-delay-ms r)})))
         save-retry! (partial save-setting-and-apply! engine apply-retry!)
         items (settings-items {:cs cs :engine engine :config config
                                :retry-atom retry-atom :idle-ms idle-ms
                                :total-ms total-ms :current current
                                :levels levels})
        ;; pi: SettingsSelector's onChange — the row table (one handler per
        ;; row id, each applying live and persisting) lives at module level;
        ;; an unknown id is a programming error, not a silent no-op.
         handlers (row-handlers {:engine engine
                                 :cs cs
                                 :retry-atom retry-atom
                                 :save-retry! save-retry!
                                 :lg-atom lg-atom
                                 :save-lg! save-lg!})
         on-change (fn [id value] (apply-row-change! handlers id value))
         on-escape (or on-close #(dock/close-atom! cs frame-atom))
        ;; Frame the list like pi's SettingsSelectorComponent (DynamicBorder +
        ;; SettingsList + DynamicBorder); the list is the focus target (pi:
        ;; showSelector's focus) since the frame container is inert chrome.
        ;; The frame is a compiled hiccup tree (dsl.md): the border chrome
        ;; and the settings list are both DSL-owned, and the instance is read
        ;; back through the ref right after compile (tui.md §2.4).
         sl-ref (engine/ref)
         frame (h/compile-tree
                [:container {}
                ;; the border color is read at render time: the frame is
                ;; compiled once, and a theme switch while the panel is open
                ;; must restyle the chrome (tui.md §9)
                 [:dynamic-border {:color-fn #(th/fg (th/get-current-theme) :accent %)}]
                 [:settings-list {:ref sl-ref
                                  :items items
                                  :enable-search true
                                  :on-change on-change
                                  :on-escape on-escape}]
                 [:dynamic-border {:color-fn #(th/fg (th/get-current-theme) :accent %)}]])
         sl @sl-ref]
    ;; pi: showSelector — mount the framed panel, focus the list
    ;; (focus: the interactive child)
     (if on-close
       (panel-dialog/map->PanelDialog
        {:root frame :focus-target sl :focused?-atom (atom false)})
       (do (dock/show-panel! cs frame-atom frame {:focus-target sl}) nil)))))

(defn make-settings-dialog
  "Build the /settings interaction dialog over the old settings menu. Each
   change applies live through the hub client; closing answers cancelled."
  [cs answer!]
  (show-settings cs #(answer! {:cancelled true :value nil})))