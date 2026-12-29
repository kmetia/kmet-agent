(ns kmet.ui.tui.interactive.ui-registry
  "The ExtensionUIContext implementation for the interactive mode: widget
   areas, custom components, dialogs, and editor transfer (pi:
   ExtensionUIContext)."
  (:require [clojure.string :as str]
            [babashka.fs :as fs]
            [kmet.app.debug :as debug]
            [kmet.app.config :as cfg]
            [kmet.tui.core :as tui]
            [kmet.tui.hikap :as hikap]
            [kmet.tui.protocols :as protocols]
            [kmet.tui.theme :as th]
            [kmet.tui.terminal :as term]
            [kmet.tui.keybindings :as tui-kb]
            [kmet.tui.autocomplete :as ac]
            [kmet.tui.components.spinner :as spinner]
            [kmet.tui.components.editor :as editor]
            [kmet.tui.components.container :as container]
            [kmet.tui.components.expandable-text :as expandable-text]
            [kmet.app.project-context :as context]
            [kmet.reakt.core :as r]
            [kmet.ai.models :as models]
            [kmet.app.session.core :as session]
            [kmet.ui.client :as runtime]
            [kmet.app.extensions.core :as extensions]
            [kmet.app.ui-port :as ui-port]
            [kmet.ui.tui.theme-controller :as theme-ctrl]
            [kmet.ui.tui.chat-history :as chat-history]
            [kmet.ui.tui.custom-dialog-adapter :as cda]
            [kmet.ui.tui.dock :as dock]
            [kmet.ui.tui.footer :as footer]
            [kmet.ui.tui.footer-data-provider :as fdp]
            [kmet.ui.tui.loaded-resources :as loaded-resources]
            [kmet.ui.tui.model-catalog :as model-catalog]
            [kmet.ui.tui.status-indicator :as status-indicator]
            [kmet.ui.tui.interactive.builtins :as builtins]
            [kmet.ui.tui.interactive.session-admin :as session-admin]
            [kmet.ui.tui.interactive.state :as state]
            [kmet.ui.tui.interactive.status :as status]
            [kmet.ui.tui.interactive.turn :as turn]))

;; ─── Extension UI registry (pi: ExtensionUIContext) ────────────────────────
;; build-layout installs this registry after the layout is live; extensions
;; call the kmet.app.extensions.core ui-* fns, which dispatch through it. All
;; closures capture the layout pieces they mutate.

(defn- prefix-filter
  "Items whose :value/:label or :description contains PREFIX (case-insensitive)."
  [items prefix]
  (let [needle (str/lower-case (str (or prefix "")))]
    (if (str/blank? needle)
      items
      (filterv (fn [it]
                 (str/includes? (str/lower-case
                                 (str (:value it) " " (:label it) " "
                                      (:description it)))
                                needle))
               items))))

(defn- hub-argument-completions
  "Give the hub catalog's `/new`, `/model` and `/thinking` commands argument
   completions from hub state: folder completions, the hub model catalog and
   the current model's thinking levels. The hub catalog carries no completion
   functions, so these client-side wrappers read hub APIs instead of a local
   command registry."
  [engine cmd]
  (case (:name cmd)
    "new"
    (assoc cmd :get-argument-completions
           (fn [prefix]
             (or (runtime/folder-completions engine prefix) [])))

    "model"
    (assoc cmd :get-argument-completions
           (fn [prefix]
             (prefix-filter
              (mapv (fn [m]
                      (let [v (model-catalog/model-full-id m)]
                        {:value v :label v}))
                    (runtime/available-models engine))
              prefix)))

    "thinking"
    (assoc cmd :get-argument-completions
           (fn [prefix]
             (let [model (runtime/model-record engine)
                   levels (if model
                            (models/get-supported-thinking-levels model)
                            [:off])]
               (prefix-filter
                (mapv (fn [l] {:value (name l) :label (name l)}) levels)
                prefix))))

    cmd))

(defn autocomplete-commands
  "The input-completion commands from the TUI command catalog: the hub
   session's builtins/extension commands and session-world prompts and skills,
   merged with the local front-end view commands and local fallback. Read per
   call, so a `/settings` toggle or `/config` write is picked up on the next
   autocomplete open. The path-taking commands complete folders on the hub
   when a client is attached."
  [engine]
  (let [catalog (mapv #(hub-argument-completions engine %)
                      (builtins/command-catalog engine))]
    (if (cfg/get-enable-skill-commands-snapshot (runtime/config engine))
      catalog
      (vec (remove #(= :skill (:source %)) catalog)))))

(defn make-widget-area-above
  "The above-editor widget strip as a fn component (dsl.md stage 4, pi:
   renderWidgets): a leading spacer plus the registered widgets. The widget
   map is read tracked — a :set-widget swap re-derives exactly once; the
   spacer is a tree element reused via the equal-props fast-path, widgets
   splice as foreign records (owned by the extension flow)."
  [widgets-atom]
  (fn [_props]
    ;; SEQ of sibling roots — widgets must be SIBLINGS of the spacer, not
    ;; its children (:spacer is a leaf tag; children on a leaf throws)
    (concat [[:spacer {:lines 1}]]
            (vals (r/tracked-deref widgets-atom)))))

(defn make-widget-area-below
  "Below-editor widget area (pi: renderWidgets) — the registered widgets
   only, no leading spacer."
  [widgets-atom]
  (fn [_props]
    (vals (r/tracked-deref widgets-atom))))

(defn- dispose-dialog-component!
  "Dispose an extension dialog/widget value (kmet.ui.tui.custom-dialog-adapter/
   dispose-component! — duck-typed :dispose, else the protocol multimethod)."
  [component]
  (cda/dispose-component! component))

(defn- widget-lines-tree
  "Protocol widget records carry plain string lines; compile them to the
   simple stacked text tree the local widget capability accepts."
  [lines]
  (into [:container {}]
        (map (fn [line]
               [:text {:padding-x 1 :padding-y 0} (str line)]))
        lines))

(defn- replace-statuses!
  "Replace the footer's extension statuses with STATUSES."
  [registry ftr statuses]
  (when ftr
    (doseq [k (keys @(:extension-statuses-atom ftr))]
      ((:set-status registry) k nil))
    (doseq [[k v] statuses]
      ((:set-status registry) k v))))

(defn- replace-widgets!
  "Replace WIDGETS in ABOVE/BELOW, disposing old extension widgets."
  [registry above below widgets]
  (doseq [[m placement] [[above :above-editor] [below :below-editor]]
          :when m
          k (keys @m)]
    ((:set-widget registry) k nil {:placement placement}))
  (doseq [[k v] widgets]
    ((:set-widget registry) k (widget-lines-tree (:lines v))
                            {:placement (:placement v)})))

(defn- set-extension-title!
  "Set TITLE, or restore the session's default terminal title when cleared."
  [registry cs title]
  (if (some? title)
    ((:set-title registry) title)
    (when (:engine cs)
      (try (state/update-terminal-title! cs)
           (catch Throwable _ nil)))))

(defn- make-extension-widget-component
  "Widget content forms (pi: renderWidgets' map values):
   - hiccup element tree → compiled once to a stamped component (spliceable
     into the widget strips; its dispose unwinds owned cleanups)
   - factory fn → (content t theme); a duck-typed render map result is
     adapted to a CustomDialogAdapter record so it splices into the strips'
     trees — component/record results pass through untouched"
  [t content]
  (if (fn? content)
    (let [c (content t (th/get-current-theme))]
      ;; a duck-typed map cannot splice into the widget strips' trees —
      ;; adapt it to a record; components/trees pass through untouched
      (if (and (map? c) (not (record? c)) (fn? (:render c)))
        (cda/map->CustomDialogAdapter
         {:render-fn (:render c)
          :handle-input-fn (:handle-input c)
          :invalidate-fn (:invalidate c)
          :dispose-fn (:dispose c)})
        c))
    (hikap/compile-tree content)))

(defn- normalize-custom-component
  "Accept an IComponent, a plain render map {:render :handle-input
   :invalidate :dispose} (pi: custom() accepts both a Component and a
   duck-typed object), or a hiccup element tree — maps and trees are
   wrapped in a CustomDialogAdapter RECORD so the result always splices
   into hiccup trees by record? (reify wrappers would trip reconcile:
   bb's satisfies? misses reifies from other evaluation contexts even
   though dispatch works on them). Trees compile once here and the
   adapter's dispose unwinds them."
  [x]
  (cond
    ;; structural branches first: maps/trees are recognized reliably,
    ;; satisfies? only decides for foreign component objects (records
    ;; satisfy robustly; a hostile reify failing it fails LOUD at the
    ;; ui-custom call site instead of crashing a render pass)
    (and (map? x) (not (record? x)) (fn? (:render x)))
    (cda/map->CustomDialogAdapter
     {:render-fn (:render x)
      :handle-input-fn (:handle-input x)
      :invalidate-fn (:invalidate x)
      :dispose-fn (:dispose x)})
    (vector? x)
    (let [comp (hikap/compile-tree x)]
      ;; static trees take no input; invalidate clears the compiled caches
      (cda/map->CustomDialogAdapter
       {:render-fn #(protocols/render comp %)
        :invalidate-fn #(protocols/invalidate comp)
        :dispose-fn #(hikap/dispose-tree! comp)}))
    ;; the protocol var, not kmet.tui.core's re-exported value: `extend`
    ;; (which is how SCI-backed extension components register their
    ;; implementations) rewrites the protocol var's root, so a re-export
    ;; captured at load time is a stale snapshot that misses impls added
    ;; later — the extension panel then fails `satisfies?` on the JVM host
    ;; and the dialog never mounts (bb's satisfies? is laxer)
    (satisfies? protocols/IComponent x) x))

(defn- transfer-editor!
  "Copy the app editor's wiring onto a custom editor component (pi:
   setCustomEditorComponent). Components implementing IEditorComponent get
   the method-based transfer (pi: setText/setPaddingX/setAutocomplete…);
   others get pi's duck-typed property copy of the record fields, plus the
   CustomEditor action-handler/keybinding extras in both cases."
  [app-ed custom-ed keybindings]
  (if (satisfies? protocols/IEditorComponent custom-ed)
    (do (protocols/editor-set-on-submit! custom-ed @(:on-submit app-ed))
        (protocols/editor-set-on-change! custom-ed @(:on-change app-ed))
        (protocols/editor-set-padding-x! custom-ed @(:padding-x app-ed))
        (protocols/editor-set-autocomplete-max-visible!
         custom-ed @(:autocomplete-max-visible app-ed))
        (when-let [p @(:autocomplete-provider app-ed)]
          (protocols/editor-set-autocomplete-provider! custom-ed p)))
    (doseq [field [:on-submit :on-change :padding-x
                   :autocomplete-provider :terminal-rows-atom]]
      (when (contains? custom-ed field)
        (reset! (get custom-ed field) @(get app-ed field)))))
  ;; pi: appearance properties are assigned whenever the target has them,
  ;; regardless of protocol (borderColor, kmet's dynamic-height source)
  (doseq [field [:border-fn :terminal-rows-atom]]
    (when (contains? custom-ed field)
      (reset! (get custom-ed field) @(get app-ed field))))
  (when (contains? custom-ed :action-handlers)
    (doseq [[action-id f] @(:action-handlers app-ed)]
      (swap! (:action-handlers custom-ed) assoc action-id f)))
  (when (contains? custom-ed :keybindings)
    (reset! (:keybindings custom-ed) keybindings))
  nil)

(defn- normalize-autocomplete-provider
  "Accept either an AutocompleteProvider or a duck-typed map with
   :get-suggestions (fn [state]) and optional :apply-completion,
   :should-trigger-file-completion, :get-trigger-characters (pi-style
   object). Returns a provider or nil for anything else."
  [x]
  (cond
    (satisfies? ac/AutocompleteProvider x) x
    (map? x) (reify ac/AutocompleteProvider
               (get-suggestions [_ lines cursor-line cursor-col opts]
                 (when-let [f (:get-suggestions x)]
                   (f {:lines lines :cursor-line cursor-line
                       :cursor-col cursor-col :opts opts})))
               (apply-completion [_ lines cursor-line cursor-col item prefix]
                 (if-let [f (:apply-completion x)]
                   (f {:lines lines :cursor-line cursor-line
                       :cursor-col cursor-col :item item :prefix prefix})
                   ;; default: replace the prefix with the item value
                   (let [line (nth lines cursor-line "")
                         start (max 0 (- cursor-col (count prefix)))
                         new-line (str (subs line 0 start) (:value item)
                                       (subs line cursor-col))]
                     {:lines (assoc lines cursor-line new-line)
                      :cursor-line cursor-line
                      :cursor-col (+ start (count (:value item)))})))
               (should-trigger-file-completion [_ lines cursor-line cursor-col]
                 (boolean (and (:should-trigger-file-completion x)
                               ((:should-trigger-file-completion x)
                                {:lines lines :cursor-line cursor-line
                                 :cursor-col cursor-col}))))
               (get-trigger-characters [_]
                 (vec (:get-trigger-characters x []))))
    :else nil))

(defn build-extension-ui-registry
  "Create the local ExtensionUIContext implementation for the live layout
   (pi: createExtensionUIContext). Returns the front-end-only capability map:
   widgets, shortcuts, custom components and local editor hooks. The layout
   registers it with the in-process client (`runtime/set-local-ui!`); dialogs,
   approvals and wire output travel the hub's front-end surface and session
   records."
  [{:keys [tui cs]}
   {:keys [ed ftr hdr ch sp1 fdp header-container
           widgets-above-atom widgets-below-atom]}
   theme-controller]
  (let [t tui
        custom-footer-atom (atom nil)
        custom-header-atom (atom nil)
        custom-dialog (atom nil) ; {:component c :close f}
        ;; the ACTIVE editor — the default or a swapped-in custom editor
        ;; (pi: this.editor is rebound by setCustomEditorComponent); the atom
        ;; lives on CoreState so action handlers outside this closure (e.g.
        ;; the external-editor flow) see the active editor too
        current-editor-atom (:current-editor-atom cs)
        editor-factory-atom (atom nil)
        extension-autocomplete-factories (atom [])
        terminal-input-unsubscribers (atom [])
        remove-dialog! (fn [component]
                         ;; the registry owns this dialog: leave whichever
                         ;; surface holds it first (each leave no-ops on the
                         ;; other), then dispose! checks the leave-first
                         ;; order; the dock and overlay focus guards restore
                         ;; input on removal.
                         (when (identical? component (:component @custom-dialog))
                           (reset! custom-dialog nil)
                           (tui/tui-hide-overlay t component)
                           (dock/close! cs component)
                           (tui/tui-request-render t)))
        close-dialog! (fn []
                        ;; Dismiss through the open dialog's own close fn so a
                        ;; waiting (:custom ...) caller is released instead of
                        ;; retaining the dialog; fall back to removing a
                        ;; component that never registered a close fn.
                        (if-let [close (:close @custom-dialog)]
                          (close nil)
                          (when-let [component (:component @custom-dialog)]
                            (reset! custom-dialog nil)
                            (tui/tui-hide-overlay t component)
                            (dock/close! cs component)
                            (tui/tui-request-render t))))
        rebuild-autocomplete-provider! (fn []
                                         ;; pi: setupAutocompleteProvider — each
                                         ;; extension factory wraps the provider
                                         ;; chain; nil results keep the base
                                         (let [base (ac/make-combined-provider
                                                     :commands-fn #(autocomplete-commands (:engine cs))
                                                     :base-path #(fdp/fdp-get-cwd fdp))
                                               provider (reduce (fn [prov factory]
                                                                  (or (normalize-autocomplete-provider
                                                                       (factory prov))
                                                                      prov))
                                                                base
                                                                @extension-autocomplete-factories)]
                                           (when (contains? @current-editor-atom
                                                            :autocomplete-provider)
                                             (editor/editor-set-autocomplete-provider!
                                              @current-editor-atom provider))
                                           nil))
        footer-data {:get-git-branch (fn [] (fdp/fdp-get-git-branch fdp))
                     :get-extension-statuses (fn []
                                               @(:extension-statuses-atom ftr))
                     :on-branch-change (fn [_f] (fn []))}
        registry
        {:notify (fn [message _type & [{:keys [duration-ms]}]]
                   (tui/tui-flash! t message :duration-ms duration-ms)
                   nil)
         ;; /session-style output for extension commands: append an :info
         ;; message to the chat history — part of the live transcript, no
         ;; overlay and nothing to dismiss (never sent to the LLM, never
         ;; persisted to the session; pi has no equivalent — kmet-specific).
         ;; A post while a response streams goes above it, so the live stream
         ;; stays the last entry.
         :chat-info (fn [label content]
                      (chat-history/chat-history-insert-before-streaming!
                       ch {:role :info :label label :content (str content)})
                      (tui/tui-request-render t)
                      nil)
         ;; pi: ctx.ui.custom — mount an extension-built component (built
         ;; with kmet.tui.*) as an overlay or in the editor dock; the
         ;; factory gets (tui theme keybindings close) and close resolves
         ;; the returned promise
         :custom (fn [factory {:keys [overlay overlay-options on-handle]}]
                   (let [p (promise)
                         saved-content (tui/editor-get-content @current-editor-atom)
                         closed (atom false)
                         component-ref (atom nil)
                         close (fn [result]
                                 (when-not @closed
                                   (reset! closed true)
                                   (remove-dialog! @component-ref)
                                   ;; the dock also restores the editor content
                                   ;; the dialog covered, paste bindings included
                                   (when-not overlay
                                     (tui/editor-set-content!
                                      @current-editor-atom saved-content))
                                   (deliver p result)))]
                     (try
                       ;; pi: custom() accepts a Promise<Component> — deref
                       ;; with a timeout; a timeout or nil factory result
                       ;; hits the same error path as a throwing factory
                       (let [raw (factory t (th/get-current-theme) (tui-kb/get-global-keybindings) close)
                             raw (if (instance? clojure.lang.IDeref raw)
                                   (deref raw 5000 ::timeout)
                                   raw)
                             component (normalize-custom-component raw)]
                         (when (or (nil? component) (= ::timeout raw))
                           (when-not @closed
                             (throw (ex-info "ui-custom factory returned no component (or timed out)" {}))))
                         (when-not @closed
                           ;; a previous live dialog (defensive — normal
                           ;; flow closes first) leaves before the new one
                           ;; mounts and is released with nil
                           (close-dialog!)
                           (reset! component-ref component)
                           (reset! custom-dialog {:component component :close close})
                           (if overlay
                             (let [opts (if (fn? overlay-options)
                                          (overlay-options)
                                          overlay-options)
                                   handle (tui/tui-show-overlay t component opts)]
                               (when on-handle (on-handle handle)))
                             (dock/cover! cs component {:borrowed? true}))))
                       (catch Exception e
                         (when-not @closed
                           (reset! closed true)
                           (close-dialog!)
                           (tui/tui-flash! t (str "Extension UI error: " (ex-message e)))
                           (deliver p nil))))
                     p))
         ;; footer-set-extension-status! swaps a track!-watched atom —
         ;; the watch schedules the frame (§3.4), no manual poke
         :set-status (fn [key text]
                       (footer/footer-set-extension-status! ftr key text))
         :set-widget (fn [key content options]
                       (let [placement (or (:placement options) :above-editor)
                             m (if (= :below-editor placement) widgets-below-atom widgets-above-atom)
                             existing (or (get @widgets-above-atom key)
                                          (get @widgets-below-atom key))]
                         ;; pi: removeExisting disposes the old widget on
                         ;; replace AND remove — skipping :remove would leak
                         ;; its cleanups. Duck-typed maps carry :dispose;
                         ;; compiled trees are IComponents. Clear both
                         ;; placements so a cleared record without a placement
                         ;; removes a below-editor widget too.
                         (when existing
                           (dispose-dialog-component! existing))
                         (swap! widgets-above-atom dissoc key)
                         (swap! widgets-below-atom dissoc key)
                         (when content
                           (swap! m assoc key
                                  (make-extension-widget-component t content)))
                         ;; the area roots track the widget maps — the swap
                         ;; alone re-derives them and schedules the frame
                         ;; (§3.4); pre-first-frame registrations land in the
                         ;; roots' first render anyway
                         nil))
         :set-footer (fn [factory]
                       ;; tui-remove-child removes AND disposes through the
                       ;; tolerant verb — one disposal, not two
                       (when-let [cf @custom-footer-atom]
                         (tui/tui-remove-child t cf))
                       (tui/tui-remove-child t ftr)
                       (if factory
                         (let [cf (factory t (th/get-current-theme) footer-data)]
                           (reset! custom-footer-atom cf)
                           (tui/tui-add-child t cf))
                         (do (reset! custom-footer-atom nil)
                             (tui/tui-add-child t ftr)))
                       (tui/tui-request-render t))
         :set-header (fn [factory]
                       (when-some [prev @custom-header-atom]
                         (when-not (identical? prev hdr)
                           (dispose-dialog-component! prev))
                         (reset! custom-header-atom nil))
                       (let [child (if factory (factory t (th/get-current-theme)) hdr)]
                         ;; track the custom header so a later swap/reset can
                         ;; dispose it; the default hdr is never stored
                         (reset! custom-header-atom (when factory child))
                         (container/container-clear header-container)
                         (container/container-add-child header-container sp1)
                         (container/container-add-child header-container child)
                         (container/container-add-child header-container sp1)
                         (when-not factory
                           (expandable-text/expandable-text-rebuild! hdr))
                         (tui/tui-request-render t)))
         :set-title (fn [title]
                      (when-let [term @(:terminal t)] (term/set-title! term title)))
         :on-terminal-input (fn [handler]
                              (tui/tui-add-input-listener t handler)
                              (let [unsub (fn [] (tui/tui-remove-input-listener t handler))]
                                (swap! terminal-input-unsubscribers conj unsub)
                                unsub))
         :set-editor-text (fn [text]
                            (tui/editor-set-text! @current-editor-atom text)
                            (tui/tui-request-render t))
         :get-editor-text (fn [] (tui/editor-get-expanded-text @current-editor-atom))
         :paste-to-editor (fn [text]
                            (tui/handle-input @current-editor-atom
                                              (str "\u001b[200~" text "\u001b[201~")))
         :set-working-indicator (fn [options]
                                  (spinner/spinner-set-indicator!
                                   (:spinner (:status-indicator cs)) options)
                                  (tui/tui-request-render t))
         :set-working-message (fn [message]
                                (status-indicator/status-indicator-set-text! (:status-indicator cs)
                                                                             (or message "Working"))
                                (tui/tui-request-render t))
         :set-working-visible (fn [visible?]
                                ;; Pi: setWorkingVisible — clearStatusIndicator("working")
                                ;; when hiding (kind-gated: a transient retry/
                                ;; compaction/share indicator stays), re-show the
                                ;; working indicator when showing (only while the
                                ;; turn runs, and only when it isn't already the
                                ;; active status — pi checks the active kind, so
                                ;; re-showing never restarts a spinning clock).
                                ;; both branches schedule through the
                                ;; guarded :status-current swap when real
                                (if visible?
                                  (when (and (runtime/turn-running? (:engine cs))
                                             (not (status-indicator/status-indicator-active?
                                                   (:status-indicator cs))))
                                    (status/activate-working-indicator! cs))
                                  (status/clear-status-indicator! cs :working)))
         :set-hidden-thinking-label (fn [label]
                                      ;; one reset! on the shared label atom;
                                      ;; assistant messages' watches schedule
                                      (chat-history/chat-history-set-hidden-thinking-label!
                                       ch label))
         :set-thinking-mode (fn [mode]
                              ;; the setting and the transcript stay in
                              ;; lockstep (like set-tool-display-mode): one
                              ;; reset! on the shared mode atom, persisted for
                              ;; the next start, reflowed immediately
                              (let [mode (keyword mode)]
                                (when (not= mode (chat-history/chat-history-get-thinking-mode ch))
                                  (chat-history/chat-history-set-thinking-mode! ch mode)
                                  (try (runtime/save-setting! (:engine cs) [:thinking-mode] mode)
                                       (catch Exception e
                                         (debug/log "Failed to persist thinking-mode: " e)))
                                  (turn/request-global-reflow-render! cs))))
         :set-editor-component (fn [factory]
                                 (let [prev-ed @current-editor-atom
                                       prev-content (tui/editor-get-content prev-ed)]
                                   ;; pi parity: setCustomEditorComponent runs
                                   ;; disposeActiveSelector() then clears the dock —
                                   ;; the swap disposes whatever it held, and a
                                   ;; displaced selector's done() goes inert
                                   (dock/clear! cs)
                                   ;; the editor is not a dock entry (the dock area
                                   ;; splices it foreign), so the swap must dispose
                                   ;; the editor it displaces — never the default `ed`
                                   (when-not (identical? prev-ed ed)
                                     (dispose-dialog-component! prev-ed))
                                   (if factory
                                     (let [new-ed (factory t (th/get-current-theme) (tui-kb/get-global-keybindings))]
                                       (transfer-editor! ed new-ed (tui-kb/get-global-keybindings))
                                       (tui/editor-set-content! new-ed prev-content)
                                       (tui/tui-set-focus t new-ed)
                                       ;; tracked by the dock area: the swap alone re-derives
                                       (reset! current-editor-atom new-ed))
                                     (do (tui/editor-set-content! ed prev-content)
                                         (tui/tui-set-focus t ed)
                                         (reset! current-editor-atom ed)))
                                   (reset! editor-factory-atom factory)
                                   (tui/tui-request-render t)))
         :add-autocomplete-provider (fn [factory]
                                      (swap! extension-autocomplete-factories conj factory)
                                      (rebuild-autocomplete-provider!))
         :set-theme (fn [theme-or-name]
                      ;; pi: setTheme — Theme instances go through
                      ;; setThemeInstance; names through setThemeName (which
                      ;; disables auto-sync). kmet has no settings write
                      ;; path — the switch is applied live only.
                      (if (instance? kmet.tui.theme.Theme theme-or-name)
                        (theme-ctrl/set-theme-instance! theme-controller theme-or-name)
                        (theme-ctrl/set-theme-name! theme-controller theme-or-name true)))
         :get-tools-expanded (fn [] (chat-history/chat-history-get-tool-expanded ch))
         :set-tools-expanded (fn [expanded?]
                               ;; the flag swap invalidates every tool
                               ;; component's watch, which schedules the frame
                               (let [current? (chat-history/chat-history-get-tool-expanded ch)]
                                 (when (not= current? expanded?)
                                   (chat-history/chat-history-toggle-tool-expanded! ch)
                                   (turn/request-global-reflow-render! cs))))
         :get-tool-display-mode (fn [] (chat-history/chat-history-get-tool-display-mode ch))
         :set-tool-display-mode (fn [mode]
                                  (when (not= mode (chat-history/chat-history-get-tool-display-mode ch))
                                    (chat-history/chat-history-set-tool-display-mode! ch mode)
                                    (try (runtime/save-setting! (:engine cs) [:tool-display-mode] mode)
                                         (catch Exception e
                                           (debug/log "Failed to persist tool-display-mode: " e)))
                                    (expandable-text/expandable-text-set-expanded!
                                     (:header-comp cs) (= :expanded mode))
                                    (loaded-resources/loaded-resources-set-expanded!
                                     (:loaded-resources-comp cs) (= :expanded mode))
                                    (turn/request-global-reflow-render! cs)))
         ;; pi: registerShortcut — a raw key-id bound as a priority editor
         ;; action, checked before every builtin app binding (escape
         ;; included). The keybinding definition is registered on the global
         ;; manager so key-hints and user overrides resolve. Last
         ;; registration of a key wins; deregistration removes only its own.
         :register-shortcut! (fn [key-id {:keys [description handler]}]
                               (let [kmgr (tui-kb/get-global-keybindings)
                                     key-id (str/lower-case (str key-id))]
                                 (tui-kb/register-definition!
                                  kmgr key-id
                                  {:default-keys [key-id]
                                   :description (or description "Extension shortcut")})
                                 (editor/editor-set-priority-action!
                                  ed key-id
                                  (fn []
                                    (try
                                      (handler (extensions/build-extension-context))
                                      (catch Exception e
                                        (tui/tui-flash!
                                         t (str "Extension shortcut error: " (ex-message e)))))))
                                 (fn []
                                   (tui-kb/unregister-definition! kmgr key-id)
                                   (editor/editor-set-priority-action! ed key-id nil))))
         ;; Extension context (pi: ExtensionContext) — captures the live
         ;; layout/agent state per call; the headless default in
         ;; extensions.clj covers everything else (mode/has-ui/…)
         :build-context (fn []
                          ;; read the engine live on every call: a session swap
                          ;; replaces the agent-state record, so a captured
                          ;; record's :session field would go stale (compact)
                          (let [engine (:engine cs)
                                ;; pi: isIdle — a run stays active through the
                                ;; settle window (isStreaming outlives the last
                                ;; attempt) and a compaction is not idle either
                                idle? (fn []
                                        (and (not (state/turn-running? cs))
                                             (not (runtime/compacting? engine))))]
                            (merge (runtime/extension-context engine)
                                   {:mode :interactive
                                    :has-ui true
                                    :cwd (fdp/fdp-get-cwd fdp)
                                    :is-idle idle?
                                    :has-pending-messages (fn []
                                                            (runtime/has-queued-messages? engine))
                                    :signal (fn [] (runtime/cancel-signal engine))
                                    :abort (fn []
                                      ;; pi: abort() acts while a run is active
                                      ;; (including the settle window) or a
                                      ;; compaction is running
                                             (when-not (idle?)
                                        ;; pi: ctx.abort() restores queued
                                        ;; steering/follow-up messages to the
                                        ;; editor before aborting — a message
                                        ;; only reaches the chat once the loop
                                        ;; consumes it, so clearing the queues
                                        ;; without restoring would drop it
                                        ;; entirely (restoreQueuedMessagesToEditor
                                        ;; {abort:true})
                                               (turn/restore-queued-messages! cs)
                                               (runtime/abort! (:engine cs))))
                                    :shutdown (fn [] (tui/tui-stop t))
                                    :get-context-usage (fn []
                                                  ;; pi: null without an
                                                  ;; active session
                                                         (when-let [_ (fdp/fdp-get-session fdp)]
                                                           (let [tokens (fdp/fdp-context-tokens fdp)
                                                                 window (fdp/fdp-get-context-window fdp)]
                                                             {:tokens tokens
                                                              :context-window window
                                                              :percent (when (and tokens window
                                                                                  (pos? window))
                                                                         (int (* 100.0 (/ tokens window))))})))
                                    :compact (fn [& [{:keys [custom-instructions
                                                             keep-user-turns
                                                             on-complete on-error]}]]
                                               (case (runtime/request-compaction! engine
                                                                                  custom-instructions
                                                                                  {:keep-user-turns keep-user-turns
                                                                                   :on-complete (fn [result]
                                                                                                  (when on-complete
                                                                                                    (on-complete {:result result})))
                                                                                   :on-error (fn [e]
                                                                                               (when on-error (on-error e)))})
                                          ;; A run in flight defers the
                                          ;; compaction until it settles
                                          ;; (kmet's cancel is cooperative —
                                          ;; pi aborts the run first). Also
                                          ;; the answer while a compaction is
                                          ;; already in flight.
                                                 :compacting
                                                 (when on-error
                                                   (on-error (ex-info
                                                              "Compaction already in progress."
                                                              {:type :busy})))
                                          ;; :started / :scheduled — the
                                          ;; callbacks fire when the
                                          ;; compaction runs (or fails)
                                                 nil))
                                    :get-system-prompt (fn [] (runtime/system-prompt engine))
                                    :get-system-prompt-options (fn []
                                                                 (let [config (runtime/config (:engine cs))]
                                                            ;; pi: getSystemPromptOptions — the prompt's build
                                                            ;; inputs; cwd is the runtime one (a switched
                                                            ;; session's), context files stay the launch dir's
                                                                   {:custom-prompt (cfg/get-custom-prompt config)
                                                                    :append-prompt (cfg/get-append-system-prompt config)
                                                                    :cwd (state/runtime-cwd cs)
                                                                    :context-files (context/load-project-context-files
                                                                                    (cfg/get-agent-dir)
                                                                                    (str (fs/cwd)))}))
                                    :wait-for-idle (fn []
                                              ;; pi: waitForIdle
                                                     (if (idle?)
                                                       nil
                                                       (let [p (promise)]
                                                         (future
                                                           (loop []
                                                             (if (idle?)
                                                               (deliver p true)
                                                               (do (Thread/sleep 100) (recur)))))
                                                         p)))
                                    :reload (fn [] (builtins/handle-reload cs nil))
                                    :new-session (fn [& _]
                                                   (session-admin/handle-new-session cs)
                                                   {:cancelled false})
                                    :fork (fn [entry-id & _]
                                            (if entry-id
                                              (do (session-admin/fork-at! cs entry-id) {:cancelled false})
                                              {:cancelled true}))
                                    :navigate-tree (fn [target-id & [{:keys [summarize
                                                                             custom-instructions
                                                                             replace-instructions
                                                                             label]}]]
                                              ;; a run in flight would render its events into
                                              ;; the new branch (the /tree command refuses too)
                                                     (if (state/turn-running? cs)
                                                       {:cancelled true}
                                                       (if-let [sess (runtime/session (:engine cs))]
                                                         (if-let [entry (session/get-entry sess
                                                                                           target-id)]
                                                           (do (session-admin/navigate-tree! cs sess entry
                                                                                             (boolean summarize)
                                                                                             custom-instructions
                                                                                             (boolean replace-instructions)
                                                                                             label)
                                                               {:cancelled false})
                                                           {:cancelled true})
                                                         {:cancelled true})))
                                    :switch-session (fn [session-path & _]
                                               ;; a run in flight would render its events into the
                                               ;; switched session (the /resume command refuses too)
                                                      (if (state/turn-running? cs)
                                                        {:cancelled true}
                                                        (try
                                                   ;; pi: switchSession → the handle's
                                                   ;; :resume-session! (emitBeforeSwitch, load,
                                                   ;; swap, session_start) + this front end's install
                                                          (let [result (runtime/switch-session! (:engine cs) session-path)]
                                                            (if (:cancelled result)
                                                              {:cancelled true}
                                                              (do (session-admin/after-session-move! cs result)
                                                                  (session-admin/replay-session! cs (runtime/session (:engine cs)) true)
                                                                  {:cancelled false})))
                                                          (catch Exception _ {:cancelled true}))))
                                    :is-project-trusted (fn [] false)})))
         :reset (fn []
                  ;; pi: resetExtensionUI — dispose widgets, restore
                  ;; footer/header/editor, clear statuses + working
                  ;; customization, drop terminal input listeners
                  (doseq [m [widgets-above-atom widgets-below-atom]]
                    (doseq [w (vals @m)]
                      (dispose-dialog-component! w)))
                  (reset! widgets-above-atom {})
                  (reset! widgets-below-atom {})
                  (when-some [prev @custom-footer-atom]
                    (tui/tui-remove-child t prev)
                    (reset! custom-footer-atom nil)
                    (tui/tui-add-child t ftr))
                  (when-some [prev @custom-header-atom]
                    (when-not (identical? prev hdr)
                      (dispose-dialog-component! prev))
                    (reset! custom-header-atom nil)
                    (container/container-clear header-container)
                    (container/container-add-child header-container sp1)
                    (container/container-add-child header-container hdr)
                    (container/container-add-child header-container sp1)
                    (expandable-text/expandable-text-rebuild! hdr))
                  (close-dialog!)
                  (doseq [unsub @terminal-input-unsubscribers]
                    (try (unsub) (catch Exception _)))
                  (reset! terminal-input-unsubscribers [])
                  (doseq [key (keys @(:extension-statuses-atom ftr))]
                    (footer/footer-set-extension-status! ftr key nil))
                  (spinner/spinner-set-indicator! (:spinner (:status-indicator cs)) nil)
                  (status-indicator/status-indicator-set-text! (:status-indicator cs) nil)
                  (chat-history/chat-history-set-hidden-thinking-label! ch nil)
                  (reset! extension-autocomplete-factories [])
                  (rebuild-autocomplete-provider!)
                  (when @editor-factory-atom
                    (let [prev-ed @current-editor-atom
                          prev-content (tui/editor-get-content prev-ed)]
                      (when-not (identical? prev-ed ed)
                        (tui/editor-set-content! ed prev-content)
                        (dispose-dialog-component! prev-ed))
                      (tui/tui-set-focus t ed)
                      (reset! current-editor-atom ed))
                    (reset! editor-factory-atom nil))
                  ;; restore any open dialog
                  (dock/clear! cs)
                  (tui/tui-set-focus t ed)
                  (reset! current-editor-atom ed)
                  (when (tui/tui-has-overlay? t) (tui/tui-hide-overlay t))
                  (tui/tui-request-render t))}
        ui-record-port (ui-port/record-port
                        registry
                        (fn [record]
                          (when-let [conn (:client-conn cs)]
                            (runtime/ui! conn record))))
        apply-output! (fn [record]
                        (case (:method record)
                          :notify ((:notify registry) (:message record)
                                                      (:notify-type record))
                          :set-status ((:set-status registry)
                                       (:status-key record)
                                       (:status-text record))
                          :set-widget (let [lines (:widget-lines record)]
                                        ((:set-widget registry)
                                         (:widget-key record)
                                         (when lines (widget-lines-tree lines))
                                         {:placement (:widget-placement record)}))
                          :set-title ((:set-title registry) (:title record))
                          :chat-info ((:chat-info registry) (:label record)
                                                            (:content record))
                          :set-editor-text ((:set-editor-text registry)
                                            (:text record))
                          :restore-editor-text
                          (when (str/blank? (str ((:get-editor-text registry))))
                            ((:set-editor-text registry) (:text record)))
                          :paste-to-editor ((:paste-to-editor registry)
                                            (:text record))
                          nil))
        apply-state! (fn [{:keys [statuses widgets title]}]
                       (replace-statuses! registry ftr statuses)
                       (replace-widgets! registry widgets-above-atom
                                         widgets-below-atom widgets)
                       (set-extension-title! registry cs title)
                       nil)
        context-sink (fn [msg] (runtime/add-context-message! (:engine cs) msg))
        entry-sink (fn [entry]
                     (when-let [rendered (session-admin/run-entry-renderer
                                          (extensions/get-entry-renderer (:custom-type entry)) entry)]
                       (chat-history/chat-history-insert-before-streaming!
                        (:chat-history cs)
                        (session-admin/renderer-result->message rendered))
                       (when t
                         (tui/tui-request-render t))))]
    ;; The capability map (with its local sinks) is returned for local callers
    ;; and tests; nothing is installed process-wide. A hub session's front end
    ;; is published on its own handle and travels its `*agent-context*` binding.
    (assoc ui-record-port
           :context-sink context-sink
           :entry-sink entry-sink
           :apply-record apply-output!
           :apply-state apply-state!)))

(defn- apply-extension-ui!
  [cs key value]
  (when-let [apply! (get-in cs [:extension-ui key])]
    (apply! value))
  nil)

(defn apply-record!
  "Apply a non-dialog extension `:ui-request` output record (notify, status,
   widget, title, chat-info, editor text/paste) to CS's local terminal UI."
  [cs record]
  (apply-extension-ui! cs :apply-record record))

(defn apply-state!
  "Apply a `:ui-state` snapshot to CS's local terminal UI, replacing extension
   statuses and widgets and setting the title."
  [cs record]
  (apply-extension-ui! cs :apply-state record))

(defn reset-state!
  "Clear extension statuses and widgets and restore the default terminal title
   when the session stream resets."
  [cs]
  (apply-state! cs {:statuses {} :widgets {} :title nil}))
