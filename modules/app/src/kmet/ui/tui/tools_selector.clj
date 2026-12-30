(ns kmet.ui.tui.tools-selector
  "The builtin `/tools` session selector.

   pi's tools example extension was a settings editor: it toggled the
   persistent tool lists and wrote them on Ctrl+S. kmet's builtin replaces it
   with the session-only selector: every row is a live model-facing tool, a
   toggle updates `set-active-tools!`, and nothing here writes settings. The
   rows start from the current effective selection; persistent selection
   belongs to `kmet.app.resources`."
  (:require [kmet.ui.client :as runtime]
            [kmet.hikap.core :as engine]
            [kmet.tui.theme :as th]
            [kmet.tui.hikap :as h]
            [kmet.ui.tui.dock :as dock]
            [kmet.ui.tui.panel-dialog :as panel-dialog]))

(defn- tool-rows
  "SettingsList rows for TOOLS, marking each name in ENABLED. The table is
   the model-facing one: a sandbox-only contribution is not a selectable
   row."
  [tools enabled]
  (mapv (fn [{:keys [name description]}]
          {:id name
           :label name
           :value (if (contains? enabled name) "enabled" "disabled")
           :values ["enabled" "disabled"]
           :description description})
        (sort-by :name tools)))

(defn- apply-toggle!
  "Switch NAME to VALUE in ENABLED-ATOM and apply the resulting set as this
   session's tool selection. Session-only: no settings or resources write."
  [engine enabled-atom name value]
  (let [enabled (swap! enabled-atom (if (= "enabled" value) conj disj) name)]
    (runtime/set-active-tools! engine (vec (sort enabled)))
    nil))

(defn- build-frame
  [engine table enabled-atom on-escape]
  (let [sl-ref (engine/ref)
        frame (h/compile-tree
               [:container {}
                [:text {:padding-x 1 :padding-y 0
                        :text (str (th/bold "Tools") "  "
                                   (th/dim "session selection · Enter/Space toggle · Esc close"))}]
                [:dynamic-border {:color-fn #(th/fg (th/get-current-theme) :accent %)}]
                [:settings-list {:ref sl-ref
                                 :items (tool-rows (vals table) @enabled-atom)
                                 :enable-search true
                                 :max-visible (min (+ (count table) 2) 15)
                                 ;; a model-facing tool description can run to
                                 ;; paragraphs; three lines keep the dialog
                                 ;; inside the terminal
                                 :max-description-lines 3
                                 :on-change (fn [name value]
                                              (apply-toggle! engine enabled-atom name value))
                                 :on-escape on-escape}]
                [:dynamic-border {:color-fn #(th/fg (th/get-current-theme) :accent %)}]])]
    [frame @sl-ref]))

(defn make-tools-dialog
  "Build the /tools interaction dialog over the old live toggle list.
   Mutations go through the hub client; closing answers cancelled."
  [cs answer!]
  (let [engine (:engine cs)
        {:keys [table enabled]} (runtime/tools-view engine)
        enabled-atom (atom enabled)
        [frame settings] (build-frame engine table enabled-atom
                                      #(answer! {:cancelled true :value nil}))]
    (panel-dialog/map->PanelDialog
     {:root frame :focus-target settings
      :focused?-atom (atom false)})))

(defn show-tools-selector
  "Open the builtin `/tools` selector over the engine's live tool table.
   Toggling takes effect immediately for this session; Esc closes without
   touching the resources selection."
  [cs]
  (let [engine (:engine cs)
        {:keys [table enabled]} (runtime/tools-view engine)
        enabled-atom (atom enabled)
        frame-atom (atom nil)
        close! (fn [] (dock/close-atom! cs frame-atom))
        [frame settings] (build-frame engine table enabled-atom close!)]
    (dock/show-panel! cs frame-atom frame {:focus-target settings})))
