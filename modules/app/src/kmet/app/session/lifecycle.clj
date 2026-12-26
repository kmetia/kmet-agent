(ns kmet.app.session.lifecycle
  "The session lifecycle on an engine: new, resume, switch, fork, clone and
   branch, with the settle/event sequence around them.

   Below the drivers. `kmet.app.loop.driver`'s handle (production) and the
   bare-engine tests (`kmet.test-utils/test-engine`) run these same fns; what
   a front end does *around* a switch — its UI cleanup, its extension install —
   stays the front end's.

   Extension contexts travel with the engine's session, so there is no
   process-wide extension slot to install on a switch.

   The engine's session slot is an atom for a bootstrapped engine and a thunk
   for a handle (whose live state record is replaced on a switch); the swap
   moves whichever holds it."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [kmet.app.config :as cfg]
   [kmet.app.debug :as debug]
   [kmet.app.events :as events]
   [kmet.app.extensions.core :as extensions]
   [kmet.app.extensions.rows :as extension-rows]
   [kmet.app.invocation :as invocation]
   [kmet.app.libs.path :as path]
   [kmet.app.loop :as agent]
   [kmet.app.packages :as packages]
   [kmet.app.loop.state :as loop-state]
   [kmet.app.session.compaction :as manual]
   [kmet.app.session.core :as session]
   [kmet.app.session.runtime :as runtime]
   [kmet.app.session.world :as world]
   [kmet.app.prompts :as prompts]
   [kmet.app.skills :as skills]
   [kmet.app.tools.shell :as shell]
   [kmet.ai.models :as models]
   [kmet.host.concurrent :as concurrent]
   [kmet.srce.core :as srce]))

(defn- install-prompt!
  "Rebuild AG's system prompt from OPTS, install both, and return the prompt."
  [ag opts]
  (let [prompt (apply (or (:system-prompt-fn ag) skills/build-system-prompt)
                      (mapcat identity opts))]
    (reset! (:system-prompt-opts ag) opts)
    (reset! (:system ag) prompt)
    prompt))

(defn- refresh-prompt-cwd!
  "Point the system prompt's <cwd> section at CWD (the session's runtime cwd)
   for a bare/test engine without a session world."
  [engine cwd]
  (let [ag (runtime/agent-state engine)]
    (install-prompt! ag (assoc @(:system-prompt-opts ag)
                               :cwd cwd
                               :resources (runtime/resources engine)))))

(defn- derive-session-world
  "Derive the session world for CWD from the agent's ctx registry handles."
  [engine cwd config]
  (world/derive-for-ctx (runtime/agent-ctx engine) cwd
                        {:no-context-files? (:no-context-files config)}))

(defn refresh-session-world!
  "Re-derive ENGINE's config and resource world from SESS's cwd and recorded
   creation overrides: update the engine config, shell value, session world
   and system prompt options (custom/append prompt, cwd, project context files
   and enabled skills), then rebuild the prompt. Does nothing for a bare test
   engine without a session world. Returns nil."
  [engine sess]
  (when (:session-world engine)
    (let [cwd (or (session/session-cwd sess)
                  (runtime/cwd engine)
                  (str (fs/cwd)))
          create-opts (merge (or (:create-opts (:header sess)) {})
                             (:run-overrides engine))
          base (world/config-for cwd create-opts)
          overrides (try (invocation/resolve-create-opts create-opts {:warn? false})
                         (catch Throwable _ create-opts))
          config (cfg/apply-cli-overrides base overrides)
          sw (derive-session-world engine cwd config)
          ag (runtime/agent-state engine)]
      (when (:config engine)
        (reset! (:config engine) config))
      (reset! (:session-world engine) sw)
      (when-let [ctx (runtime/agent-ctx engine)]
        (when-let [shell-service (srce/get ctx :shell)]
          (when (instance? clojure.lang.IAtom shell-service)
            (reset! shell-service (shell/value config)))))
      (when ag
        (let [resources (:resources sw)
              enabled (when (:tools? sw)
                        (fn [] ((:enabled-names resources) :tool)))]
          (swap! (:agent-state engine) assoc :enabled-tool-names enabled)
          (let [ag (runtime/agent-state engine)]
            (reset! (:cfg ag)
                    (runtime/config-run-options config (runtime/model-record engine)))
            (loop-state/set-scoped-models! ag (runtime/config-scoped-models config))
            (install-prompt! ag (assoc @(:system-prompt-opts ag)
                                       :cwd cwd
                                       :custom-prompt (cfg/get-custom-prompt config)
                                       :append-prompt (cfg/get-append-system-prompt config)
                                       :context-files (when-not (:no-context-files config)
                                                        (:context-files sw))
                                       :skills (world/enabled-skills sw)
                                       :tools (loop-state/active-tools ag))))))
      nil)))

(defn reload-process!
  "Reload hub process state: mounted extension rows, models.edn, user-scope
   skills/prompt templates and extension resources. Returns the reload summary
   map (extensions results and models.edn diagnostics)."
  []
  (let [ext-results (extension-rows/reload-all!)
        _ (models/load-models-config! (cfg/get-agent-dir))
        _ (skills/clear-skills!)
        _ (prompts/clear-prompt-templates!)
        _ (packages/load-global-resources!)]
    {:extensions ext-results
     :model-config-error (models/get-model-config-error)
     :model-config-warnings (models/get-model-config-warnings)}))

(defn reload-session!
  "Reload process state and re-derive ENGINE's session world and prompt."
  [engine]
  (let [result (reload-process!)]
    (when engine
      (refresh-session-world! engine (runtime/session engine))
      (runtime/refresh-loop-stages! engine))
    (assoc result :config (some-> engine runtime/config))))

(defn pending-fibers
  "Every mounted fiber under CTX that is still `:pending` after a reload, as
   EDN maps `{:name plugin-name :waiting-for [service …]}`. A permanent
   provider removal leaves its dependents here instead of waiting forever: the
   hub reports them as `:restart-required` because composition rows do not
   recompose at runtime. Empty when CTX is not a kernel ctx."
  [ctx]
  (if-not (srce/ctx? ctx)
    []
    (->> (srce/fibers ctx)
         (filter #(= :pending (:state %)))
         (mapv (fn [{:keys [name waiting-for]}]
                 {:name name
                  :waiting-for (vec waiting-for)})))))

(defn apply-session-cwd!
  "Point the runtime at SESS's working directory (pi: createRuntime's cwd +
   footerDataProvider.setCwd — a resumed or imported session brings its
   recorded cwd): the system prompt's cwd line and everything reading the
   runtime cwd (footer pwd, extension ctx.cwd, tool resolution) follow it.
   A recorded cwd that no longer exists keeps the current one — the
   interactive front end has already offered Continue/Fork/Cancel and continues
   there; returns the cwd in effect."
  [engine sess]
  (let [sess-cwd (session/session-cwd sess)
        current (runtime/cwd engine)
        same? (and sess-cwd current
                   (= sess-cwd (str (fs/normalize (str current)))))]
    (cond
      same? current
      sess-cwd (do (reset! (:cwd engine) sess-cwd)
                   (when-not (:session-world engine)
                     (refresh-prompt-cwd! engine sess-cwd))
                   sess-cwd)
      :else current)))

(defn emit-session-start-async!
  "Emit :session-start away from the input path — pi: AgentSession emits
   session_start on every runtime creation (startup, resume, new, fork) and
   extension handlers may block on dialog promises. The session context is
   rebound inside the future so handlers read this session; the
   resources_discover pass follows (pi: extendResourcesFromExtensions after
   session_start)."
  [engine payload]
  (future
    (try
      (let [ctx (runtime/agent-ctx engine)]
        (runtime/with-extension-context
          engine
          (fn []
            (events/emit! ctx payload)
            (extensions/discover-resources! ctx :startup))))
      (catch Exception e
        (debug/log "session-start: " e)))))

(defonce ^:private session-change-listeners (atom []))

(defn on-session-change!
  "Register F to run with the new session after switch-session! moves the
   engine. Returns a deregister fn. The hook is how a front end re-reports the
   OSC 7577 resume command without duplicating every switch path."
  [f]
  (swap! session-change-listeners conj f)
  (fn []
    (swap! session-change-listeners
           (fn [listeners] (vec (remove #(identical? % f) listeners))))
    nil))

(defn- notify-session-change! [sess]
  (doseq [f @session-change-listeners]
    (try
      (f sess)
      (catch Exception e
        (debug/log "session-change listener: " e)))))

(defn switch-session!
  "Swap the live session to SESS (the runtime owns the swap; front ends
   keep the UX around it): point the live session at it (the engine's session
   atom, or the agent-state record a handle's thunk reads), replace the
   agent's session and rebuild its in-memory context from the new branch,
   apply the session-derived model/thinking/tool settings when the opts
   :apply-settings? is true, drop the compaction queue and any deferred
   compaction request (both belong to the outgoing session), and point the
   runtime cwd at the session's. There is no process-wide extension install:
   every session context follows the engine's own values. Callers own the
   before/after lifecycle events. Returns SESS."
  ([engine sess] (switch-session! engine sess nil))
  ([engine sess {:keys [apply-settings?]}]
   (let [new-ag (assoc (runtime/agent-state engine) :session sess)]
     ;; the queue belongs to the outgoing session: record its drop before the
     ;; session slot moves, so the facts land on the branch that holds the
     ;; enqueues
     (manual/clear-compaction-queue! engine)
     ;; a thunk-held session follows the state record below; an atom-held one
     ;; must move before anything reads it
     (when-not (fn? (:session engine))
       (reset! (:session engine) sess))
     (reset! (:pending-compaction engine) [])
     (reset! (:agent-state engine) new-ag)
     ;; the incoming session's recorded loadout starts from its own live tools,
     ;; not the outgoing session's observed set
     (reset! (:seen-tools new-ag) nil)
     (loop-state/restore-session-context! new-ag)
     (when apply-settings?
       ;; pi: createRuntime builds a fresh session with the config-derived
       ;; tool set — the outgoing session's set-active-tools! selection must not carry over (the switch also emits :session-start,
       ;; letting extensions restore their own per-session state).
       ;; loading a session never rewrites it: the incoming branch's own
       ;; record is its history; the first request reconciles live-only
       ;; differences (set-active-tools!'s RECORD? false)
       (loop-state/set-active-tools! new-ag nil false)
       (loop-state/apply-session-settings! new-ag))
     (apply-session-cwd! engine sess)
     (refresh-session-world! engine sess)
     (notify-session-change! sess)
     sess)))

(defn- extension-cancelled?
  "Emit a before-event (session-before-switch / session-before-fork) with
   ENGINE's session context and report whether an extension cancelled the
   pending operation (pi: emitBeforeSwitch/emitBeforeFork → cancel)."
  [engine event]
  (boolean
   (:cancel (runtime/with-extension-context
              engine
              (fn [] (events/emit! (runtime/agent-ctx engine) event))))))

(def cancel-grace-ms
  "How long a cancelled run may keep the turn flag before the watchdog releases
   it. The loop's own waits are signal-aware — the in-flight call is delivered
   as :cancelled, the backoff polls the signal, bash kills its tree — but a
   tool whose future ignores the abort blocks the batch await, and an agent
   wedged on its flag is worse than a logged forced settle."
  10000)

(defn- watch-cancel!
  "Release the turn flag of a cancelled run that never settles: poll TOKEN's
   ownership and give up as soon as the run releases it (or the grace runs
   out). Only a run that is still the owner is force-released, so a newer run
   can never be affected."
  [engine token]
  (concurrent/spawn
   (fn []
     (let [deadline (+ (concurrent/monotonic-ms) cancel-grace-ms)]
       (loop []
         (when (and (identical? token (runtime/turn-token engine))
                    (< (concurrent/monotonic-ms) deadline))
           (Thread/sleep 50)
           (recur)))
       (when (and (identical? token (runtime/turn-token engine))
                  (runtime/release-turn! engine token))
         (debug/log "cancelled run did not settle within " cancel-grace-ms
                    "ms; released its turn flag"))))))

(defn cancel-run!
  "Cancel the in-flight run, if any (pi: abort): abort the loop's turn, which
   delivers its promise as :cancelled, clears the queues with :reason
   :aborted and settles the run with :outcome :aborted. The turn flag stays
   with the run: its :on-settle callback releases it, so a submission arriving
   during the abort queues behind the run instead of starting a second one
   over the same agent, and the flag drops exactly when the run has unwound.
   `watch-cancel!` releases it anyway if the run never gets there. Returns
   nil. Both drivers cancel through this."
  [engine]
  (agent/cancel-turn (runtime/agent-state engine))
  (when-let [token (runtime/turn-token engine)]
    (watch-cancel! engine token))
  nil)

(def switch-settle-ms
  "How long a session switch waits for a cancelled run to unwind, its pending
   bash results to drain and its compaction to finish. On expiry the switch
   abandons the run: the flag is released here rather than left to the cancel
   watchdog, so the session it swaps in starts idle (the abandoned run's own
   settle is then a no-op, and the cancel signal stays set so it cannot start
   new work)."
  3000)

(defn- settle-for-switch!
  "Settle an in-flight turn and compaction before a session swap so the
   aborted work persists to the outgoing session and cannot race the swap;
   waits (bounded by `switch-settle-ms`) for the cancelled run to unwind, its
   pending bash results to drain, and the compaction to finish. A run that
   does not get there is abandoned by the swap. Clears the cancel signal when
   everything settled."
  [engine]
  (let [ag (runtime/agent-state engine)
        was-running (runtime/turn-running? engine)]
    (when was-running
      (cancel-run! engine))
    (when @(:compacting? ag)
      (reset! (:signal ag) true))
    (let [deadline (+ (concurrent/monotonic-ms) switch-settle-ms)]
      (loop []
        (when (and (or (runtime/turn-running? engine)
                       (seq @(:pending-bash ag))
                       @(:compacting? ag))
                   (< (concurrent/monotonic-ms) deadline))
          (Thread/sleep 10)
          (recur))))
    (let [settled? (not (runtime/turn-running? engine))]
      (when (and settled? (not @(:compacting? ag)) (empty? @(:pending-bash ag)))
        (reset! (:signal ag) false))
      (when-not settled?
        ;; the swap abandons the run, so its flag must not outlive it; the
        ;; signal stays set, so the abandoned run cannot start new work
        (when-let [token (runtime/turn-token engine)]
          (runtime/release-turn! engine token)
          (debug/log "session switch abandoned a run that did not settle within "
                     switch-settle-ms "ms"))))
    was-running))

(defn- new-session-folder
  "Resolve and validate the :cwd option of a new session: nil when absent,
   else an absolute existing directory. A blank or non-directory path throws
   :kmet.app/bad-session-cwd before any session-changing side effects."
  [cwd]
  (when (some? cwd)
    (let [requested (str cwd)
          folder (path/resolve-folder (str (fs/cwd)) requested)]
      (cond
        (str/blank? requested)
        (throw (ex-info "new session folder must be a non-empty path"
                        {:type :kmet.app/bad-session-cwd :cwd cwd}))

        (not (fs/directory? folder))
        (throw (ex-info (str "new session folder is not an existing directory: " folder)
                        {:type :kmet.app/bad-session-cwd :cwd folder}))

        :else folder))))

(defn new-session!
  "Start a fresh session in the runtime cwd, or in the opts :cwd folder when
   given (validated as an existing directory) (pi: runtimeHost.newSession):
   emit :session-before-switch (extensions may cancel), settle the in-flight
   turn/compaction (dropping a compaction deferred for the outgoing
   session), emit :session-shutdown, create and switch to the new
   session, reset the loop's per-run state, and emit :session-start
   asynchronously. The opts :before-settle fn runs after the cancel check
   and before the settle wait — the front end cancels its own resources
   (e.g. a running bash command) there so their results still land in the
   outgoing session. Returns {:session new} | {:cancelled true}; the front
   end owns UI cleanup (chat, editors, bash widgets)."
  ([engine] (new-session! engine nil))
  ([engine {:keys [before-settle create-opts cwd]}]
   (let [folder (new-session-folder cwd)
         previous-file (:file (runtime/session engine))]
     (if (extension-cancelled? engine
                               {:type :session-before-switch
                                :reason :new
                                :target-session-file previous-file})
       {:cancelled true}
       (do
         (when before-settle (before-settle))
         ;; a compaction deferred for the outgoing session dies with it: the
         ;; settle below cancels the running turn and would otherwise let the
         ;; :agent-settled drain start the request against the swap
         (reset! (:pending-compaction engine) [])
         (let [was-running (settle-for-switch! engine)]
           ;; pi: teardownCurrent — after the run is settled, tell extensions the
           ;; runtime is being torn down (reason :new, destination session file)
           ;; so they can persist state before the swap.
           (runtime/emit-event! engine
                                {:type :session-shutdown :reason :new
                                 :target-session-file previous-file})
           (let [cwd (or folder (runtime/cwd engine))
                 sessions-dir (cfg/get-session-dir (runtime/config engine))
                 new-session (session/create-session
                              (runtime/ensure-cwd-session-dir sessions-dir cwd)
                              (cond-> {:cwd cwd}
                                create-opts (assoc :create-opts create-opts)))]
             (debug/log "new session created: " (:id new-session))
             (switch-session! engine new-session {:apply-settings? false})
             ;; Rebuild the in-memory context from the new session — empty — and
             ;; reset per-run state (pi: createRuntime builds a fresh agent
             ;; state; the hook/config atoms are kept — not session state).
             (let [ag (runtime/agent-state engine)]
               (reset! (:status ag) :idle)
               (reset! (:steering ag) [])
               (reset! (:follow-up ag) [])
               (reset! (:pending-bash ag) [])
               (reset! (:overflow-recovered ag) false)
               (reset! (:retry-count ag) 0))
             ;; pi: newSession emits session_start (reason "new",
             ;; previousSessionFile) — on a future, handlers may block on dialog
             ;; promises (same as /reload).
             (emit-session-start-async!
              engine
              (cond-> {:type :session-start :reason :new}
                previous-file (assoc :previous-session-file previous-file)))
             {:session new-session :was-running was-running})))))))

(defn- switch-to-loaded!
  "Switch ENGINE to SESS with the session-derived settings applied, emit the
   asynchronous :session-start, and return SESS. The one path resume and import
   share."
  [engine sess previous-file]
  (switch-session! engine sess {:apply-settings? true})
  (emit-session-start-async!
   engine
   (cond-> {:type :session-start :reason :resume}
     previous-file (assoc :previous-session-file previous-file)))
  sess)

(defn resume!
  "Load PATH and switch to it (pi: switchSession, reason :resume): emit
   :session-before-switch (extensions may cancel), load, switch with the
   session-derived settings applied, and emit :session-start asynchronously.
   Returns {:session sess} | {:cancelled true}."
  ([engine path] (resume! engine path nil))
  ([engine path _opts]
   (let [previous-file (:file (runtime/session engine))]
     (if (extension-cancelled? engine
                               {:type :session-before-switch
                                :reason :resume
                                :target-session-file path})
       {:cancelled true}
       {:session (switch-to-loaded! engine (session/load-session path)
                                    previous-file)}))))

(defn rebuild-system-prompt!
  "Rebuild the live system prompt from EDN build options and install it with
   those options. The session world's context files and enabled skills stay on
   the hub (the client cannot read them), while a front end sends the values it
   owns (the custom and append prompts, the runtime cwd, prompt guidelines);
   the options map is safe to carry over the client."
  [engine {:keys [custom-prompt append-prompt cwd context-files prompt-guidelines]}]
  (let [ag (runtime/agent-state engine)
        cwd (or cwd (runtime/cwd engine) (str (fs/cwd)))
        config (or (runtime/config engine) {})
        sw (if (:session-world engine)
             (let [fresh (derive-session-world engine cwd config)]
               (reset! (:session-world engine) fresh)
               fresh)
             (runtime/session-world engine))
        opts (cond-> {:custom-prompt custom-prompt
                      :append-prompt append-prompt
                      :cwd cwd
                      :context-files (if sw (:context-files sw) context-files)
                      :prompt-guidelines prompt-guidelines
                      :resources (runtime/resources engine)
                      :tools (runtime/active-tools engine)}
               sw (assoc :skills (world/enabled-skills sw)))]
    (install-prompt! ag opts)))

(defn import!
  "Copy PATH into the active session's directory and resume it (pi:
   importFromJsonl): refuse while a turn runs, emit :session-before-switch
   (extensions may cancel; a cancelled import writes nothing), copy the file,
   load it, switch with the session-derived settings applied, and emit
   :session-start asynchronously. Returns
   {:session sess :source path :path dest} | {:cancelled true}."
  ([engine path] (import! engine path nil))
  ([engine path _opts]
   (if (runtime/turn-running? engine)
     {:cancelled true :reason :turn-running}
     (let [previous-file (:file (runtime/session engine))
           dest-dir (or (some-> previous-file fs/parent str)
                        (runtime/ensure-cwd-session-dir
                         (cfg/get-session-dir (runtime/config engine))
                         (str (fs/cwd))))
           plan (session/plan-session-import path dest-dir)]
       (if (extension-cancelled? engine
                                 {:type :session-before-switch
                                  :reason :resume
                                  :target-session-file (:path plan)})
         {:cancelled true}
         (do
           (session/copy-imported-session! plan)
           (let [sess (switch-to-loaded! engine
                                         (session/load-session (:path plan))
                                         previous-file)]
             {:session sess
              :source (:source plan)
              :path (:path plan)})))))))

(defn branch-session!
  "Branch the live session to TARGET-LEAF (nil = the root), optionally with
   a branch SUMMARY-RESULT ({:summary str :usage map}), label the summary
   entry (or the target), rebuild the agent's in-memory context, drop the
   compaction queue (pi: renderCurrentSessionState on session rebind), and
   emit :session-tree. Returns the branch-summary entry or nil; the front
   end keeps the tree UI and replays the new branch into its view."
  [engine {:keys [old-leaf target-leaf summary-result label from-extension?]}]
  ;; the queue's enqueue facts are on the outgoing branch: fold them before the
  ;; branch moves, or the drop would land on the branch the user switched to
  (manual/clear-compaction-queue! engine)
  (let [sess (runtime/session engine)
        summary-entry (if summary-result
                        (session/branch-with-summary!
                         sess target-leaf (:summary summary-result)
                         (when (:usage summary-result)
                           {:usage (:usage summary-result)}))
                        (do (if (nil? target-leaf)
                              (session/reset-leaf! sess)
                              (session/branch! sess target-leaf))
                            nil))
        label-target (if summary-entry (:id summary-entry) target-leaf)]
    (when (and label label-target)
      (session/set-label! sess label-target label))
    ;; a different leaf is a resume of that branch's recorded loadout
    (reset! (:seen-tools (runtime/agent-state engine)) nil)
    (loop-state/restore-session-context! (runtime/agent-state engine))
    (reset! (:pending-compaction engine) [])
    (runtime/emit-event! engine
                         (cond-> {:type :session-tree
                                  :new-leaf-id @(:leaf-id sess)
                                  :old-leaf-id old-leaf
                                  :from-extension? (boolean from-extension?)}
                           summary-entry (assoc :summary-entry summary-entry)))
    summary-entry))

(defn fork!
  "Fork the session before the user message ENTRY-ID and switch to the fork
   (pi: runtimeHost.fork — the new session starts at the message's parent;
   the front end restores the message text to its editor): emit
   :session-before-fork (extensions may cancel), fork, or create an empty
   session linked to this one when the entry has no parent. Returns
   {:session fork :entry entry} | {:cancelled true} | {:error :unknown-entry}."
  ([engine entry-id] (fork! engine entry-id nil))
  ([engine entry-id _opts]
   (let [sess (runtime/session engine)
         entry (session/get-entry sess entry-id)]
     (cond
       (nil? entry) {:error :unknown-entry}
       (extension-cancelled? engine
                             {:type :session-before-fork
                              :entry-id entry-id
                              :position :at})
       {:cancelled true}
       :else
       (let [cwd (runtime/cwd engine)
             sessions-dir (cfg/get-session-dir (runtime/config engine))
             fork (if (:parent-id entry)
                    (session/fork-session sess (:parent-id entry))
                    (session/create-session
                     (runtime/ensure-cwd-session-dir sessions-dir cwd)
                     (cond-> {:parent-session (:file sess)
                              :cwd cwd}
                       (get-in sess [:header :create-opts])
                       (assoc :create-opts (get-in sess [:header :create-opts])))))]
         (if (nil? fork)
           {:error :fork-failed}
           (do
             (debug/log "forked session " (:id fork) " from " (:id sess))
             (switch-session! engine fork {:apply-settings? false})
             {:session fork :entry entry})))))))

(defn fork-from!
  "Copy the stored session at SOURCE-PATH into the current runtime cwd as a
   new session and switch to it (pi: switchToForkedSession). The switch emits
   the usual resume lifecycle (`:session-before-switch`, which extensions may
   cancel, then `:session-start`); a cancelled or failed switch removes the
   fresh copy and leaves the current session live. Returns {:session fork} |
   {:cancelled true}."
  [engine source-path]
  (let [sess (runtime/session engine)
        cwd (or (session/session-cwd sess)
                (runtime/cwd engine)
                (str (fs/cwd)))
        sessions-dir (cfg/get-session-dir (runtime/config engine))
        fork (session/fork-from source-path cwd sessions-dir)
        fork-file (:file fork)]
    (try
      (let [result (resume! engine fork-file)]
        (if (:cancelled result)
          (do (fs/delete-if-exists fork-file)
              {:cancelled true})
          result))
      (catch Throwable t
        (when (not= fork-file (:file (runtime/session engine)))
          (fs/delete-if-exists fork-file))
        (throw t)))))

(defn clone!
  "Duplicate the live session at its current position (pi: /clone → fork at
   the current leaf) and switch to the clone: emit :session-before-fork
   (extensions may cancel), clone, switch without applying settings (pi:
   navigateTree keeps the current agent state). Returns
   {:session clone} | {:cancelled true} | {:error :no-session|:no-leaf|
   :not-persisted|:clone-failed}."
  ([engine] (clone! engine nil))
  ([engine _opts]
   (let [sess (runtime/session engine)]
     (cond
       (nil? sess) {:error :no-session}
       (nil? @(:leaf-id sess)) {:error :no-leaf}
       (not (fs/exists? (:file sess))) {:error :not-persisted}
       (extension-cancelled? engine
                             {:type :session-before-fork
                              :entry-id @(:leaf-id sess)
                              :position :at})
       {:cancelled true}
       :else
       (let [clone (session/clone-session sess)]
         (if (nil? clone)
           {:error :clone-failed}
           (do
             (debug/log "cloned session " (:id clone) " from " (:id sess))
             (switch-session! engine clone {:apply-settings? false})
             {:session clone})))))))
