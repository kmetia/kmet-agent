(ns kmet.ui.tui.test-settings-selector
  (:require [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]]
            [kmet.ui.tui.chat-history :as chat-history]
            [kmet.ui.tui.dock :as dock]
            [kmet.ui.tui.theme-controller :as theme-ctrl]
            [kmet.ui.tui.settings-selector :as ss]
            [kmet.ui.tui.subs :as subs]
            [kmet.app.config :as cfg]
            [kmet.tui.terminal-image :as timg]
            [kmet.tui.components.editor :as editor]
            [kmet.tui.components.settings-list :as settings-list]
            [kmet.tui.core :as core]
            [kmet.tui.theme :as th]
            [kmet.app.session.runtime :as runtime]
            [kmet.ui.client :as ui-client]
            [kmet.ui.tui.interactive.test-handle-support :as hs]))

;; The settings panel reads a handle's run options; the fixture installs the
;; composition whose handle `settings-cs` builds on.
(t/use-fixtures :each hs/with-boot)

(defn- with-image-env
  "Run F with the shared image settings and terminal capabilities bound
   (both are process-global); restore afterwards."
  [settings caps f]
  (let [prev-settings @subs/image-settings-atom
        prev-caps (timg/get-capabilities)]
    (try
      (reset! subs/image-settings-atom settings)
      (timg/set-capabilities! caps)
      (f)
      (finally
        (reset! subs/image-settings-atom prev-settings)
        (timg/set-capabilities! prev-caps)))))

(deftest image-rows-gated-on-terminal-support
  (testing "no image rows on a terminal without image support (pi: supportsImages)"
    (with-image-env
      {:show-images true :image-width-cells 60}
      {:images nil :true-color true :hyperlinks true}
      (fn []
        (is (nil? (#'ss/image-rows))))))
  (testing "rows appear when the terminal supports images"
    (with-image-env
      {:show-images true :image-width-cells 60}
      {:images :kitty :true-color true :hyperlinks true}
      (fn []
        (is (= 2 (count (#'ss/image-rows))))))))

(deftest image-rows-reflect-live-settings
  (testing "the rows carry the live settings values and pi's width choices"
    (with-image-env
      {:show-images false :image-width-cells 80}
      {:images :kitty :true-color true :hyperlinks true}
      (fn []
        (is (= [{:id :show-images
                 :label "Show images"
                 :description "Render images inline in terminal"
                 :value "false"
                 :values ["true" "false"]}
                {:id :image-width-cells
                 :label "Image width"
                 :description "Preferred inline image width in terminal cells"
                 :value "80"
                 :values ["60" "80" "120"]}]
               (#'ss/image-rows)))))))

;; ─── The panel itself (show-settings) ──────────────────────────────────────

(defn- settings-cs
  "The panel's CoreState over a real handle: the panel reads the agent state's
   run options, :chat-history, :dock-stack and :current-editor-atom through the
   runtime engine, so the options are seeded where the rows read them and the
   model is one the catalog does not have (the panel's raw-id row); :tui stays
   nil (the panel guards the rows that need one)."
  []
  (assoc (hs/core-state (hs/new-handle)
                        {:tui nil
                         :chat-history (chat-history/make-chat-history)
                         :current-editor-atom (atom (editor/make-editor))
                         :provider :anthropic
                         :model "does-not-exist"
                         :thinking :off
                         :cfg {:auto-compact true
                               :block-images false
                               :eval-only false
                               :steering-mode :one-at-a-time
                               :follow-up-mode :one-at-a-time
                               :loop-guard-enabled false
                               :loop-guard-threshold 3
                               :thinking-loop-guard-enabled false
                               :max-retries 0
                               :base-delay-ms 1000}})
         :dock-stack (atom [])))

(defn- plain [comp width]
  (mapv #(str/replace % #"\u001b\[[0-9;]*[a-zA-Z]" "") (core/render comp width)))

(deftest settings-panel-mounts-the-framed-list
  (testing "show-settings docks the frame and hands focus to the settings list
            (pi: showSelector) — the list is what input goes to"
    (let [cs (settings-cs)
          focused (atom nil)
          renders (atom 0)]
      (with-redefs [core/tui-set-focus (fn [_ c] (reset! focused c))
                    core/tui-request-render (fn [_] (swap! renders inc))]
        (ss/show-settings cs)
        (let [frame (dock/top-component @(:dock-stack cs))
              sl @focused]
          (is (some? frame) "the frame is docked")
          (is (and (some? (:items-atom sl)) (some? (:max-visible sl)))
              "the settings list took focus")
          (is (pos? @renders))
          (is (some #(str/includes? % "Auto-compact") (plain frame 100)))
          (testing "typing filters the rows, clearing them brings them back"
            (doseq [c "block"] (core/handle-input sl (str c)))
            (let [filtered (plain frame 100)]
              (is (not-any? #(str/includes? % "Auto-compact") filtered))
              (is (some #(str/includes? % "Block images") filtered)))
            (doseq [_ (range 5)] (core/handle-input sl "\u007f"))
            (is (some #(str/includes? % "Auto-compact") (plain frame 100))))
          (testing "escape unwinds the panel: dock restored, frame disposed"
            ;; observed at the dock's plain-fn entry point, not the protocol
            ;; method: the JVM inlines protocol dispatch, so with-redefs on
            ;; kmet.tui.protocols/dispose never sees the call there
            (let [disposed (atom nil)
                  orig dock/dispose!]
              (with-redefs [dock/dispose! (fn [cs c]
                                            (when (identical? frame c)
                                              (reset! disposed c))
                                            (orig cs c))]
                (core/handle-input sl "\u001b"))
              (is (empty? @(:dock-stack cs)) "the editor is restored")
              (is (identical? frame @disposed) "the frame's tree is disposed"))))))))

;; ─── New rows (terminal progress / clear-on-shrink / skill commands) ────────

(deftest settings-panel-new-rows-without-tui
  (testing "terminal-progress and skill-commands render without a live tui"
    (let [cs (settings-cs)
          focused (atom nil)]
      (with-redefs [core/tui-set-focus (fn [_ c] (reset! focused c))
                    core/tui-request-render (fn [_] nil)]
        (ss/show-settings cs)
        (let [ids (mapv :id @(:items-atom @focused))]
          (is (some #{:skill-commands} ids))
          (is (some #{:terminal-progress} ids))
          (is (not-any? #{:clear-on-shrink} ids)
              "clear-on-shrink needs the live tui"))))))

(deftest settings-panel-clear-on-shrink-toggles-the-live-tui
  (let [cs (assoc (settings-cs)
                  :tui {:clear-on-shrink? (atom false)
                        :show-hardware-cursor? (atom false)})
        saved (atom [])
        focused (atom nil)]
    (with-redefs [core/tui-set-focus (fn [_ c] (reset! focused c))
                  core/tui-request-render (fn [_] nil)
                  cfg/save-setting! (fn [path value] (swap! saved conj [path value]))]
      (ss/show-settings cs)
      (let [frame (dock/top-component @(:dock-stack cs))
            sl @focused
            row-idx (first (keep-indexed (fn [i item]
                                           (when (= :clear-on-shrink (:id item)) i))
                                         @(:items-atom sl)))]
        (is (some? row-idx) "the row is present with a live tui")
        (reset! (:selected-idx-atom sl) row-idx)
        (is (some #(str/includes? % "Clear on shrink") (plain frame 100))
            "the row renders once selected")
        (core/handle-input sl "\r")
        (is (true? @(:clear-on-shrink? (:tui cs)))
            "the live tui flag flips (pi: setClearOnShrink)")
        (is (= [[[:terminal :clear-on-shrink] true]] @saved)
            "and the setting persists")))))

(deftest settings-panel-shows-default-http-timeouts
  (let [cs (settings-cs)
        focused (atom nil)
        defaults {:http-idle-timeout-ms 120000 :http-total-timeout-ms 0}]
    (with-redefs [core/tui-set-focus (fn [_ c] (reset! focused c))
                  core/tui-request-render (fn [_] nil)
                  cfg/get-setting-live (fn
                                         ([_ key] (get defaults key))
                                         ([_ key default] (get defaults key default)))]
      (ss/show-settings cs)
      (let [items @(:items-atom @focused)
            idle (some #(when (= :http-idle-timeout (:id %)) %) items)
            total (some #(when (= :http-total-timeout (:id %)) %) items)]
        (is (= "2 min" (:value idle)))
        (is (= "disabled" (:value total)))))))

(deftest settings-panel-total-timeout-can-be-disabled
  (let [cs (settings-cs)
        focused (atom nil)
        saved (atom [])]
    (with-redefs [core/tui-set-focus (fn [_ c] (reset! focused c))
                  core/tui-request-render (fn [_] nil)
                  cfg/get-setting-live (fn
                                         ([_ key] (get {} key))
                                         ([_ key default]
                                          (if (= key :http-total-timeout-ms)
                                            nil
                                            default)))
                  cfg/save-setting! (fn [path value] (swap! saved conj [path value]))]
      (ss/show-settings cs)
      (let [sl @focused
            row (settings-list/settings-list-get-item sl :http-total-timeout)]
        (is (= "use idle" (:value row)))
        (is (some #{"disabled"} (:values row)))
        (settings-list/settings-list-select-item! sl :http-total-timeout)
        (dotimes [_ 5] (core/handle-input sl "\r"))
        (is (= "disabled"
               (:value (settings-list/settings-list-get-item sl :http-total-timeout))))
        (is (= 0 (:http-total-timeout-ms @(:cfg (runtime/agent-state (:engine cs))))))
        (is (= [[:http-total-timeout-ms] 0] (last @saved))
            "the disabled choice persists as zero")))))

(deftest settings-panel-eval-only-applies-live-and-persists
  (let [cs (settings-cs)
        focused (atom nil)
        saved (atom [])]
    (with-redefs [core/tui-set-focus (fn [_ c] (reset! focused c))
                  core/tui-request-render (fn [_] nil)
                  cfg/save-setting! (fn [path value] (swap! saved conj [path value]))]
      (ss/show-settings cs)
      (let [sl @focused
            row (settings-list/settings-list-get-item sl :eval-only)]
        (is (= "false" (:value row)) "the default is off")
        (settings-list/settings-list-select-item! sl :eval-only)
        (core/handle-input sl "\r")
        (is (true? (:eval-only (runtime/run-options (:engine cs))))
            "the live run selects only eval")
        (is (= [[:eval-only] true] (last @saved))
            "and the setting persists")))))

(deftest settings-panel-theme-row-opens-a-submenu
  (let [cs (assoc (settings-cs)
                  :theme-controller {:config-atom (atom {:theme "dark"})
                                     :terminal-theme-atom (atom :dark)})
        focused (atom nil)]
    (with-redefs [core/tui-set-focus (fn [_ c] (reset! focused c))
                  core/tui-request-render (fn [_] nil)]
      (ss/show-settings cs)
      (let [sl @focused
            row (some #(when (= :theme (:id %)) %) @(:items-atom sl))]
        (is (some? row) "the theme row is present")
        (is (= "dark" (:value row)) "it shows the theme setting")
        (is (fn? (:submenu row)) "it carries a :submenu factory (pi: submenu)")
        (is (nil? (:values row)) "it no longer cycles a flat values list")
        (is (some? ((:submenu row) (:value row) (fn [& _])))
            "the factory builds the theme submenu")))))

(deftest settings-panel-theme-submenu-commits-through-the-row
  (testing "opening the theme row's submenu, picking a theme and Enter
            commits through the settings list's :on-change"
    (let [cs (assoc (settings-cs)
                    :theme-controller {:config-atom (atom {:theme "dark"})
                                       :terminal-theme-atom (atom :dark)})
          focused (atom nil)
          saved (atom [])
          previews (atom [])]
      (with-redefs [core/tui-set-focus (fn [_ c] (reset! focused c))
                    core/tui-request-render (fn [_] nil)
                    ;; other suites register custom themes globally — pin the
                    ;; available set so the row order is deterministic
                    th/get-all-themes (constantly {"dark" :dark "light" :light})
                    theme-ctrl/preview (fn [_ v] (swap! previews conj v))
                    theme-ctrl/set-theme-setting! (fn [_ _] {:success true})
                    cfg/save-setting! (fn [path value] (swap! saved conj [path value]))]
        (ss/show-settings cs)
        (let [frame (dock/top-component @(:dock-stack cs))
              sl @focused]
          (settings-list/settings-list-select-item! sl :theme)
          (core/handle-input sl "\r")  ;; open the theme submenu
          (is (some #(str/includes? % "Automatic") (plain frame 100))
              "the single-mode menu renders in place of the rows")
          (core/handle-input sl "\u001b[B")  ;; dark → light
          (is (= ["light"] @previews) "the highlight previews the theme")
          (core/handle-input sl "\r")        ;; commit and close
          (is (= [[[:theme] "light"]] @saved) "the theme persists through the row")
          (is (some #(str/includes? % "Theme") (plain frame 100))
              "the main list is back"))))))

(deftest settings-frame-borders-follow-a-theme-switch
  (testing "the frame is compiled once but its border color-fn reads the live
            theme (tui.md §9): a switch while the panel is open restyles it"
    (let [orig-name (th/get-current-theme-name)
          orig-theme (th/get-current-theme)]
      (try
        (th/init-theme! "dark")
        (let [cs (settings-cs)]
          (with-redefs [core/tui-set-focus (fn [_ _] nil)
                        core/tui-request-render (fn [_] nil)]
            (ss/show-settings cs)
            (let [frame (dock/top-component @(:dock-stack cs))
                  dark-border (first (core/render frame 40))]
              (is (str/includes? dark-border
                                 (th/get-fg-ansi (th/get-theme "dark") :accent))
                  "the dark theme's accent paints the top border")
              (th/init-theme! "light")
              (let [light-border (first (core/render frame 40))]
                (is (not= dark-border light-border) "the border followed the switch")
                (is (str/includes? light-border
                                   (th/get-fg-ansi (th/get-theme "light") :accent)))
                (is (not (str/includes? light-border
                                        (th/get-fg-ansi (th/get-theme "dark") :accent)))
                    "no construction-time accent survives")))))
        (finally
          (th/set-theme-instance! orig-theme)
          (th/init-theme! orig-name))))))

;; ─── The row table (row-handlers / apply-row-change!) ─────────────────────

(deftest apply-row-change-dispatches-and-rejects-unknown-rows
  (testing "a known row runs its handler with the chosen value"
    (let [calls (atom [])
          handlers {:auto-compact (fn [v] (swap! calls conj v) :saved)}]
      (is (= :saved ((var ss/apply-row-change!) handlers :auto-compact true)))
      (is (= [true] @calls))))
  (testing "an unknown row id fails loudly, like the case it replaced"
    (is (thrown? IllegalArgumentException
                 ((var ss/apply-row-change!) {} :no-such-row "x")))))

(deftest row-handlers-cover-every-panel-row
  (testing "every row the panel renders has a handler — a missing one would
            silently drop the change instead of failing"
    (let [cs (settings-cs)
          focused (atom nil)]
      (with-redefs [core/tui-set-focus (fn [_ c] (reset! focused c))
                    core/tui-request-render (fn [_] nil)]
        (ss/show-settings cs)
        (let [item-ids (set (map :id @(:items-atom @focused)))
              handlers ((var ss/row-handlers)
                        ;; closures only: nothing runs while the table is built
                        {:cs cs
                         :engine (:engine cs)
                         :retry-atom (atom {})
                         :save-retry! (fn [& _])
                         :lg-atom (atom {})
                         :save-lg! (fn [& _])})]
          (is (seq item-ids))
          (is (every? (set (keys handlers)) item-ids))
          (testing "the rows this environment hides still have handlers"
            (is (every? (set (keys handlers))
                        [:theme :show-hardware-cursor :clear-on-shrink
                         :show-images :image-width-cells]))))))))

(deftest compactor-row-selects-the-builtin-strategy
  (testing "the panel exposes :compactor and the change applies live + persists"
    (let [cs (settings-cs)
          focused (atom nil)
          applied (atom nil)
          saved (atom nil)]
      (with-redefs [core/tui-set-focus (fn [_ c] (reset! focused c))
                    core/tui-request-render (fn [_] nil)
                    ui-client/set-compactor! (fn [_ c] (reset! applied c))
                    cfg/save-setting! (fn [path value] (reset! saved [path value]))]
        (ss/show-settings cs)
        (let [sl @focused
              row (settings-list/settings-list-get-item sl :compactor)
              handlers ((var ss/row-handlers) {:cs cs
                                               :engine (:engine cs)})]
          (is (some? row) "the compactor row is present")
          (is (= "llm" (:value row)))
          (is (= ["llm" "vcc"] (:values row)))
          ((get handlers :compactor) "vcc")
          (is (= :vcc @applied))
          (is (= [[:compactor] :vcc] @saved)))))))
