(ns kmet.ui.tui.interactive.builtins
  "Builtin client-side view commands for the interactive mode: `/help`,
   `/hotkeys`, `/quit`, `/copy` and `/theme`, plus the local reload view
   re-apply. Session-affecting commands and extension commands live on the hub
   (`kmet.app.commands`); the TUI reads them from the hub's `get-commands`
   catalog."
  (:require [clojure.string :as str]
            [kmet.app.debug :as debug]
            [kmet.app.config :as cfg]
            [kmet.tui.core :as tui]
            [kmet.tui.protocols :as protocols]
            [kmet.tui.theme :as th]
            [kmet.tui.terminal :as term]
            [kmet.tui.components.expandable-text :as expandable-text]
            [kmet.tui.components.editor :as editor]
            [kmet.app.session.core :as session]
            [kmet.ui.client :as runtime]
            [kmet.app.commands :as commands]
            [kmet.app.keybindings :as app-kb]
            [kmet.app.packages :as packages]
            [kmet.ui.tui.theme-controller :as theme-ctrl]
            [kmet.ui.tui.chat-history :as chat-history]
            [kmet.ui.tui.hotkeys :as hotkeys-ui]
            [kmet.ui.tui.loaded-resources :as loaded-resources]
            [kmet.ui.tui.footer :as footer]
            [kmet.ui.tui.subs :as subs]
            [kmet.tui.clipboard :as clipboard]
            [kmet.tui.terminal-escape :as lib-term]
            [kmet.ui.tui.interactive.resources :as resources]
            [kmet.ui.tui.interactive.state :as state]))
;; ─── Command handling ──────────────────────────────────────────────────────

(defn command-catalog
  "The TUI's one command catalog: the attached hub session's command catalog
   merged with the client's front-end-only view commands. The hub catalog is
   authoritative for hub commands (extension commands, portable builtins and
   the interactive builtins); the client adds only its own view commands and
   has no local fallback without an attached connection."
  [engine]
  (let [hub (runtime/commands engine :interactive)
        names (into #{} (map :name) hub)
        view-commands (filter #(and (commands/frontend-only? %)
                                    (not (contains? names (:name %))))
                              (commands/get-commands :interactive))]
    (vec (concat hub view-commands))))

(defn- help-text
  "Help message derived from the TUI's command catalog (hub commands plus the
   local front-end view commands)."
  [engine]
  (let [catalog (command-catalog engine)
        cmd-lines
        (mapv (fn [c]
                (let [name (:name c)
                      hint (:argument-hint c)
                      usage (if hint (str " /" name " " hint) (str " /" name))
                      desc (:description c "")]
                  (str "  " usage
                       (apply str (repeat (max 1 (- 32 (count usage))) " "))
                       desc)))
              catalog)]
    (str "Available commands:\n"
         (clojure.string/join "\n" cmd-lines)
         "\n\nShortcuts:\n"
         "  Enter      — Submit message\n"
         "  Escape     — Cancel current turn / bash\n"
         "  Ctrl+C     — Clear editor (press twice to quit)\n"
         "  Ctrl+D     — Quit (when editor is empty)\n"
         "  Ctrl+Q     — Quit kmet (from anywhere)\n"
         "  Ctrl+G     — Open external editor\n"
         "  Ctrl+O     — Cycle tool display (collapsed/expanded/quiet)\n"
         "  Ctrl+T     — Cycle thinking display (visible/stream-last/hidden)\n"
         "  Ctrl+L     — Select model\n"
         "  Up/Down    — Scroll chat history")))

(declare handle-reload)

(defn- switch-theme!
  "Apply NAME to CS's theme controller and persist it. Returns the transcript
   message describing the result."
  [cs tc name]
  (if-let [auto (th/parse-auto-theme-setting name)]
    (if (and (th/get-theme (:light-theme auto))
             (th/get-theme (:dark-theme auto)))
      (do (theme-ctrl/set-theme-setting! tc name)
          (runtime/save-setting! (:engine cs) [:theme] name)
          (str "Switched to automatic theme \"" name "\"."))
      (str "Failed to load theme \"" name "\": unknown theme name"))
    (let [result (theme-ctrl/set-theme-name! tc name)]
      (when (:success result)
        (runtime/save-setting! (:engine cs) [:theme] name))
      (if (:success result)
        (str "Switched to theme \"" name "\".")
        (str "Failed to load theme \"" name "\": " (:error result))))))

;; ─── Session info (/session) ────────────────────────────────────────────────

(defn- register-builtin-command!
  "Register an interactive builtin slash command. A non-reserved command
   yields to an extension that already took the name; a reserved builtin
   (e.g. /tools) claims it (commands/register-builtin! owns that rule).

   The registry calls handlers with the command ctx ({:runtime :ui
   :frontend}); these builtins are written against the interactive UI
   value, so the wrapper passes (:state (:ui ctx)) — the CoreState. Tests
   that call a handler directly with a raw CoreState keep working: a map
   without :runtime is taken as the view value itself. Builtins carry the
   :interactive front-end tag, so a future non-terminal front end's
   autocomplete and dispatch filter them out."
  [cmd]
  (commands/register-builtin!

   (assoc cmd
          :frontend :interactive
          :scope :frontend
          :handler (fn [ctx args]
                     ((:handler cmd)
                      (if (contains? ctx :runtime) (:state (:ui ctx)) ctx)
                      args)))))

(defn- make-hotkey-wired?
  "Predicate over a keybinding id: is it wired in this interactive mode?
   TUI ids are the editor's own (it implements the ids it declares); an app
   action counts only when a handler is installed on the editor
   (editor-set-on-action! — read live, so the predicate cannot drift from
   the wiring) or a global input listener owns the id (app.quit, see
   turn/global-quit-listener). /hotkeys shows wired bindings only: a declared
   pi-parity id whose action was never installed (app.message.copy in the
   main editor) stays out."
  [cs]
  (let [installed (into #{"app.quit"}
                        (when-let [ed (:editor cs)]
                          (editor/editor-app-action-ids ed)))]
    (fn [id]
      (or (not (str/starts-with? id "app."))
          (contains? installed id)))))

(defn register-builtin-commands!
  "Register the TUI's client-side view commands (`/help`,
   `/hotkeys`, `/quit`, `/copy`, `/theme`). Session-affecting
   commands and extension commands live on the hub and come from
   its `get-commands` catalog; a remote client registers no hub
   commands locally."
  ([_config]
   (register-builtin-command!
    {:name "quit"
     :description "Exit kmet"
     :handler (fn [cs _]
                (debug/log "/quit command")
                (tui/tui-stop (:tui cs)))})
   (register-builtin-command!
    {:name "help"
     :description "Show available commands and shortcuts"
     :handler (fn [cs _]
                (chat-history/chat-history-add-message! (:chat-history cs)
                                                        {:role :assistant
                                                         :content (help-text (:engine cs))}))})
   (register-builtin-command!
    {:name "hotkeys"
     :description "Show all keyboard shortcuts"
     :handler (fn [cs _]
                (chat-history/chat-history-add-message!
                 (:chat-history cs)
                 {:component (hotkeys-ui/make-hotkeys-view
                              (make-hotkey-wired? cs))}))})
   (register-builtin-command!
    {:name "copy"
     :description "Copy last agent message to clipboard"
     :handler (fn [cs _]
                (let [sess (runtime/session (:engine cs))
                      chat (:chat-history cs)]
                  (cond
                    (nil? sess)
                    (chat-history/chat-history-add-message! chat
                                                            {:role :info :label "Copy"
                                                             :content "No active session."})

                    :else
                    (if-let [text (session/get-last-assistant-text sess)]
                      (if (clipboard/copy-text! text)
                        (tui/tui-flash! (:tui cs) "Copied!")
                        (if (lib-term/osc52-copy! (term/write-fn @(:terminal (:tui cs)))
                                                  text)
                          (tui/tui-flash! (:tui cs) "Copied!")
                          (chat-history/show-warning! chat
                                                      "No clipboard tool available on this system.")))
                      (chat-history/show-warning! chat
                                                  "No agent messages to copy yet.")))))})
   (register-builtin-command!
    {:name "theme"
     :description "Switch theme"
     :argument-hint "<name|light-theme/dark-theme>"
     :get-argument-completions
     (fn [_]
       (mapv (fn [t] {:value t :label t})
             (sort (keys (th/get-all-themes)))))
     :handler (fn [cs args]
                (let [tc (:theme-controller cs)
                      name (str/trim (or args ""))]
                  (chat-history/chat-history-add-message!
                   (:chat-history cs)
                   {:role :assistant
                    :content (if (seq name)
                               (switch-theme! cs tc name)
                               (str "Current theme: "
                                    (theme-ctrl/get-active-theme-name tc)
                                    "\nAvailable themes: "
                                    (str/join ", " (sort (keys (th/get-all-themes))))
                                    "\nUsage: /theme <name|light-theme/dark-theme>"))})))})))

(defn- apply-editor-config!
  [cs config]
  (doseq [ed (distinct (remove nil? [(:editor cs)
                                     (some-> cs :current-editor-atom deref)]))]
    (when (protocols/satisfies-protocol? protocols/IEditorComponent ed)
      (protocols/editor-set-padding-x! ed (cfg/get-editor-padding-x config))
      (protocols/editor-set-autocomplete-max-visible!
       ed (cfg/get-autocomplete-max-visible config)))))

(defn apply-config-local!
  "Re-apply the hub config's local display settings to this TUI after a
   `:session-state-changed {:field :config}` record: thinking/tool display
   modes, expandable section state, image settings and terminal toggles."
  [cs config]
  (let [chat-history (:chat-history cs)
        mode (cfg/get-tool-display-mode config)]
    (when chat-history
      (chat-history/chat-history-set-thinking-mode!
       chat-history (cfg/get-thinking-mode config))
      (chat-history/chat-history-set-tool-display-mode! chat-history mode)
      (chat-history/chat-history-set-output-pad!
       chat-history (cfg/get-output-pad config)))
    (when-let [ftr (:footer-comp cs)]
      (let [run-opts (or (when-let [engine (:engine cs)]
                           (runtime/run-options engine))
                         {})]
        (footer/footer-set-auto-compact!
         ftr (get run-opts :auto-compact (get config :auto-compact true)))))
    (apply-editor-config! cs config)
    (when-let [hdr (:header-comp cs)]
      (expandable-text/expandable-text-set-expanded! hdr (= :expanded mode)))
    (when-let [lr (:loaded-resources-comp cs)]
      (loaded-resources/loaded-resources-set-expanded! lr (= :expanded mode)))
    (reset! subs/image-settings-atom
            {:show-images (cfg/get-show-images config)
             :image-width-cells (cfg/get-image-width-cells config)})
    (when-let [tui (:tui cs)]
      (when (:clear-on-shrink? tui)
        (tui/tui-set-clear-on-shrink! tui
                                      (cfg/get-clear-on-shrink-snapshot config)))
      (when (:show-hardware-cursor? tui)
        (tui/tui-set-show-hardware-cursor! tui
                                           (cfg/get-show-hardware-cursor config))))
    nil))

(defn apply-reload-local!
  "Re-apply CONFIG to this TUI's local view state after a hub reload:
   keybindings, themes, display settings, loaded resources and footer."
  [cs config]
  (let [engine (:engine cs)]
    (app-kb/reload-agent-keybindings!)
    (th/load-theme-paths! (packages/resolve-theme-paths))
    (theme-ctrl/set-config! (:theme-controller cs) config)
    (apply-config-local! cs config)
    (when (:loaded-resources-comp cs)
      (loaded-resources/loaded-resources-set-sections!
       (:loaded-resources-comp cs)
       (resources/build-loaded-resource-sections engine)))
    (runtime/set-block-images! engine (cfg/get-block-images config))
    (state/update-footer! cs)))

(defn handle-reload
  "Reload the hub's settings, extensions, resources and models.edn through the
   protocol reload command, refresh this session's world/prompt, and re-apply
   the front end's local keybindings, themes and display settings (pi:
   interactive-mode handleReloadCommand). Refuses while the agent is running."
  [cs _]
  (let [{:keys [chat-history]} cs
        engine (:engine cs)]
    (if (state/turn-running? cs)
      (chat-history/chat-history-add-message!
       chat-history
       {:role :info :label "Reload"
        :content "Wait for the current response to finish before reloading."})
      (try
        (let [result (runtime/reload! engine)
              config (or (:config result) (runtime/config engine))
              ext-results (:extensions result)]
          (apply-reload-local! cs config)
          (chat-history/chat-history-add-message!
           chat-history
           {:role :info :label "Reload"
            :content (str "Reloaded keybindings, extensions, skills, prompts, themes, context files, and models.edn."
                          (when-let [err (:model-config-error result)]
                            (str " [models.edn: " err "]"))
                          (when-let [warnings (seq (:model-config-warnings result))]
                            (str " [models.edn warnings: "
                                 (str/join "; " warnings) "]"))
                          (when-let [failures (seq (filter :error ext-results))]
                            (str "\n\nFailed to load extension"
                                 (when (< 1 (count failures)) "s")
                                 ":\n"
                                 (str/join "\n"
                                           (map (fn [{:keys [extension path error]}]
                                                  (str "- " (or extension path) ": " error))
                                                failures))))
                          (when-let [skipped (seq (filter :skipped ext-results))]
                            (str "\n\nSkipped extension"
                                 (when (< 1 (count skipped)) "s")
                                 " (declared loaders this host does not offer):\n"
                                 (str/join "\n"
                                           (map (fn [{:keys [extension declared-loaders available-loaders]}]
                                                  (str "- " extension " supports " (pr-str declared-loaders)
                                                       ", " (pr-str available-loaders) " available"))
                                                skipped)))))}))
        (catch Exception e
          (debug/log "reload failed: " e)
          (chat-history/chat-history-add-message!
           chat-history
           {:role :info :label "Reload"
            :content (str "Reload failed: "
                          (or (ex-message e)
                              (.getName (class e))))}))))))
