(ns kmet.app.session.runtime
  "The session engine: the value a front end drives, and the accessors it reads
   and writes through.

   An `Engine` holds the agent state, the session, the config-derived run
   options and the front end's callbacks. Production builds one through the
   agent factory (`kmet.app.loop.driver`'s handle); a test that drives a bare
   Engine builds the record directly (`kmet.test-utils/test-engine`). This
   namespace is what the drivers and the front ends read: the session and its
   cwd, the model and thinking level, the run options, the queues, the turn
   flag.

   Everything here works on the value and the app's services; nothing here starts
   a turn. That is what lets the UI layer require it: a front end reads an engine
   (session, model, thinking level) without reaching the driver, which owns the
   turns and sits above the UI's module.

   The flag discipline is the one rule worth reading twice: `turn-running?` is
   claimed synchronously when a prompt starts, so a second submission steers
   instead of starting a concurrent run, and only the run that claimed it
   releases it (its `:on-settle`, the cancel watchdog, or a session switch that
   abandons it) — never a reader, and never a newer run."
  (:require
   [kmet.app.compaction :as agent-compact]
   [kmet.app.config :as cfg]
   [kmet.app.events :as events]
   [kmet.app.extensions.core :as extensions]
   [kmet.app.invocation :as invocation]
   [kmet.app.loop.stages :as loop-stages]
   [kmet.app.loop.state :as loop-state]
   [kmet.app.model-resolver :as resolver]
   [kmet.app.session.core :as session]
   [kmet.app.session.export :as session-export]
   [kmet.app.session.world :as world]
   [kmet.ai.models :as models]
   [kmet.srce.core :as srce]))

(declare agent-state compaction-queued config cwd model provider pending-compaction session system-prompt turn-running?
         compacting? has-queued-messages? cancel-signal emit-event!)

(defrecord Engine [agent-state session config subscribers last-run disposed?
                   cwd expand-input turn-running? compaction-queued
                   pending-compaction pending-ui run-callbacks])

(defn agent-state
  "The live AgentState record. The engine holds it in an atom because a
   session switch replaces the record (the mode assoc's :session and resets
   the atom) — the layout's CoreState :agent-state is this same atom. nil
   for a bare test engine without one."
  [engine]
  (some-> engine :agent-state deref))

(defn agent-ctx
  "The ctx the engine's agent runs on: the app root by default, a child ctx
   when the engine was bootstrapped onto one; nil for a bare test engine
   without agent state."
  [engine]
  (:ctx (agent-state engine)))

(defn shell
  "The run's `:shell` service value on the engine's ctx —
   `{:shell-path … :command-prefix …}` — or nil when the composition did not
   mount the `:shell` row. The TUI's `!` path binds it so its bash uses the
   same shell an agent run would (docs/architecture.md § Service catalog)."
  [engine]
  (some-> (agent-ctx engine) (srce/get :shell) deref))

(defn session-world
  "The hub-derived session world (skills, prompts, context files and resource
   selection) for ENGINE, or nil for a bare test engine without one."
  [engine]
  (some-> (:session-world engine) deref))

(defn resources
  "The session world's `:resources` service value for ENGINE, falling back to
   the ctx's process `:resources` row when the engine has no world."
  [engine]
  (or (some-> (session-world engine) :resources)
      (some-> (agent-ctx engine) (srce/get :resources))))

(defn projections
  "The `:projections` service value on the engine's ctx, or nil when the
   composition did not mount the row. The session queue facts are appended
   through it; a bare test engine without one keeps its queues in memory."
  [engine]
  (some-> (agent-ctx engine) (srce/get :projections)))

(defn tool-table
  "The engine's tool table (name → Tool record) — the one its agent resolves
   through, from the ctx's `:tools` service. Front ends read tools here; the
   loop's own state stays the loop's."
  [engine]
  (some-> (agent-state engine) loop-state/tool-table))

(defn extension-runtime
  "The runtime-owned extension capabilities this engine's agent answers
   outside a run (`kmet.app.extensions.core/runtime-call`) — nil for a bare
   test engine. The session context carries this map, so an extension command
   or hook acts on the selected agent; a run binds the same capabilities for
   the prompt."
  [engine]
  (:extension-runtime engine))

(defn session
  "The live session (an atom's value; a session switch replaces it). nil
   for a context-less engine or a bare test engine.

   The engine keeps it in an atom; a handle (`kmet.app.loop.driver`) keeps a
   thunk, because its live state record is replaced on a session switch. Both
   move, and a front end reads either through here."
  [engine]
  (let [s (:session engine)]
    (if (fn? s) (s) (some-> s deref))))

(defn ensure-cwd-session-dir
  "The cwd-encoded sessions dir for CWD under BASE-DIR, created if missing."
  [base-dir cwd]
  (session/ensure-cwd-session-dir base-dir cwd))

(defn find-recent-session
  "The most recent session file for CWD under BASE-DIR, or nil."
  [base-dir cwd]
  (session/find-recent-session base-dir cwd))

(defn config
  "The live process config (the engine holds it in an atom because /reload
   replaces it)."
  [engine]
  (some-> engine :config deref))

(defn refresh-loop-stages!
  "Re-seat the agent's own loop stage map with the builtin defaults — the
   /reload path: a reloaded guard or retry stage reaches the next attempt, and
   an in-flight attempt keeps the map it read. A ctx that carries no stage atom
   of its own is left alone."
  [engine]
  (loop-stages/refresh! (:ctx (agent-state engine))))

(defn set-config!
  "Merge CONFIG into the live process config (the /reload path re-reads
   settings.edn and extensions); session-dir and run-option lookups follow it.
   Merging keeps hub-owned keys such as `:session-dir` unless CONFIG replaces
   them explicitly."
  [engine config]
  (swap! (:config engine) merge config)
  nil)

(defn cwd
  "The runtime working directory (pi: AgentSession._cwd — the resumed
   session's recorded cwd, else the process cwd at bootstrap). nil for a
   bare test engine without a :cwd atom."
  [engine]
  (some-> engine :cwd deref))

(defn entries
  "The live session's entries (the session's own atom)."
  [engine]
  (some-> (session engine) :entries deref))

(defn messages
  "The agent's in-memory context messages (pi: session.messages — what the
   next request sends, compaction summaries and context edits applied)."
  [engine]
  (loop-state/get-context (agent-state engine)))

(defn set-session-name!
  "Set the session display name (the /name builtin and RPC set_session_name
   share this): sanitize, append the session_info entry, emit
   :session-info-changed. Returns the sanitized name."
  [engine name]
  (let [sess (session engine)
        sanitized (session/sanitize-session-name name)]
    (session/append-session-info! sess sanitized)
    (emit-event! engine {:type :session-info-changed
                         :session-file (:file sess)
                         :name sanitized})
    sanitized))

(defn- html-opts
  "The system prompt and tool definitions a live session's HTML export
   embeds (pi: exportSessionToHtml state)."
  [engine]
  (let [ag (agent-state engine)
        system-prompt (or @(:system-prompt-override ag) @(:system ag))
        tool-defs (vals (loop-state/tool-table ag))]
    (cond-> {}
      system-prompt (assoc :system-prompt system-prompt)
      (seq tool-defs) (assoc :tools tool-defs))))

(defn render-html
  "The live session's HTML export as a string (no file write), for a front end
   that uploads or writes its own copy."
  [engine]
  (session-export/render-html (session engine) (html-opts engine)))

(defn export-html!
  "Export the live session to HTML (the /export builtin and RPC export_html
   share this). PATH, or the session's runtime cwd default; the engine's
   system prompt and tool definitions are embedded (pi: exportSessionToHtml
   state). Returns the written path; throws when there is nothing to
   export."
  [engine {:keys [path]}]
  (let [opts (cond-> (html-opts engine)
               path (assoc :path path)
               (not path) (assoc :cwd (cwd engine)))]
    (session-export/export-to-html! (session engine) opts)))

(defn snapshot
  "A plain-data view of the engine: the session, the agent's status /
   model / provider / thinking, the queue state (including the batch modes
   and auto-compaction flag), and the last outcome. Fields are read from
   independent atoms, so the snapshot is not one atomic cut — display
   consumers are fine with that."
  [engine]
  (let [agent-state (agent-state engine)
        cfg @(:cfg agent-state)]
    {:session (session engine)
     :status @(:status agent-state)
     :model @(:model agent-state)
     :provider @(:provider agent-state)
     :thinking @(:thinking agent-state)
     :scoped-models (vec @(:scoped-models agent-state))
     :compacting? (boolean @(:compacting? agent-state))
     :steering-mode (:steering-mode cfg)
     :follow-up-mode (:follow-up-mode cfg)
     :auto-compact (:auto-compact cfg)
     :queues (loop-state/queued-messages agent-state)
     :last-outcome @(:last-outcome agent-state)}))

(defn turn-running?
  "True while a prompt started by `prompt!` has not settled. The runtime
   owns the flag: it is claimed synchronously by `prompt!` (or a handle's
   `start!`) so a second submission steers instead of starting a concurrent
   run, and released by the run that claimed it — its `:on-settle` callback,
   which fires after the settle boundary and before :agent-settled — so a
   callback interleaved with a background status revival can never see a
   settled turn as running, and no later run can clear an older run's flag."
  [engine]
  (boolean (some-> engine :turn-running? deref)))

(defn turn-token
  "The token of the run that owns ENGINE's turn flag, or nil while idle."
  [engine]
  (some-> engine :turn-running? deref))

(defn claim-turn!
  "Claim ENGINE's turn flag for TOKEN: true when this call took an idle flag,
   false when a run already owns it — the claim is what decides which
   submission starts a run. Idle is any falsey value (nil, or a bare engine's
   `false`); a claim stores the token, which every reader treats as running."
  [engine token]
  (let [[owner _] (swap-vals! (:turn-running? engine) #(or % token))]
    (not owner)))

(defn release-turn!
  "Release ENGINE's turn flag when TOKEN still owns it: a cancelled or
   superseded run cannot clear a newer run's flag. Returns true when released."
  [engine token]
  (compare-and-set! (:turn-running? engine) token nil))

(defn queues [engine] (loop-state/queued-messages (agent-state engine)))

(defn clear-queues!
  "Drop the steering/follow-up queues (the restore-to-editor path clears
   them before cancelling); the loop emits the matching :queue-update."
  [engine]
  (loop-state/clear-queues! (agent-state engine)))

(defn compaction-queued
  "Messages queued while a compaction was running, in order
   ({:text s :mode :steer|:follow-up, plus the delivery metadata a submission
   carries: :entry and :hook-mode} — pi: compactionQueuedMessages);
   flushed by flush-compaction-queue! when the compaction ends."
  [engine]
  (or (some-> engine :compaction-queued deref) []))

(defn pending-compaction
  "Manual compaction requests waiting to run, in order
   ({:custom-instructions s-or-nil :keep-user-turns n-or-nil
     :on-complete f :on-error f} — see
   request-compaction!): a request that arrived while a prompt was running
   waits for the settle, an idle one only for the drain to start."
  [engine]
  (or (some-> engine :pending-compaction deref) []))

(defn- catalog-model
  [provider model-id]
  (or (models/get-model provider model-id)
      (throw (ex-info (str "Unknown model: " (pr-str provider) "/"
                           (pr-str model-id))
                      {:type :kmet.app/unknown-model
                       :provider provider
                       :model model-id}))))

(defn set-model!
  [engine model]
  (loop-state/set-model! (agent-state engine) model))

(defn set-model-by-id!
  "Resolve PROVIDER + MODEL-ID through the catalog and set it. A client
   command carries ids; the event carries the resolved record."
  [engine provider model-id]
  (set-model! engine (catalog-model provider model-id)))

(defn cycle-model!
  "Cycle the session model forward (1-arity) or in a direction (-1/1)."
  ([engine] (cycle-model! engine 1))
  ([engine direction] (loop-state/cycle-model! (agent-state engine) direction)))

(defn set-thinking-level! [engine level] (loop-state/set-thinking-level! (agent-state engine) level))

(defn cycle-thinking-level!
  "Advance the thinking level through the current model's levels; returns
   the new level, or nil when the model offers fewer than two."
  [engine]
  (loop-state/cycle-thinking-level! (agent-state engine)))

(defn set-auto-compact! [engine enabled?] (loop-state/set-auto-compact! (agent-state engine) enabled?))

(defn set-steering-mode! [engine mode] (loop-state/set-steering-mode! (agent-state engine) mode))

(defn set-follow-up-mode! [engine mode] (loop-state/set-follow-up-mode! (agent-state engine) mode))

(defn set-block-images!
  "Block or allow image content in provider requests (the /settings row and
   /reload re-applying the config value)."
  [engine blocked?]
  (loop-state/set-block-images! (agent-state engine) blocked?))

(defn scoped-models [engine] @(:scoped-models (agent-state engine)))

(defn set-scoped-models! [engine models]
  (loop-state/set-scoped-models! (agent-state engine) models))

(defn model
  "The current model id (a string), as stored on the agent state."
  [engine]
  @(:model (agent-state engine)))

(defn provider
  "The current provider keyword."
  [engine]
  @(:provider (agent-state engine)))

(defn create-opts-config
  "The config a session created from CREATE-OPTS starts from: the hub-derived
   config for CWD (or the explicit `:config` override map when CWD is nil),
   with the create options' run overrides applied (including a :model pattern,
   as the driver resolves it before building the agent state)."
  ([create-opts] (create-opts-config create-opts nil))
  ([create-opts cwd]
   (let [create-opts (invocation/resolve-create-opts create-opts {:warn? false})
         config (if cwd
                  (world/config-for cwd create-opts)
                  (:config create-opts))
         overrides (select-keys create-opts invocation/run-override-keys)]
     (if (seq overrides)
       (cfg/apply-cli-overrides config overrides)
       config))))

(defn model-selection
  "The provider, model id, catalog Model record and clamped thinking level
   CONFIG selects, with optional explicit PROVIDER/MODEL overrides. Shared by
   the driver's agent state and the protocol's pre-agent state projection so
   both see the same initial model and thinking level."
  [config {:keys [provider model]}]
  (let [provider (or provider (cfg/get-provider config))
        model (or model (models/resolve-config-model config))
        model-record (models/get-model provider model)
        raw-thinking (:thinking config :off)]
    {:provider provider
     :model model
     :model-record model-record
     :thinking (if (:reasoning model-record)
                 (models/clamp-thinking-level model-record raw-thinking)
                 raw-thinking)}))

(defn config-run-options
  "The AgentState run-options cfg map CONFIG describes for MODEL-RECORD: retry
   and loop-guard settings, queue modes, compaction flags, HTTP timeouts and
   the context window. Mirrors what the driver passes to make-agent-state."
  [config model-record]
  (let [retry (cfg/get-retry-settings config)
        loop-guard (cfg/get-loop-guard-settings config)]
    {:max-retries (if (:enabled retry) (:max-retries retry) 0)
     :base-delay-ms (:base-delay-ms retry)
     :max-agent-delay-ms (:max-agent-delay-ms retry)
     :http-idle-timeout-ms (get config :http-idle-timeout-ms 120000)
     :http-total-timeout-ms (get config :http-total-timeout-ms 0)
     :steering-mode (or (:steering-mode config) :all)
     :follow-up-mode (or (:follow-up-mode config) :one-at-a-time)
     :auto-compact (get config :auto-compact true)
     :block-images (cfg/get-block-images config)
     :eval-only (cfg/get-eval-only config)
     :context-window (or (:context-window model-record)
                         (:context-window config))
     :loop-guard-enabled (:enabled loop-guard)
     :loop-guard-threshold (:threshold loop-guard)
     :thinking-loop-guard-enabled (get config :thinking-loop-guard-enabled false)}))

(defn config-scoped-models
  "The session's initial scoped-model ids for CONFIG (the driver's
   init-scoped-models! seeds the live agent from the same resolution)."
  [config]
  (if-let [{:keys [models]} (when config (loop-state/resolve-scoped-models config))]
    (mapv (fn [m] (str (name (:provider m)) "/" (:id m))) models)
    []))

(defn model-record
  "The resolved Model record for the current provider/model, or nil when
   the registry does not know it."
  [engine]
  (models/get-model (provider engine) (model engine)))

(defn thinking-level
  "The current thinking level."
  [engine]
  @(:thinking (agent-state engine)))

(defn extension-context
  "The ExtensionContext keys that describe the live agent: the model record,
   the scoped set the ctx shows (not the auth-filtered cycling view), the
   thinking level, and this session's live run controls. Commands and event
   handlers read them through the session context, so the rule has one
   definition for runs, commands and hooks."
  [engine]
  (let [compact! (:request-compaction! engine)
        cancel! (:cancel! engine)
        when-idle (:when-idle engine)]
    (cond-> {:model (model-record engine)
             :scoped-models (resolver/scoped-models-for-context
                             (scoped-models engine)
                             (provider engine))
             :thinking-level (thinking-level engine)
             :is-idle (fn []
                        (and (not (turn-running? engine))
                             (not (compacting? engine))))
             :has-pending-messages (fn [] (has-queued-messages? engine))
             :signal (fn [] (cancel-signal engine))
             :get-system-prompt (fn [] (system-prompt engine))}
      (cwd engine) (assoc :cwd (cwd engine))
      (fn? cancel!) (assoc :abort (fn [] (cancel! {:kind :user})))
      (fn? compact!) (assoc :compact
                            (fn [& [{:keys [custom-instructions keep-user-turns
                                            on-complete on-error]}]]
                              (compact! custom-instructions
                                        {:keep-user-turns keep-user-turns
                                         :on-complete (fn [result]
                                                        (when on-complete
                                                          (on-complete {:result result})))
                                         :on-error (fn [e]
                                                     (when on-error (on-error e)))})))
      (fn? when-idle) (assoc :wait-for-idle (fn [] (when-idle))))))

(defn extension-agent-context
  "The per-session `*agent-context*` binding value for ENGINE: the live
   session thunk, runtime capabilities, live ExtensionContext keys, and the
   session's published front end. A prompt run adds its per-turn keys over
   this; command handlers, event hooks and out-of-run lifecycle work bind the
   same value so they read this session, never a process-wide install."
  [engine]
  (when engine
    {:session #(session engine)
     :runtime (extension-runtime engine)
     :context #(extension-context engine)
     :front-end (some-> (:front-end engine) deref)}))

(defn with-extension-context
  "Run F with ENGINE's per-session extension context bound. A nil engine
   leaves the current binding alone."
  [engine f]
  (extensions/call-in-context (extension-agent-context engine) f))

(defn emit-event!
  "Emit EVENT on ENGINE's agent ctx with the session's extension context
   bound, so event handlers see the session they act for."
  [engine event]
  (when-let [ctx (agent-ctx engine)]
    (with-extension-context engine
      (fn [] (events/emit! ctx event)))))

(defn compacting?
  "True while a compaction is in flight."
  [engine]
  (boolean @(:compacting? (agent-state engine))))

(defn compaction-error
  "The last compaction failure message, or nil."
  [engine]
  @(:compaction-error (agent-state engine)))

(defn has-queued-messages?
  "True when the steering or follow-up queue holds messages."
  [engine]
  (boolean (loop-state/has-queued-messages? (agent-state engine))))

(defn cancel-signal
  "The current cancel signal value (extension ctx.signal)."
  [engine]
  @(:signal (agent-state engine)))

(defn system-prompt
  "The live system prompt text."
  [engine]
  @(:system (agent-state engine)))

(defn set-system-prompt!
  "Replace the live system prompt and its build options (the /reload
   rebuild path)."
  [engine prompt opts]
  (let [ag (agent-state engine)]
    (reset! (:system ag) prompt)
    (reset! (:system-prompt-opts ag) opts))
  nil)

(defn run-options
  "The live runtime-tunable run options (the agent's cfg map: retry delays,
   steering/follow-up modes, loop guard, context window, ...). Each call
   reads the current values."
  [engine]
  @(:cfg (agent-state engine)))

(defn active-tools
  "The LLM-visible active tool set (registry maps filtered by the resources
   selection or the session override)."
  [engine]
  (loop-state/active-tools (agent-state engine)))

(defn enabled-tool-names
  "The names the agent's current selection enables over the live table —
   the resources selection, or the session override the `/tools` selector
   sets. The set includes a deferred tool before `tool_search` loads it."
  [engine]
  (some-> (agent-state engine) loop-state/enabled-tool-names))

(defn set-active-tools!
  "Restrict this session's model-facing tools to NAMES; nil restores the
   resources selection. The session override is not persisted."
  [engine names]
  (when-let [agent (agent-state engine)]
    (loop-state/set-active-tools! agent names))
  nil)

(defn apply-run-tools!
  "Apply a run's `--tools` selection ENTRIES to ENGINE's agent over its
   effective selection (see `kmet.app.loop.state/apply-run-tools!`). The
   startup session restore uses it after applying the session's own settings,
   which clears the session override. Returns nil."
  [engine entries]
  (when-let [agent (agent-state engine)]
    (loop-state/apply-run-tools! agent entries))
  nil)

(defn refresh-resources!
  "Apply a persisted resource-selection change to ENGINE's live agent without
   remounting providers: a tool change clears the session override and records
   the declared-set delta, a skill change rebuilds the system prompt from its
   stored options, and a verb change advances the eval sandbox's selection
   generation so its next build applies the new surface. Prompt lookup and
   autocomplete read the registry live, so a prompt change needs no push.
   Emits :resources-change for KINDS when the engine has an agent ctx. Returns
   nil."
  [engine kinds]
  (when-let [agent (agent-state engine)]
    (cond
      (some #{:tool} kinds) (loop-state/set-active-tools! agent nil)
      (some #{:skill} kinds)
      (do
        (when-let [w (session-world engine)]
          (let [opts @(:system-prompt-opts agent)]
            (reset! (:system-prompt-opts agent)
                    (assoc opts
                           :skills (world/enabled-skills w)
                           :context-files (when-not (:no-context-files (config engine))
                                            (:context-files w))))))
        (loop-state/refresh-system-prompt! agent))))
  (when (some #{:verb} kinds)
    (when-let [eval-service (some-> (agent-ctx engine) (srce/get :eval))]
      ((:refresh-verbs! eval-service))))
  (emit-event! engine {:type :resources-change :types (vec kinds)})
  nil)

(defn add-context-message!
  "Append a context-only message (not persisted to the session) to the
   agent's in-memory context."
  [engine msg]
  (loop-state/add-context-message! (agent-state engine) msg))

(defn add-bash-result!
  "Record a !/!! bash execution result in the context and session (deferred
   while the agent streams; flushed when the run settles)."
  [engine command result exclude-from-context?]
  (loop-state/add-bash-result! (agent-state engine) command result exclude-from-context?))

(defn set-http-idle-timeout-ms!
  "Set the SSE idle timeout live (0 disables)."
  [engine ms]
  (loop-state/set-http-idle-timeout-ms! (agent-state engine) ms))

(defn set-http-total-timeout-ms!
  "Set the whole-request total deadline live (nil follows the idle
   timeout; 0 disables it)."
  [engine ms]
  (loop-state/set-http-total-timeout-ms! (agent-state engine) ms))

(defn set-run-options!
  "Merge M into the runtime-tunable run options (retry delays, loop-guard
   thresholds, the context window, ...)."
  [engine m]
  (swap! (:cfg (agent-state engine)) merge m)
  nil)

(defn switch-model!
  "Switch the session model with the position-preserving thinking rule
   (kmet rank rule — see kmet.app.loop.state/switch-thinking-level), persist it
   as the settings default, and return the resulting thinking level.
   EXPLICIT-LEVEL wins when given. The /model + selector + extension
   capability path; set-model! applies the model alone."
  [engine model explicit-level]
  (let [ag (agent-state engine)
        old-model (models/get-model @(:provider ag) @(:model ag))
        level (loop-state/switch-thinking-level old-model model @(:thinking ag) explicit-level)]
    (loop-state/set-model! ag model)
    (loop-state/set-thinking-level! ag level)
    (cfg/set-default-model! (:provider model) (:id model))
    level))

(defn switch-model-by-id!
  "Resolve PROVIDER + MODEL-ID through the catalog and switch to it. A client
   command carries ids, not a Model record; the resolved record is what the
   event and the extension context carry. Throws when the catalog does not
   know the model."
  [engine provider model-id explicit-level]
  (switch-model! engine (catalog-model provider model-id) explicit-level))

(defn generate-branch-summary
  "LLM summary of abandoned branch entries for tree navigation (`/tree`), a
   one-shot call *about* the session rather than inside a turn. Returns
   `{:summary str :usage map}` | `{:aborted true}` | `{:error msg}`; SIGNAL
   aborts the call."
  [engine entries custom-instructions signal replace-instructions?]
  (agent-compact/generate-branch-summary (agent-state engine) entries
                                         custom-instructions signal replace-instructions?))
