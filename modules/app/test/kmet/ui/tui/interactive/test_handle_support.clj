(ns kmet.ui.tui.interactive.test-handle-support
  "A booted `:tui` composition and a live handle over it, for the tests that
   must prove the mode over the real registry and not a stand-in engine.

   `with-boot` is the per-test fixture: one composition per test, torn down
   with the session tree it wrote (a boot owns its directory, so two boots in
   one test do not delete each other's sessions) and the process-wide extension
   slot a composition left installed would leak into the next test.

   Boot publishes the composition's registry as the process command registry
   (its disposer restores the previous one), so a test registers its builtins
   *after* the boot; a registration made before it lands in the handle the boot
   replaces and `find-command` will not see it."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [kmet.ai.models :as models]
            [kmet.app.config :as cfg]
            [kmet.app.libs.edit-diff :as edit-diff]
            [kmet.app.events :as events]
            [kmet.net.http :as http]
            [kmet.app.libs.path :as path]
            [kmet.app.protocol :as protocol]
            [kmet.app.session.core :as session]
            [kmet.app.session.export :as session-export]
            [kmet.app.session.listing :as listing]
            [kmet.app.session.resume :as session-resume]
            [kmet.app.session.runtime :as runtime]
            [kmet.app.session.submission :as submission]
            [kmet.app.session.tree :as session-tree]
            [kmet.app.session.views :as views]
            [kmet.app.wire :as wire]
            [kmet.app.core :as core]
            [kmet.app.runtime :as runtime-app]
            [kmet.srce.core :as srce]
            [kmet.tui.components.container :as container]
            [kmet.tui.components.editor :as editor]
            [kmet.ui.tui.chat-history :as chat-history]
            [kmet.ui.tui.footer :as footer]
            [kmet.ui.tui.footer-data-provider :as fdp]
            [kmet.ui.tui.interactive :as inter]
            [kmet.ui.tui.pending-messages :as pending-messages]
            [kmet.ui.tui.status-indicator :as status-indicator]
            [kmet.test-tmp :as test-tmp]))

(def ^:private booted
  "The composition the `with-boot` fixture installed; nil outside it."
  (atom nil))

(defn- start!
  "A fresh booted `:tui` composition — the real rows, so the handle
   `build-layout` would create is the one a front end reads — with its own
   session directory, so a test that boots twice does not have the first
   boot's sessions deleted with the second's."
  []
  (let [dir (test-tmp/temp-dir! "test-handle-")]
    (fs/create-dirs dir)
    (assoc (runtime-app/boot (core/compose-config {:profile :tui}) {})
           ::sessions-dir dir)))

(defn- stop!
  "Tear BOOT down and remove the sessions it wrote."
  [boot]
  (runtime-app/shutdown! boot)
  (fs/delete-tree (::sessions-dir boot) {:missing-ok true}))

(defn with-boot
  "The fixture a whole namespace uses: one composition per test, torn down by
   the fixture so a test cannot forget it."
  [f]
  (let [boot (start!)]
    (reset! booted boot)
    (try
      (f)
      (finally
        ;; the slot is cleared even when teardown throws, so the next test's
        ;; `current` never answers a dead composition
        (try
          (stop! boot)
          (finally
            (reset! booted nil)))))))

(defn current
  "The composition `with-boot` installed for the running test."
  []
  @booted)

(defn create-handle!
  "The agent the TUI's layout creates: through the composition's registry, with
   the run config a TUI run hands its factory (and the session the run
   resolved, created here when OPTS names none).

   OPTS: `:session`, `:cwd` (the runtime cwd the run starts at), `:config` — a
   map merged over the run config, the way a test names settings — and any
   further keys merged into it, so a test names one setting without rebuilding
   the map."
  ([boot] (create-handle! boot {}))
  ([{:keys [ctx] :as boot} {:keys [session config cwd] :as opts}]
   (let [dir (or (::sessions-dir boot)
                 (throw (ex-info "create-handle! takes a boot from start!"
                                 {:type ::not-a-boot})))
         agents (srce/get ctx :agents)
         sess (or session (session/create-session dir))
         handle ((:create! agents)
                 ctx
                 {:session sess
                  :config (merge {:provider :opencode-go
                                  :model "claude-haiku-5-5"
                                  :session-dir dir}
                                 config
                                 (dissoc opts :session :config :cwd))})]
     (when (some? cwd)
       (reset! (:cwd handle) cwd))
     {:ctx ctx
      :agents agents
      :handle handle})))

(defn handle-with
  "A handle created through the installed composition's registry with OPTS
   (`create-handle!`) — the way a run creates one, without the boot map's ctx
   and agents."
  [opts]
  (:handle (create-handle! (current) opts)))

(defn new-handle
  "A handle over the composition `with-boot` installed — the fixture's, so a
   test that needs a CoreState does not boot a second composition."
  []
  (handle-with {}))

(defn events-ctx
  "The ctx a test's event listeners register on: the handle's agent ctx, which
   is what the runtime emits at. The one table resolves a listener from the
   emitting ctx upward, so registering here hears exactly this session."
  [handle]
  (:ctx (runtime/agent-state handle)))

(defn- ok [type data]
  {:type :response :command type :success true :data data})

(defn- value [type v]
  (ok type {:value v}))

(defn- handle-state [handle]
  (let [sess (runtime/session handle)]
    (views/state (when (and sess (:entries sess) (:leaf-id sess))
                   (views/session-info sess))
                 handle 1
                 (when-let [f (:status handle)] (f))
                 {})))

(defn- session-view [handle since]
  (let [sess (runtime/session handle)]
    (if (and sess (:entries sess) (:leaf-id sess))
      (views/session-view sess since)
      {:session nil :header nil :entries [] :leaf-id nil :count 0})))

(defn- handle-command
  "Serve one client command over a real handle for UI tests that drive the
   handle directly. The production in-process client serves the same shapes
   through the session registry."
  [handle signals {:keys [type] :as command}]
  (case type
    :get-state (ok type (handle-state handle))
    :get-live-state (ok type (views/live-state handle))
    :get-session (ok type (session-view handle (:since command 0)))
    :get-entries (ok type {:entries (vec (or (some-> (runtime/session handle)
                                                     :entries deref)
                                             []))})
    :get-tree (ok type {:tree (views/tree-view (runtime/session handle))})
    :get-active-tools (ok type (views/active-tools-view handle))
    :get-tools (ok type (views/tools-view handle))
    :get-resources (ok type (views/resources-view handle))
    :get-models (let [resolved (keep (fn [id]
                                       (when (string? id)
                                         (when-let [slash (str/index-of id "/")]
                                           (some-> (models/get-model
                                                    (keyword (subs id 0 slash))
                                                    (subs id (inc slash)))
                                                   (into {})))))
                                     (:ids command))]
                  (ok type {:available (mapv #(into {} %) (models/get-available))
                            :resolved (vec resolved)}))
    :save-setting (do (cfg/save-setting! (:path command) (:value command))
                      (when (= [:http-transport] (:path command))
                        (http/set-transport!
                         (cfg/get-http-transport {:http-transport (:value command)})))
                      (ok type {:path (:path command) :value true}))
    :edit-preview (let [raw (:path command)
                        cwd (or (:cwd command) (str (fs/cwd)))
                        resolved (if (fs/absolute? raw)
                                   (str (fs/absolutize raw))
                                   (str (fs/normalize (fs/path cwd raw))))]
                    (ok type (edit-diff/preview-edit raw resolved (:edits command))))
    :share-session (ok type {:status :not-installed})
    :get-ui-state (ok type {:snapshot nil})
    :get-system-prompt (ok type {:system-prompt (runtime/system-prompt handle)})
    :get-system-prompt-options
    (ok type (views/system-prompt-options handle
                                          (runtime/session-world handle)
                                          (runtime/config handle)))
    :set-entry-label (value type (session-tree/set-label!
                                  (runtime/session handle)
                                  (:entry-id command) (:label command)))
    :set-resource (ok type {:changed [(:kind command)]})
    :set-active-tools (value type (runtime/set-active-tools! handle (:names command)))
    :add-context-message (value type (runtime/add-context-message! handle (:message command)))
    :add-bash-result (value type (runtime/add-bash-result!
                                  handle (:shell-command command) (:result command)
                                  (:exclude-from-context command)))
    :apply-run-tools (value type (runtime/apply-run-tools! handle (:entries command)))
    :refresh-resources (value type ((:refresh-resources! handle) (:kinds command)))
    :refresh-loop-stages (value type ((:refresh-loop-stages! handle)))
    :clear-queues (value type (runtime/clear-queues! handle))
    :abort (let [idle? (not (runtime/turn-running? handle))]
             ((:cancel! handle) nil)
             (ok type {:idle idle?}))
    :abort-compaction (value type ((:abort-compaction! handle)))
    :clear-compaction-queue (value type ((:clear-compaction-queue! handle)))
    :queue-compaction-message (value type ((:queue-compaction-message! handle)
                                           (:message command) (:mode command)))
    :compact (value type ((:request-compaction! handle)
                          (:custom-instructions command)
                          (select-keys command [:keep-user-turns])))
    :continue (ok type {:disposition ((:send! handle) nil {:target :next-turn})})
    :send (ok type {:disposition ((:send! handle) (:message command)
                                                  (select-keys command [:target]))})
    :prompt (ok type {:disposition
                      ((:submit! handle) (:message command)
                                         (cond-> {:expand? (:expand? command)}
                                           (:images command) (assoc :images (:images command))))})
    :set-config (value type ((:set-config! handle) (:config command)))
    :set-run-options (value type ((:set-run-options! handle) (:options command)))
    :set-scoped-models (value type ((:set-scoped-models! handle) (:models command)))
    :set-auto-compact (value type ((:set-auto-compaction! handle) (:enabled command)))
    :set-steering-mode (value type ((:set-steering-mode! handle) (:mode command)))
    :set-follow-up-mode (value type ((:set-follow-up-mode! handle) (:mode command)))
    :set-block-images (value type ((:set-block-images! handle) (:blocked? command)))
    :set-http-idle-timeout (value type ((:set-http-idle-timeout-ms! handle) (:ms command)))
    :set-http-total-timeout (value type ((:set-http-total-timeout-ms! handle) (:ms command)))
    :set-session-name (value type ((:set-session-name! handle) (:name command)))
    :set-thinking-level (value type ((:set-thinking-level! handle) (:level command)))
    :cycle-thinking-level (value type ((:cycle-thinking-level! handle)))
    :cycle-model (value type ((:cycle-model! handle) (:direction command)))
    :set-model (value type ((:set-model-by-id! handle)
                            (:provider command) (:model-id command)))
    :switch-model (value type ((:switch-model-by-id! handle)
                               (:provider command) (:model-id command)
                               (:thinking-level command)))
    :rebuild-system-prompt (value type ((:rebuild-system-prompt! handle)
                                        (dissoc command :type)))
    :emit-event (value type (events/emit! (runtime/agent-ctx handle) (:event command)))
    :execute-extension-command
    (do
      (submission/execute-hub-command!
       (:message command)
       {:runtime handle
        :ui {}
        :frontend (:frontend command)})
      (value type nil))
    :extension-command?
    (ok type {:extension-command?
              (submission/hub-command? (:message command)
                                       (:frontend command))})
    :read-session-header
    (let [header (listing/read-session-header (:path command))]
      (ok type {:header header :missing-cwd (views/missing-cwd header)}))
    :resume-command
    (let [sess (runtime/session handle)
          config (runtime/config handle)
          argv (session-resume/resume-args sess config)]
      (ok type {:resume (when argv
                          {:session-id (:id sess)
                           :session-file (:file sess)
                           :session-dir (cfg/get-session-dir config)
                           :argv argv
                           :cwd (str (fs/absolutize
                                      (or (get-in sess [:header :cwd])
                                          (str (fs/cwd)))))})
                :value (when (:tty? command)
                         (session-resume/format-resume-command
                          sess config true))}))
    :export-session
    (let [path (if (= :ednl (:format command))
                 (session-export/export-to-ednl!
                  (runtime/session handle) (:path command))
                 ((:export-html! handle) (select-keys command [:path])))]
      (ok type {:path path}))
    :new-session
    (let [base (str (fs/cwd))
          cwd (if (some? (:cwd command))
                (path/resolve-folder base (:cwd command))
                base)
          opts (assoc (select-keys command [:create-opts]) :cwd cwd)]
      (value type ((:new-session! handle) opts)))
    :plan-session-import
    (let [sess (runtime/session handle)
          dest-dir (or (some-> (:file sess) fs/parent str)
                       (runtime/ensure-cwd-session-dir
                        (cfg/get-session-dir (runtime/config handle))
                        (str (fs/cwd))))
          plan (session/plan-session-import (:path command) dest-dir)
          header (:header plan)]
      (ok type {:plan (assoc (dissoc plan :header)
                             :missing-cwd (views/missing-cwd header))}))
    :folder-completions
    (ok type {:items (path/folder-completions (str (fs/cwd))
                                              (:prefix command))})
    :fork-from (value type ((:fork-from! handle) (:path command)))
    :fork (value type ((:fork! handle) (:entry-id command)))
    :clone (value type ((:clone! handle)))
    :switch-session (value type ((:resume-session! handle) (:path command)))
    :import-session (value type ((:import-session! handle) (:path command)))
    :branch-session
    (value type ((:branch-session! handle)
                 (select-keys command [:old-leaf :target-leaf :summary-result
                                       :label :from-extension?])))
    :branch-summary
    (let [signal (atom (boolean (:aborted? command)))]
      (swap! signals assoc (:id command) signal)
      (value type ((:branch-summary! handle)
                   (:entries command) (:custom-instructions command)
                   signal (:replace-instructions? command))))
    :abort-branch-summary
    (do (when-let [signal (get @signals (:request-id command))]
          (reset! signal true))
        (ok type nil))
    (ok type nil)))

(defn direct-conn
  "A minimal protocol connection over HANDLE for UI tests that construct a
   handle without the layout's client attachment. It serves the same command
   shapes through the handle's runtime accessors, so test subjects still use
   the protocol-only client boundary."
  [handle]
  (let [listeners (atom {})
        records (atom [])
        signals (atom {})
        event-dispose (atom nil)
        notify! (fn [record]
                  (doseq [[_ listener] @listeners]
                    (listener record)))
        stop-events! (fn []
                       (when-let [dispose @event-dispose]
                         (dispose)
                         (reset! event-dispose nil)))
        listen-events! (fn []
                         (when (and (nil? @event-dispose)
                                    (seq @listeners)
                                    (runtime/agent-ctx handle))
                           (reset! event-dispose
                                   (events/on-every
                                    (runtime/agent-ctx handle)
                                    (fn [event]
                                      (notify! (wire/wire-event event)))))))]
    {:id "test-direct-client"
     :send! (fn [command] (handle-command handle signals command))
     :request! (fn [_] protocol/no-listener)
     :records (fn [] @records)
     :session (fn [] (:id (runtime/session handle)))
     :subscribe! (fn [id listener]
                   (swap! listeners assoc id listener)
                   (listen-events!)
                   nil)
     :unsubscribe! (fn [id]
                     (swap! listeners dissoc id)
                     (when (empty? @listeners) (stop-events!))
                     nil)
     :ui! (fn [record] (swap! records conj record) nil)
     :remote? false
     :close! (fn [] (stop-events!) (reset! listeners {}) nil)}))

(defn- opt-or
  "OPTS' K, or DEFAULT when the caller did not name it — an explicit nil is
   none (the settings panel's :tui nil is a missing terminal, not a stub)."
  [opts k default]
  (if (contains? opts k) (get opts k) default))

(defn core-state
  "The CoreState pieces /new and the session commands touch, over a real
   handle: a chat history, the editor, the pending containers, a footer bound
   to the run's session, the status layer, and the bash flags they settle.

   OPTS override what it builds (`:tui`, `:chat-history`, `:editor`,
   `:current-editor-atom`, `:bash-running?`, `:status-indicator`,
   `:status-current`, `:status-root`, `:footer-provider`) and seed what the run
   reads: the handle's own atoms (`:config`, `:cwd`, `:turn-running?`), the
   state record's session (`:session`), and the state's atoms (`:messages`,
   `:model`, `:provider`, `:thinking`, `:scoped-models`, `:cfg`, `:compacting?`)
   — the values a test writes directly, written where the run reads them."
  ([handle] (core-state handle nil))
  ([handle opts]
   (let [handle (if (:tui-client handle)
                  handle
                  (assoc handle :tui-client (direct-conn handle)))]
     (doseq [k [:config :cwd :turn-running?]
             :when (contains? opts k)]
       (when-let [a (get handle k)]
         (when (instance? clojure.lang.IAtom a)
           (reset! a (get opts k)))))
   ;; the live session the handle answers is the state record's, the way a
   ;; switch replaces it (the `:session` thunk reads the record)
     (when (and (contains? opts :session) (:agent-state handle))
       (reset! (:agent-state handle)
               (assoc @(:agent-state handle) :session (:session opts))))
     (when-let [state (some-> (:agent-state handle) deref)]
       (doseq [k [:messages :model :provider :thinking :scoped-models :cfg
                  :compacting?]
               :when (contains? opts k)]
         (reset! (get state k) (get opts k))))
   ;; the editor a CoreState holds is the one its :current-editor-atom holds
   ;; (build-layout keeps one object); only a created editor gets a draft
     (let [given-editor (or (:editor opts)
                            (some-> (:current-editor-atom opts) deref))
           ed (or given-editor (editor/make-editor))
           ch (opt-or opts :chat-history
                      (chat-history/make-chat-history :tool-fn (constantly nil)))
           fdp (opt-or opts :footer-provider
                       (fdp/make-footer-data-provider :session (runtime/session handle)))]
       (when-not given-editor
         (editor/editor-set-text! ed "draft"))
       (inter/map->CoreState
        {:tui (opt-or opts :tui {:render-requested? (atom false)})
         :engine handle
         :chat-history ch
         :editor ed
         :current-editor-atom (opt-or opts :current-editor-atom (atom ed))
         :anim-timer (atom nil)
         :bash-running? (opt-or opts :bash-running? (atom false))
         :bash-components (atom {})
         :pending-messages-container (container/make-container)
         :pending-bash-components (atom [])
         :pending-messages-comp (pending-messages/make-pending-messages)
         :status-current (opt-or opts :status-current (atom nil))
         :status-root (:status-root opts)
         :status-indicator (opt-or opts :status-indicator
                                   (status-indicator/make-status-indicator))
         :footer-comp (footer/make-footer :provider fdp)
         :footer-provider fdp})))))
