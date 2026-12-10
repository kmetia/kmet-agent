(ns kmet.app.loop.state
  "The agent's mutable state and the operations that write it.

   AgentState holds the conversation (:messages), the session, the run's
   message accumulator, the steering/follow-up queues, the pending custom/
   bash/next-turn messages, the active tools, and the model/thinking
   settings. Every mutation goes through a function here: the driver
   (kmet.app.loop), completion, tool execution and compaction call these
   operations instead of touching an atom directly.

   Queues (pi: steeringQueue / followUpQueue):
     :steering  — user messages injected mid-run. Polled between turns (after
                   tool results, before the next LLM call). Use steer!.
     :follow-up — user messages processed after the current run settles.
                   Polled when the inner loop drains; the run continues with
                   them. Use follow-up!.
   :steering-mode / :follow-up-mode control how many queued messages are
   drained per poll cycle: :all takes everything, :one-at-a-time takes one.
   Defaults are :all for steering and :one-at-a-time for follow-up.
   Both queues are also drained at the prompt's attempt boundary when an
   :agent-end handler queued a message: the next attempt starts from it (pi:
   agent.continue's continue() — steering first, then follow-up).

   Model management (pi: setModel / cycleModel): set-scoped-models! sets the
   session scoped model list; cycle-model! moves through it emitting
   :model-select. The :get-api-key atom holds a dynamic API key resolver."
  (:require [kmet.app.loop.message :as message]
            [kmet.app.config :as cfg]
            [kmet.app.events :as events]
            [kmet.app.model-resolver :as resolver]
            [kmet.app.system-prompt :as system-prompt]
            [kmet.app.retry :as retry]
            [kmet.app.session.core :as session]
            [kmet.app.tools.registry :as tools]
            [kmet.app.tools.search :as search]
            [kmet.app.tools.tool :as tool]
            [kmet.app.tools.util :as tool-util]
            [kmet.ai.models :as models]
            [kmet.srce.core :as srce]))

(declare tool-table tool-selection)

(defrecord AgentState [status        ;; :idle :thinking :executing :done :error
                       messages      ;; atom of conversation message vectors
                       session       ;; Session record or nil
                       model         ;; model identifier
                       provider      ;; provider keyword (registry id, e.g. :opencode-go)
                       system        ;; system prompt string
                       signal        ;; atom for cancellation
                       thinking      ;; :off :low :medium :high :max
                       on-event      ;; callback for state updates
                       flush-compaction-queue ;; fn of will-retry: deliver the messages queued during a compaction.
                                             ;; The compaction stage calls it after :compaction-end and
                                             ;; :session-compact-failed have been dispatched, so listeners
                                             ;; see the end of the compaction before any run the flush starts.
                       base-url      ;; full endpoint URL override (default: derived from the Model record)
                       api-type      ;; wire api override (:openai-completions | :openai-responses | :anthropic-messages | :google-generative-ai)
                       steering      ;; atom of vector of queued steer messages
                       follow-up     ;; atom of vector of queued follow-up messages
                       pending-custom ;; atom of vector of custom messages deferred while the agent
                                      ;; is streaming — flushed at the end of the turn so one never
                                      ;; lands between a tool call and its result (pi:
                                      ;; _pendingCustomMessages)
                       pending-next-turn ;; atom of vector of custom messages injected with the next
                                         ;; prompt, alongside its user message (pi:
                                         ;; _pendingNextTurnMessages)
                       active-call      ;; atom of {:promise p :partials f} while an LLM call is in flight (for cancel)
                       cfg              ;; atom of a config MAP — runtime-tunable knobs, replaced wholesale:
                                        ;;   {:max-retries int :base-delay-ms int :max-agent-delay-ms int
                                        ;;    :http-idle-timeout-ms int
                                        ;;    :steering-mode :all|:one-at-a-time
                                        ;;    :follow-up-mode :all|:one-at-a-time
                                        ;;    :auto-compact bool :context-window int-or-nil}
                       retry-count      ;; atom of int: retries performed for the in-flight LLM call
                       tool-hook        ;; atom of the run's tool chain (fn [op next]) → result, or nil —
                                        ;; the around hooks (kmet.app.hooks/around); the permission check is
                                        ;; the tool point's innermost next, not part of this value. One value,
                                        ;; so the loop's batches and the codemode sandbox run the same hooks
                       system-prompt-override ;; atom of string or nil (per-run override, pi: _systemPromptOverride)
                       transform-context      ;; atom of (fn [messages]) → messages (pi: transformContext)
                       prepare-next-turn      ;; atom of (fn [ctx]) → update map | nil (pi: prepareNextTurn)
                       prepare-request        ;; atom of (fn [request]) → update map | nil (pi: config.prepareRequest —
                                              ;; runs before every provider request, after prepareNextTurn)
                       finish-turn            ;; atom of (fn [ctx]) → :end | :continue | nil — the loop's
                                              ;; per-turn decision (pi: finishTurn)
                       last-outcome           ;; atom of :completed | :error | :aborted: the last turn's
                                              ;; outcome, reported by :agent-before-settle (pi: _lastActivityOutcome)
                       get-api-key            ;; atom of (fn [provider]) → key | nil (dynamic auth)
                       scoped-models          ;; atom of vector of "provider/id" full ids (scoped list for cycling; pi: session.scopedModels)
                       overflow-recovered     ;; atom of bool: context-overflow compacted once this run
                       compact-token-threshold ;; int or nil: compact when estimated tokens exceed this
                       keep-recent-tokens     ;; int: cut-point budget in tokens (pi: keepRecentTokens, default 20000)
                       compacting?           ;; atom of bool: a compaction is in progress (escape cancels it)
                       compaction-signal     ;; atom of bool: abort the in-flight compaction (pi: AbortController —
                                             ;; escape aborts only the compaction; the run continues)
                       compaction-blocked    ;; atom of bool: an automatic compaction in this prompt aborted
                                             ;; or failed — automatic checks stand down until the next prompt
                                             ;; (pi: skipAbortedCheck / _overflowRecoveryAttempted, extended)
                       compaction-error      ;; atom of string or nil: the last compaction failure message
                                             ;; (pi: the Error compact() rejects with) — read by the
                                             ;; /compact and extension error paths
                       pending-bash          ;; atom of vector of bash entries queued while streaming
                       run-messages          ;; atom of {run-token [message...]}: the messages
                                             ;; appended during an in-flight run (pi: newMessages,
                                             ;; agent-loop), keyed by the run that appended them so
                                             ;; an older run's unwind can never report (or clear) a
                                             ;; newer run's list. A mid-run context replacement
                                             ;; (compaction, prepareNextTurn :context) does not
                                             ;; touch it, so agent-end still reports the messages
                                             ;; the replacement removed from the context
                       run-token             ;; atom of the current run's token, or nil outside a
                                             ;; run — nil makes appends context-only
                       seen-tools            ;; atom of #{tool-name}: the live tools this state has observed,
                                             ;; so a recorded tool that was never registered here is kept on
                                             ;; resume while one that was unmounted here is removed
                       system-prompt-opts    ;; atom of the build-system-prompt options map (pi: _baseSystemPromptOptions)
                       system-prompt-fn      ;; the builder the opts map is applied to (see the
                                             ;; :system-prompt-fn option); a plain value, because a
                                             ;; state's builder never changes mid-run
                       loop-guard            ;; atom of per-run repeat-loop guard state:
                                             ;;   {:window [signature...] :suppressed n}
                       ctx                   ;; the ctx this run reads its loop stages and tool
                                             ;; table from and scopes its events to: a child ctx
                                             ;; for an agent's run, and the app root when a process
                                             ;; runs one (docs/architecture.md § Multi-session server mode).
                                             ;; There is no default: a state with no ctx has no tool table
                       ])

(defn make-agent-state
  "Create a new agent state.
   opts: :model, :provider, :system, :session, :on-event,
         :flush-compaction-queue (fn of will-retry, called by the compaction
         stage after the event's listeners ran),
         :thinking, :base-url, :api-type, :steering-mode, :follow-up-mode,
         :max-retries (default 3), :base-delay-ms (default 2000),
     :max-agent-delay-ms (default 60000 — pi maxAgentDelayMs, the backoff cap),
     :branch-summary-reserve-tokens (default 16384 — pi
     branchSummary.reserveTokens, the branch-summary input budget),
         :tool-hook, :system-prompt-override,
         :transform-context, :prepare-next-turn, :prepare-request, :finish-turn,
         :get-api-key, :scoped-models (default []),
         :steering-mode (default :all), :follow-up-mode (default
         :one-at-a-time),
         :system-prompt-fn (fn the state calls to rebuild the prompt when it must
         — an active-tools change — with :system-prompt-opts as its keyword
         arguments; default kmet.app.system-prompt/build-system-prompt, and a
         caller that builds its own passes that instead —
         :system-prompt-opts (build-system-prompt options map, pi:
         _baseSystemPromptOptions),
         :compact-token-threshold, :auto-compact (default true, pi:
         autoCompact), :context-window, :compact-reserve-tokens (default 16384,
         pi: reserveTokens), :keep-recent-tokens (default 20000, pi:
         keepRecentTokens), :compact-model-overrides (default {} — pi
         compaction.modelOverrides, exact \"provider/modelId\" keys),
         :http-idle-timeout-ms (default 120000, pi:
         httpIdleTimeoutMs; 0 disables), :http-total-timeout-ms (default 0
         disables the total deadline; nil follows the idle timeout),
         :block-images (default false, pi: images.blockImages — strip image
         blocks from provider calls; transcript and session untouched),
         :enabled-tool-names (the tools the resources selection currently
         enables: a set, or a 0-arg fn read per selection; nil falls back to
         every live tool except a built-in marked :default-enabled? false),
         :eval-only (default false — only the `eval` tool is enabled, whatever
         the resources selection or a session override says; eval verbs keep
         their own :resources selection),
         :ctx (the ctx this run reads its loop stages and tool table from and
         scopes its events to — a run names one, because a state without a ctx
         has no tool table; an agent's run passes its own child ctx, which
         carries its own :loop-guard and :retry-policy stages, and a process
         run passes the app root)"
  [& {:keys [model provider system session on-event flush-compaction-queue thinking base-url api-type steering-mode follow-up-mode max-retries base-delay-ms max-agent-delay-ms branch-summary-reserve-tokens tool-hook system-prompt-override transform-context prepare-next-turn prepare-request finish-turn get-api-key scoped-models system-prompt-opts system-prompt-fn compact-token-threshold context-window compact-reserve-tokens keep-recent-tokens compact-model-overrides http-idle-timeout-ms http-total-timeout-ms auto-compact compactor loop-guard-enabled loop-guard-threshold thinking-loop-guard-enabled block-images enabled-tool-names eval-only ctx]
      :or {provider :opencode-go
           thinking :off
           steering-mode :all
           follow-up-mode :one-at-a-time
           auto-compact true
           compactor :llm
           max-retries 3
           base-delay-ms 2000
           max-agent-delay-ms retry/default-max-agent-delay-ms
           scoped-models []
           compact-reserve-tokens 16384
           keep-recent-tokens 20000
           compact-model-overrides {}
           http-idle-timeout-ms 120000
           http-total-timeout-ms 0
           block-images false
           eval-only false
           loop-guard-enabled false
           loop-guard-threshold 3
           thinking-loop-guard-enabled false
           system-prompt-fn system-prompt/build-system-prompt
           system "You are kmet, a minimal coding agent. Help the user with their tasks.
Use the available tools to read, write, edit files, and execute commands.
Be precise and concise in your responses."}}]
  (map->AgentState {:status (atom :idle)
                    :messages (atom [])
                    :session session
                    :model (atom model)
                    :provider (atom provider)
                    :system (atom system)
                    :signal (atom false)
                    :thinking (atom thinking)
                    :active-tools (atom nil)
                    :enabled-tool-names enabled-tool-names
                    :on-event on-event
                    :flush-compaction-queue flush-compaction-queue
                    :base-url base-url
                    :api-type api-type
                    :steering (atom [])
                    :follow-up (atom [])
                    :pending-custom (atom [])
                    :pending-next-turn (atom [])
                    :active-call (atom nil)
                    :cfg (atom {:max-retries max-retries
                                :base-delay-ms base-delay-ms
                                :max-agent-delay-ms max-agent-delay-ms
                                :http-idle-timeout-ms http-idle-timeout-ms
                                :http-total-timeout-ms http-total-timeout-ms
                                :steering-mode steering-mode
                                :follow-up-mode follow-up-mode
                                :auto-compact (boolean auto-compact)
                                :compactor (keyword (or compactor :llm))
                                :block-images (boolean block-images)
                                :eval-only (boolean eval-only)
                                :context-window context-window
                                :loop-guard-enabled (boolean loop-guard-enabled)
                                :loop-guard-threshold (max 2 (long loop-guard-threshold))
                                :thinking-loop-guard-enabled (boolean thinking-loop-guard-enabled)})
                    :retry-count (atom 0)
                    :tool-hook (atom tool-hook)
                    :system-prompt-override (atom system-prompt-override)
                    :transform-context (atom transform-context)
                    :prepare-next-turn (atom prepare-next-turn)
                    :prepare-request (atom prepare-request)
                    :finish-turn (atom finish-turn)
                    :last-outcome (atom :completed)
                    :get-api-key (atom get-api-key)
                    :scoped-models (atom (vec (distinct scoped-models)))
                    :overflow-recovered (atom false)
                    :compact-token-threshold compact-token-threshold
                    :compact-reserve-tokens compact-reserve-tokens
                    :keep-recent-tokens keep-recent-tokens
                    :compact-model-overrides compact-model-overrides
                    :branch-summary-reserve-tokens branch-summary-reserve-tokens
                    :compacting? (atom false)
                    :compaction-signal (atom false)
                    :compaction-blocked (atom false)
                    :compaction-error (atom nil)
                    :pending-bash (atom [])
                    :run-messages (atom {})
                    :run-token (atom nil)
                    :seen-tools (atom nil)
                    :system-prompt-fn system-prompt-fn
                    :system-prompt-opts (atom system-prompt-opts)
                    :loop-guard (atom {:window [] :suppressed 0})
                    :ctx ctx}))

(defn emit
  "Route an event to the UI callback (:on-event) and to the run's listeners.

   One table: the composition's kernel listener table, resolved from the run's
   own ctx upward, so a listener registered at the app's scope hears what any
   agent under it did, and the extension ABI registers at the app root like any
   other listener. `events/emit!` dispatches by the event's declared mode and
   returns what the mode answers; a broken listener is logged and reads as nil,
   so neither sink can kill the loop.

   The event is one map: pi's agent_end split (`_emit` vs
   `_emitExtensionEvent`) emitted a bare copy to extensions and a decorated one
   to the front end. With one table there is one copy, and it carries the
   decoration (`:will-retry`)."
  [agent event]
  (when-let [cb (:on-event agent)]
    (cb event))
  (events/emit! (:ctx agent) event))

(defn set-agent-status!
  "Update the run's :status atom and emit the matching :status event. EXTRA, when
   given, is merged into the event (e.g. {:tool-calls ...}) so the call site
   does not repeat the reset/emit pair."
  [agent status & [extra]]
  (reset! (:status agent) status)
  (emit agent (merge {:type :status :status status} (or extra {})))
  nil)

(defn- queue-batch
  "The messages MODE selects from QUEUE: :all takes everything,
   :one-at-a-time the oldest."
  [queue mode]
  (if (= mode :all)
    (vec queue)
    (vec (take 1 queue))))

(defn drain-queue!
  "Atomically remove and return the batch MODE selects from QUEUE-ATOM.
   Public for the queue tests; the loop drains through inject-queued-messages!."
  [queue-atom mode]
  (loop []
    (let [v @queue-atom
          taken (queue-batch v mode)]
      (if (empty? taken)
        []
        (if (compare-and-set! queue-atom v (subvec v (count taken)))
          taken
          (recur))))))

(def ^:dynamic *run-token*
  "The run token of the attempt executing on this thread, or nil outside a
   run. Appends record against this token (see record-run-message!) so a late
   append from an already-cancelled attempt can never land in a newer
   prompt's accumulator after the agent's :run-token atom was republished.
   `run-attempt!` binds it for the attempt's whole extent."
  nil)

(defn- record-run-message!
  "Record MSG in the in-flight run's message list (pi: newMessages.push —
   agent-loop). No-op outside a run, so an idle `!` bash result stays
   context-only. The attempt's own token (the *run-token* binding) wins over
   the agent's :run-token atom, which a newer prompt may already own. A
   mid-run context replacement (compaction, prepareNextTurn :context) does
   not touch the list, so agent-end still reports the run's messages once the
   context no longer holds them. A `fnil` start tolerates the token being
   published before its empty list."
  [agent msg]
  (when-some [token (or *run-token* @(:run-token agent))]
    (swap! (:run-messages agent) update token (fnil conj []) msg))
  nil)

(defn append-context-message!
  "Append MSG to the live context only — never the run's message list. Used
   for appends that must not enter `agent-end :messages` (the post-settle
   pending-bash flush, pi: _flushPendingBashMessages runs after agent_end).
   Returns MSG."
  [agent msg]
  (swap! (:messages agent) conj msg)
  msg)

(defn- append-message!
  "Append MSG to the live context and to the run's message list. Every
   context append that belongs to a run goes through here so the two cannot
   diverge. Returns MSG."
  [agent msg]
  (append-context-message! agent msg)
  (record-run-message! agent msg)
  msg)

(defn begin-turn!
  "Record a turn boundary before the entries it opens: :prompt for a typed
   prompt, :continue for a prompt with no message (`/continue`) or an
   agent.continue. Steering and follow-up injections join the live turn and
   write none. Returns the marker entry, or nil when the agent has no session.

   The marker and its user message are two appends (append-entry serializes
   each), so a concurrent append can land between them; the tree reads the
   marker's position, not its adjacency."
  [agent reason]
  (when-let [sess (:session agent)]
    (session/append-entry sess {:role :turn-start
                                :turn-id (str (random-uuid))
                                :reason reason})))

(defn add-user-message!
  "Add a user message to context and session, emitting :message-start.
   images — optional vector of image content blocks (pi: image attachments)."
  [agent text & [images]]
  (let [user-msg (message/user-message text images)]
    (append-message! agent user-msg)
    (when (:session agent)
      (session/append-entry (:session agent)
                            {:role :user :content (:content user-msg)}))
    (emit agent {:type :message-start :message user-msg})))

(defn add-assistant-message!
  "Add a final assistant message to context and session, emitting
   :message-end. RESULT is call-llm's delivered map. Stamps provider/model
   provenance and the captured thinking signature (pi: AssistantMessage
   carries provider/model/api plus per-block signatures — converters replay
   signatures only for same-provider-same-model messages and degrade
   everything else to plain text); provider diagnostics (:diagnostics) ride
   on the message and its session entry for the reasoning-drop notice.
   Returns the persisted session entry — its :id is the turn boundary's
   :message-entry-id — when the agent has a session, else the message."
  [agent {:keys [text thinking tool-calls usage thinking-signature diagnostics]}]
  (let [assistant-msg (cond-> (assoc (message/assistant-message text thinking tool-calls usage)
                                     :provider @(:provider agent)
                                     :model @(:model agent))
                        (seq thinking-signature) (assoc :thinking-signature thinking-signature)
                        (seq diagnostics) (assoc :diagnostics diagnostics))]
    (append-message! agent assistant-msg)
    (let [entry (when (:session agent)
                  (session/append-entry (:session agent) assistant-msg))]
      (emit agent {:type :message-end :message assistant-msg})
      (or entry assistant-msg))))

(defn record-abandoned-attempt!
  "Record an LLM attempt that never completed — stream error or user abort —
   in the session history without adding it to the live context, emitting
   :message-end (pi: a failed stream finalizes the partial as an
   AssistantMessage with stopReason \"error\"/\"aborted\" — message_end
   persists it to the session file; for errors _prepareRetry then durably
   omits it from the model projection (see omit-recovery-attempt!) so the
   retried request never sees it, resume included; a terminal error is not
   omitted, so a resumed session shows it as a plain assistant message
   carrying its partial text). RESULT is call-llm's delivered map with
   whatever partials arrived before the abandonment.
   Returns the persisted session entry — its :id is the recovery omission's
   target — when the agent has a session, else the bare message."
  [agent {:keys [text thinking tool-calls usage thinking-signature error]}
   stop-reason]
  (let [msg (cond-> (assoc (message/assistant-message text thinking tool-calls usage)
                           :provider @(:provider agent)
                           :model @(:model agent)
                           :stop-reason stop-reason)
              (seq thinking-signature) (assoc :thinking-signature thinking-signature)
              error (assoc :error-message error))]
    ;; pi pushes the aborted/errored message into newMessages before the
    ;; stopReason check, so agent_end reports it even though it never enters
    ;; the live context (_prepareRetry drops it from agent state).
    (record-run-message! agent msg)
    (let [entry (when (:session agent)
                  (session/append-entry (:session agent) msg))]
      (emit agent {:type :message-end :message msg})
      (or entry msg))))

(defn add-custom-message!
  "Add a before-agent-start injected message to context and session, emitting
   :message-start. Role defaults to :info (display-only — rendered in the UI,
   excluded from the LLM context); other roles pass through to the provider.
   String :content is normalized to a text block so the message matches the
   canonical kmet message format (session persistence and resume display)."
  [agent m]
  (let [msg (cond-> (assoc m :content (message/normalize-content (:content m)))
              (not (contains? m :role)) (assoc :role :info))]
    (append-message! agent msg)
    (when (:session agent)
      (session/append-entry (:session agent) msg))
    (emit agent {:type :message-start :message msg})))

(defn append-custom-message!
  "Append a custom message outside a tool call/result pair: persist it as a
   custom_message session entry, inject its context projection, and emit
   :message-start (pi: _appendCustomMessage). The context append is
   context-only — pi keeps these out of the loop's newMessages — so an idle
   send and the pending-custom flush share this path. MSG is a canonical
   {:role :custom :custom-type :content :display :details} map. Returns MSG."
  [agent msg]
  ;; the session keeps the raw content (its projection normalizes strings —
  ;; pi: appendCustomMessageEntry stores the message as given); the context
  ;; message is normalized here
  (when-let [sess (:session agent)]
    (session/append-custom-message-entry! sess (:custom-type msg) (:content msg)
                                          (:display msg) (:details msg)))
  (let [msg (assoc msg :content (message/normalize-content (:content msg)))]
    (append-context-message! agent msg)
    (emit agent {:type :message-start :message msg})
    msg))

(defn- last-custom-listing
  "The content of the projected context's last hidden listing of CUSTOM-TYPE,
   or nil. The projection honors the latest compaction cutoff, so a listing
   the summary dropped reads as absent and is announced again; the
   append-only branch would still hold it. Both prompt manifests compare
   against it, so a message is appended once per change rather than once per
   prompt."
  [sess custom-type]
  (:content (last (filter #(and (= :custom-message (:role %))
                                (= custom-type (:custom-type %)))
                          (session/build-context sess)))))

(defn- append-listing!
  "Append TEXT as the hidden prompt listing of CUSTOM-TYPE, with
   machine-readable DETAILS. Returns the message."
  [agent custom-type text details]
  (append-custom-message! agent {:role :custom
                                 :custom-type custom-type
                                 :content text
                                 :display false
                                 :details details}))

(defn sync-tool-sources-listing!
  "Tell the model which deferred tool sources exist, when the set or one of its
   one-line descriptions changed since the context's last listing. Appends one
   `:custom-message` (user-role, not displayed) and never rewrites the leading
   system prompt, which is a full prefix miss; a promotion appends nothing.
   Selection-aware: a source is announced only when codemode or tool_search
   can reach it, and a stale listing is corrected when none can.
   Returns the message, or nil when there was nothing new to say."
  [agent]
  (when-let [sess (:session agent)]
    (let [handle (srce/get (:ctx agent) :tools)
          selected (tools/select-tools (tool-table agent) (tool-selection agent))
          opts {:codemode? (contains? selected "codemode")
                :tool-search? (contains? selected search/tool-search-name)}
          sources (tools/get-deferred-sources handle {:selected (set (keys selected))})
          previous (last-custom-listing sess session/tool-sources-custom-type)]
      (when-let [text (or (session/deferred-sources-listing sources opts)
                          (when (and previous (seq sources))
                            (str "Deferred tool sources are registered but not reachable: "
                                 "no script tool or tool_search is selected.")))]
        ;; an empty set is only worth a message when something was listed
        ;; before: a session that never had a deferred source stays silent
        (when (and (not= text previous)
                   (or (seq sources) previous))
          (append-listing! agent session/tool-sources-custom-type text
                           {:sources (mapv :id sources)}))))))

(defn sync-eval-library-listing!
  "Tell the model which eval-library definitions this session has, when the set
   or its loaded/saved state changed since the context's last manifest. With a
   built environment the text lists its saved and session-only records with
   scope and active state; without one it lists the disk index as saved,
   loaded on the first eval. Never builds an environment and never invokes a
   source: mounted eval sources are named by id with their help entry point,
   so the model learns `ext.mcp` and its peers exist. Selection-aware: appended
   only while the eval tool is selected. Returns the message, or nil when
   there was nothing new to say."
  [agent]
  (when-let [sess (:session agent)]
    (let [selected (tools/select-tools (tool-table agent) (tool-selection agent))
          manifest-fn (:manifest (srce/get (:ctx agent) :eval))
          previous (last-custom-listing sess session/eval-library-custom-type)
          manifest (when (and (contains? selected "eval") manifest-fn)
                     (manifest-fn
                      {:session sess
                       :cwd (or (session/session-cwd sess) (tool-util/cwd))}))
          entries (:entries manifest)
          live (:session-only manifest)
          sources (:sources manifest)]
      ;; A library with no entries is announced only when something was listed
      ;; before, so a bare session stays silent.
      (when-let [text (when manifest (session/eval-library-listing manifest))]
        (when (and (not= text previous)
                   (or (seq entries) (seq live) (seq sources) previous))
          (append-listing! agent session/eval-library-custom-type text
                           {:loaded? (:loaded? manifest)
                            :count (count entries)
                            :failed (count (filter #(= :failed (:load-status %))
                                                   entries))
                            :session-only (count live)
                            :sources (count sources)}))))))

(defn sync-prompt-listings!
  "Append both prompt manifests — the deferred tool sources and the eval
   library — when the projected context's last copy is missing or stale.
   Prompt preparation calls it before compaction measures the context; a
   successful compaction calls it again so a listing the summary dropped is
   restored before the next request. Each sync is idempotent, so an unchanged
   listing appends nothing; returns nil."
  [agent]
  (sync-tool-sources-listing! agent)
  (sync-eval-library-listing! agent)
  nil)

(defn append-persisted-message!
  "Append MSG to both the live context and the session (pi: append + append-entry).
   Returns MSG. Centralizes the two-step append so context/session stay in sync."
  [agent msg]
  (append-message! agent msg)
  (when (:session agent)
    (session/append-entry (:session agent) msg))
  msg)

;; ─── The agent's tool table ──────────────────────────────────────────────────
;; The table is read from the `:tools` handle the agent's ctx provides, never
;; from a process default: a child ctx may provide its own, which is what makes
;; two agents two tables (docs/architecture.md § Service catalog). The display
;; path takes the same table as a `:tool-fn` from its caller, never a process
;; default.

(defn ctx-tool-table
  "The tool table a ctx provides: name → Tool record from its `:tools` handle.
   A ctx that provides none is a programming error, not an empty table — the
   app root always provides one and a child inherits it, so the only ctxs
   without one are hand-built (a test's), and those must be given one too
   rather than silently reading a process default."
  [ctx]
  (let [handle (srce/get ctx :tools)]
    (when-not handle
      (throw (ex-info "the agent's ctx provides no :tools service"
                      {:type :kmet/no-tool-service
                       :ctx-name (srce/attr ctx :name)})))
    (tools/get-all-tools handle)))

(defn tool-table
  "The tool table the agent runs on (see `ctx-tool-table`)."
  [agent]
  (ctx-tool-table (:ctx agent)))

(defn execute-tool-for
  "Dispatch one call through HANDLE — the loop's single hand-down to the tool
   layer, and the seam a test redefs to stub execution without a registry."
  [handle tool-name args opts]
  (tools/execute-tool handle tool-name args opts))

(defn tool-executor
  "The agent's dispatcher in `invoke/execute-tool-call`'s shape — the handle
   bound once, so a call resolves in the agent's own table."
  [agent]
  (let [handle (srce/get (:ctx agent) :tools)]
    (fn [tool-name args opts]
      (execute-tool-for handle tool-name args opts))))

(defn ctx-contributed-tools
  "The `:sandbox` sources' tools a ctx's `:tools` handle holds — the surface
   only a script reaches, never the model's table
   (`kmet.app.tools.registry/get-contributed-tools`). The twin of `ctx-tool-table`:
   a loaded `:sandbox` tool is declared through this map, and a ctx without a
   handle is the same programming error here as there."
  [ctx]
  (tools/get-contributed-tools (srce/get ctx :tools)))

(defn- selection-from
  "The selection map `select-tools` and `promotable-tools` take. ACTIVE is
   the session override (nil = none); ENABLED-SOURCE is a set or 0-arg fn from
   the resources service; LIVE-NAMES is the fallback surface. EVAL-ONLY? wins
   over both the override and the resources selection and leaves only the
   `eval` tool enabled; an eval tool that is not mounted selects nothing, the
   same as any other selected name."
  [active enabled-source live-names eval-only?]
  (let [enabled (or active
                    (let [names (if (fn? enabled-source)
                                  (enabled-source)
                                  enabled-source)]
                      (some-> names set))
                    (into #{} (remove tools/default-off-tool? live-names)))]
    (cond-> {:enabled (if eval-only? #{"eval"} enabled)}
      eval-only? (assoc :eval-only? true))))

(defn- selection
  "The live selection for AGENT over LIVE-NAMES (default: its current model-
   facing table). Eval-only mode wins; otherwise the session override wins;
   otherwise the resources source is read; a state with neither falls back to
   the static defaults."
  ([agent] (selection agent (keys (tool-table agent))))
  ([agent live-names]
   (selection-from @(:active-tools agent)
                   (:enabled-tool-names agent)
                   live-names
                   (:eval-only @(:cfg agent)))))

(defn tool-selection
  "The selection AGENT's run settings apply, in `select-tools`'s shape — what a
   script's callable set and the `tool_search` binding resolve against, so a
   search's candidates and the next request's declared set use one rule.
   Eval-only mode wins; otherwise the session override (`set-active-tools!`)
   wins; otherwise the resources selection applies."
  [agent]
  (selection agent))

(defn enabled-tool-names
  "The names AGENT's selection enables over the live table — the set the
   `/tools` dialog shows as enabled. Eval-only mode wins; otherwise the session
   override wins; otherwise the resources selection applies."
  [agent]
  (let [names (set (keys (tool-table agent)))]
    (into #{} (filter names) (:enabled (selection agent names)))))

(defn- selected-contributed
  "CONTRIBUTED for a selection: eval-only mode excludes the sandbox surface
   entirely, so a tool loaded before the mode cannot stay declared."
  [selection contributed]
  (if (:eval-only? selection) {} contributed))

(defn- recorded-selected?
  "Whether a recorded declaration NAME is still selected: the resources
   selection enables it, or it is a sandbox contribution the model-facing
   table does not hold (not selectable and not filtered). A contributed name
   that collides with a table tool keeps the table tool's selection."
  [enabled table contributed name]
  (or (contains? enabled name)
      (and (not (contains? table name))
           (contains? contributed name))))

(declare loaded-tools)

(defn orphaned-deferred-tools
  "Selected `:deferred` tools that no selected discovery tool can promote and
   that are not already loaded, sorted; nil when the selection does not orphan
   any. `tool_search` is the only discovery tool, so excluding it while keeping
   an unloaded deferred tool selected leaves that tool unreachable."
  [agent]
  (let [table (tool-table agent)
        selected (tools/select-tools table (tool-selection agent))
        loaded (set (loaded-tools agent))
        orphaned (->> (keys selected)
                      (keep (fn [name]
                              (when (and (not (contains? loaded name))
                                         (= :deferred (tool/exposure (get table name))))
                                name)))
                      sort
                      vec)]
    (when (and (seq orphaned)
               (not (contains? selected search/tool-search-name)))
      orphaned)))

(defn session-loaded-tools
  "The tool names SESS has loaded: what `tool_search` promoted into the
   declared set (the branch's `:tool-load` entries, in load order) plus
   `session_recall` once the branch holds a compaction summary — a compaction
   auto-loads it, so the summary's recall note names a declared tool without a
   search round trip. A fold over the branch, so resume, `/tree` and a fork see
   the load set the branch carries; nil (no session) has none."
  [sess]
  (let [promoted (into []
                       (comp (mapcat #(get-in % [:data :names])) (distinct))
                       (if sess (session/get-custom-entries sess :tool-load) []))
        compacted? (and sess
                        (some #(= :compaction (:role %))
                              (session/get-branch sess)))]
    (cond-> promoted
      (and compacted?
           (not (some #(= "session_recall" %) promoted)))
      (conj "session_recall"))))

(defn loaded-tools
  "The tool names AGENT's session has loaded (see `session-loaded-tools`)."
  [agent]
  (session-loaded-tools (:session agent)))

(declare sync-tool-declarations! sync-resumed-declarations!)

(defn promote-tools!
  "Record NAMES as loaded in the agent's session (see `loaded-tools`) and
   record the resulting declared set as a :tool-change entry, which declares
   them on the next request. The entries are invisible chat-wise and appended
   to the branch, so a resumed or forked session keeps the promotion. Returns
   the :tool-load entry, or nil without a session — a promotion that cannot be
   recorded is not a load."
  [agent names]
  (when (seq names)
    (when-let [sess (:session agent)]
      (let [entry (session/append-custom-entry! sess :tool-load {:names (vec names)})]
        (sync-resumed-declarations! agent)
        entry))))

(defn- declared-record
  "NAME → TOOL as the model is sent it, or nil for a tool the run does not
   declare: `:deferred` only once LOADED, `:sandbox` never (a loaded sandbox
   tool comes from the promotable map instead — it is not in the table), and
   `tool_search` only while SEARCHABLE? — the selection can still promote
   something — else it is a schema every request pays for and no call can use."
  [loaded searchable? [name tool]]
  (case (tool/exposure tool)
    :deferred (when (contains? loaded name) [name tool])
    :sandbox nil
    :model-only (when (or searchable? (not= name search/tool-search-name))
                  [name tool])
    [name tool]))

(defn declared-tools-for
  "The tools DECLARED to the model — the wire list — as name → Tool, sorted by
   name: the selection's `:direct` and `:model-only` tools, plus the `:deferred`
   ones LOADED promoted, plus a loaded `:sandbox` tool from CONTRIBUTED (the
   sandbox sources' map, normalized here because a source's tool is only ever
   declared through a promotion). A deferred tool is callable without being
   declared; disabling a loaded tool hides it without clearing the load. pi:
   ToolLoadout's `declared`.

   The order is a function of the names alone, never of the registry's map
   order: past array-map size a map's order is hash order, so a replay of
   recorded names could not reproduce the array and a change could move entries
   it does not touch. `active-tools` reads this once per request and threads it,
   so this is the wire order.

   The discovery gate is `kmet.app.tools.registry/promotable-tools` — the
   selection over the `:deferred` tools and the contributed catalog — not the
   raw table: a deferred tool the selection excludes declares no `tool_search`,
   and a sandbox source alone does. `tool_search`'s candidate list reads the
   same derivation, so the gate and the search cannot disagree.

   LOADED is a name seq (see `loaded-tools`); CONTRIBUTED may be nil for a
   caller with no sandbox sources."
  [table contributed {:keys [selection loaded]}]
  (let [loaded (set loaded)
        contributed (selected-contributed selection contributed)
        promotable (tools/promotable-tools table contributed selection)
        searchable? (boolean (seq promotable))
        from-table (keep (partial declared-record loaded searchable?)
                         (tools/select-tools table selection))
        from-sandbox (keep (fn [name]
                             (when-let [t (get promotable name)]
                               [name (tool/normalize-tool-definition
                                      (assoc t :name (or (:name t) name)))]))
                           ;; a loaded name the table does not hold is a sandbox
                           ;; promotion; the shared promotable map is what the
                           ;; gate saw, so a tool the selection hides is no
                           ;; declaration
                           (remove #(contains? table %) loaded))]
    (into (sorted-map) (concat from-table from-sandbox))))

(defn callable-tool-names
  "The names a script may call: the selection minus its `:model-only` tools —
   the table half of the codemode surface
   (`kmet.app.tools.registry/select-tools` adds the `:sandbox` sources'
   catalog). The agent's `codemode` binding resolves this live, so a
   `:deferred` tool is callable whether or not it is declared."
  [agent]
  (into #{}
        (comp (remove #(= :model-only (tool/exposure %))) (map :name))
        (vals (tools/select-tools (tool-table agent) (tool-selection agent)))))

(defn- runtime-tool-map
  "The ctx's live tool records by name, contributed (sandbox) tools included
   — the runtime half a recorded declaration joins."
  [ctx]
  (merge (ctx-contributed-tools ctx) (ctx-tool-table ctx)))

(defn- live-declared-tools
  "The set the live registry and SELECTION select, as name → Tool (see
   `declared-tools-for`)."
  [agent selection]
  (declared-tools-for (tool-table agent)
                      (ctx-contributed-tools (:ctx agent))
                      {:selection selection
                       :loaded (loaded-tools agent)}))

(defn- join-recorded
  "Recorded declarations joined with the live runtime records for their
   runtime fields: the declaration wins every model-facing field, while
   :execute and the rest stay the registry's. A recorded tool the live registry
   no longer holds is still declared (the transcript is the source of truth);
   calling it fails at dispatch."
  [recorded runtime]
  (mapv (fn [[name declaration]]
          (merge (get runtime name) declaration))
        recorded))

(defn- declared-tools
  "The declared tools for a state: the recorded fold joined with the live
   runtime records when the session has a record, else the live derivation.
   RECORDED names are filtered through SELECTED? so a configured exclusion wins
   over a recorded declaration. RUNTIME and LIVE are thunks, so a resumed
   session does not re-derive the live set it just replaced."
  [recorded runtime live selected?]
  (if (some? recorded)
    (filterv #(selected? (:name %)) (join-recorded recorded (runtime)))
    (vals (live))))

(defn declared-tools-for-session
  "The declared set a state over SESSION has, for a caller that must build the
   prompt before the state exists (`kmet.app.loop.driver/prompt-options`): the
   session's recorded declarations when it has any, else the live derivation
   over CTX's table and the run's selection. The selection carries the run's
   `:eval-only?` flag, so the prompt's Available-tools list matches the wire."
  [ctx session {:keys [active-tools enabled-tool-names loaded eval-only?]}]
  (let [recorded (some-> session session/session-tool-state)
        table (ctx-tool-table ctx)
        contributed (ctx-contributed-tools ctx)
        live-names (into (set (keys table))
                         (keys recorded))
        selection (selection-from active-tools enabled-tool-names live-names
                                  eval-only?)]
    (declared-tools recorded
                    #(runtime-tool-map ctx)
                    #(declared-tools-for table
                                         contributed
                                         {:selection selection
                                          :loaded loaded})
                    #(recorded-selected? (:enabled selection) table
                                         (selected-contributed selection contributed) %))))

(defn active-tools
  "The tools sent to the LLM (pi: AgentSession.getActiveToolNames → the
   declared set), name-sorted: the set the session recorded, joined with the
   live registry for runtime fields — so a resumed or forked session replays
   the declarations it was sent rather than re-deriving them from a registry
   that may have changed. Before the first :tool-change entry (a session that
   predates the record, a bare test state) it falls back to the live
   derivation. An explicit session selection (`set-active-tools!`) is the
   declared set itself — the live derivation under that selection, never the
   transcript — so a change held past a tool batch still reaches the next
   request. Eval-only mode wins over the session selection and leaves only the
   `eval` tool. Read once per request and threaded through it — the wire list,
   the declared set and dispatch all resolve against that one capture, so a
   tool unloaded mid-request still executes for the request that was offered
   it."
  [agent]
  (let [override @(:active-tools agent)
        recorded (some-> (:session agent) session/session-tool-state)
        table (tool-table agent)
        contributed (ctx-contributed-tools (:ctx agent))
        selection (selection-from override (:enabled-tool-names agent)
                                  (into (set (keys table))
                                        (keys recorded))
                                  (:eval-only @(:cfg agent)))]
    (if (some? override)
      ;; an explicit session selection (`/tools`, `--tools`) is the declared
      ;; set: the transcript record cannot hold out a name the selection took
      ;; or add one it dropped (a change held past a tool batch has no entry
      ;; yet)
      (vals (live-declared-tools agent selection))
      (declared-tools recorded
                      #(runtime-tool-map (:ctx agent))
                      #(live-declared-tools agent selection)
                      #(recorded-selected? (:enabled selection) table
                                           (selected-contributed selection contributed) %)))))

(defn- tool-declaration
  "The model-visible half of a tool record: the declaration a :tool-change
   entry stores and the wire sends. Runtime fields (:execute, :streams?, …)
   stay in the registry (pi: toToolDeclaration)."
  [tool]
  (cond-> (select-keys tool [:name :description :parameters])
    (some? (:constrained-sampling tool))
    (assoc :constrained-sampling (:constrained-sampling tool))))

(defn- live-declaration-map
  "The live declared set as name → wire declaration. The caller may pass
   SELECTION it already read, so one reconcile does not read the settings
   twice."
  ([agent] (live-declaration-map agent (selection agent)))
  ([agent selection]
   (into (sorted-map)
         (map (juxt :name tool-declaration))
         (vals (live-declared-tools agent selection)))))

(defn- mentioned-tool-names
  "Every tool name the branch's :tool-change history ever added or removed — the
   names a resumed session treats as its own recorded loadout (pi:
   _restoreToolsFromTranscript's `mentioned`)."
  [entries]
  (into #{}
        (mapcat (fn [{:keys [added removed]}]
                  (concat (map :name added) removed)))
        (filter #(= :tool-change (:role %)) entries)))

(defn- resume-declarations
  "The loadout a resumed branch restores (pi: _restoreToolsFromTranscript):
   its recorded declarations plus extension tools the branch never mentioned —
   a tool registered after the record is activated like a newly registered
   tool, while a recorded tool missing from the registry stays declared unless
   SELECTED? rejects it. A recorded removal no longer decides by itself: a
   removed tool that is live again was unmounted and remounted (or explicitly
   re-enabled), and SELECTED? restores it when it accepts the name.
   A loaded name counts as mentioned, so a builtin promoted by tool_search or
   a compaction joins; otherwise a new built-in follows the configured
   selection, not a resume."
  [sess recorded live seen selected? loaded]
  (if (nil? recorded)
    nil
    (let [mentioned (into (mentioned-tool-names (session/get-branch sess))
                          loaded)
          ;; tool_search is source-driven, not a fixed built-in: a newly
          ;; mounted deferred source must make it declarable on resume
          builtins (disj (set tools/builtin-tool-names) search/tool-search-name)
          live-names (set (keys live))
          ;; a recorded tool this state watched disappear is a live unmount; one
          ;; it never saw is a resume-time gap (an MCP server still connecting).
          ;; A recorded tool that is live keeps its live definition, so a
          ;; re-registered extension's new schema is recorded as a redefinition.
          kept (into (sorted-map)
                     (keep (fn [[name declaration]]
                             (cond
                               (not (selected? name)) nil
                               (and (contains? seen name)
                                    (not (contains? live-names name))) nil
                               (contains? live-names name) [name (get live name)]
                               :else [name declaration])))
                     recorded)
          live-only (into (sorted-map)
                          (filter (fn [[name _]]
                                    (if (mentioned name)
                                      (not (contains? recorded name))
                                      (not (contains? builtins name)))))
                          live)]
      (merge (sorted-map) kept live-only))))

(defn- seen-tools!
  "Observe LIVE-NAMES on AGENT and return the names it had already seen. The
   first observation (a new or resumed state) is the live set at that moment,
   so a recorded tool that was never registered here counts as unseen."
  [agent live-names]
  (let [seen (or @(:seen-tools agent) live-names)]
    (reset! (:seen-tools agent) (into seen live-names))
    seen))

(defn- context-tool-state
  "The declared tool state the live context's markers fold to, or nil when it
   carries none — the baseline a new record must extend. The wire reads the
   context projection, not the whole branch: a compaction drops earlier
   markers, so the next request must re-declare the current loadout rather
   than record a delta against history the wire no longer sees."
  [agent]
  (let [markers (filter #(= :tool-change (:role %)) @(:messages agent))]
    (when (seq markers)
      (session/tool-state markers))))

(defn- mid-tool-batch?
  "True when the live context's newest assistant tool-call batch still awaits
   results. A change recorded now would project between a tool call and its
   result, which the wires that anchor changes must not do (Anthropic holds a
   marker until the next assistant, but Chat Completions requires the results
   to follow their call). The next request's reconcile records it after the
   batch instead (pi declares changes at the request boundary)."
  [agent]
  (let [msgs (vec (remove #(= :tool-change (:role %)) @(:messages agent)))
        assistant-index (last (keep-indexed (fn [i m]
                                              (when (= :assistant (:role m)) i))
                                            msgs))]
    (when-let [i assistant-index]
      (let [calls (count (:tool-calls (nth msgs i)))
            results (count (filter #(= :tool (:role %)) (subvec msgs (inc i))))]
        (< results calls)))))

(defn- record-tool-change!
  "Append the delta between PREVIOUS and CURRENT to AGENT's session and to the
   live context — the marker the wire reads at that position. A change that
   lands while a tool batch is executing is not recorded here: it would split
   the call from its result, so the next request's reconcile records it after
   the batch. Returns the entry, or nil for no change, no session, or a
   mid-batch call."
  [agent previous current]
  (when-let [sess (:session agent)]
    (when-not (mid-tool-batch? agent)
      (let [{:keys [added removed]} (session/tool-state-changes previous current)]
        (when (or (seq added) (seq removed))
          (let [entry (session/append-entry sess {:role :tool-change
                                                  :added added
                                                  :removed removed})]
            (append-context-message! agent entry)
            entry))))))

(defn sync-tool-declarations!
  "Record the live declared set against the session's record, as one
   :tool-change entry. Mutations (`set-active-tools!`, a promotion) call this,
   so an explicit re-enable is recorded. The entry is
   appended to the live context too (a wire-only marker) but never to the
   run's message list. No entry when nothing changed. Returns the entry, or
   nil for no change or no session (pi: declareToolChanges)."
  [agent]
  (when (:session agent)
    (let [previous (context-tool-state agent)
          live (live-declaration-map agent)]
      (seen-tools! agent (set (keys live)))
      (record-tool-change! agent previous live))))

(defn sync-resumed-declarations!
  "Record the loadout a resumed or running branch restores against its record
   (pi: _restoreToolsFromTranscript): its recorded declarations, a live
   redefinition, and extension tools the branch never mentioned; a recorded
   removal stays removed and a tool this state watched unmount is dropped. An
   explicit session selection (`set-active-tools!`) replaces that restore: the
   live set under it is recorded, so a change made while a tool batch ran is
   declared at the request boundary. Eval-only mode wins over both. The loop
   calls this once before every request."
  [agent]
  (when-let [sess (:session agent)]
    (let [override @(:active-tools agent)
          table (tool-table agent)
          contributed (ctx-contributed-tools (:ctx agent))
          branch-previous (session/session-tool-state sess)
          selection (selection-from override (:enabled-tool-names agent)
                                    (into (set (keys table))
                                          (keys branch-previous))
                                    (:eval-only @(:cfg agent)))
          live (live-declaration-map agent selection)
          seen (seen-tools! agent (set (keys live)))
          current (if (some? override)
                    ;; an explicit selection wins over the transcript; the
                    ;; request boundary is where a change held past a tool
                    ;; batch is recorded
                    live
                    (or (resume-declarations sess branch-previous live seen
                                             #(recorded-selected?
                                               (:enabled selection) table
                                               (selected-contributed selection contributed) %)
                                             (set (loaded-tools agent)))
                        live))]
      (record-tool-change! agent (context-tool-state agent) current))))

(defn refresh-system-prompt!
  "Rebuild the live system prompt from its stored base options over the
   current declared tool set, without recording a tool change. A selection
   refresh calls it when no tool was touched. Returns nil."
  [agent]
  (when-let [base (not-empty @(:system-prompt-opts agent))]
    (let [opts (assoc base :tools (active-tools agent))]
      (reset! (:system-prompt-opts agent) opts)
      (reset! (:system agent)
              (apply (:system-prompt-fn agent) (mapcat identity opts)))))
  nil)

(defn set-active-tools!
  "Restrict the tools sent to the LLM to NAMES (a set or seq of tool
   names); nil restores the resources selection (pi: setActiveTools). Also
   rebuilds the system prompt to reflect the new tool set (pi:
   setActiveToolsByName — only tools in the registry can be enabled; unknown
   names are ignored). Validation runs against the LIVE tool registry, and
   the base prompt options captured at build time (:system-prompt-opts, pi:
   _baseSystemPromptOptions) are re-applied with the filtered set, so the
   prompt's Available tools list and tool-derived guidelines stay in sync
   with what the model can actually call. The updated options are stored
   back, so a later rebuild from them — refresh-prompt-cwd! on a session
   switch — keeps the same tool set (pi: _rebuildSystemPrompt).
   While eval-only mode is on, the effective selection enables only
   `eval`; the mode has to be turned off before NAMES can take effect.
   Changes take effect on the next agent turn.

   RECORD? (default true) writes the resulting declared-set delta to the
   session. A session switch passes false: the incoming session's own record
   is its history, and the first request reconciles the live set if it really
   differs, so loading a session never rewrites it."
  ([agent names]
   (set-active-tools! agent names true))
  ([agent names record?]
   (let [names (cond
                 (nil? names) nil
                 (sequential? names) names
                 ;; a bare string is a single tool name (extensions pass
                 ;; through untyped; pi's string[] is enforced by TS)
                 (string? names) [names]
                 :else names)
         ;; validation source: the LIVE registry (pi: setActiveToolsByName
         ;; validates against the tool registry) — captures extension tools
         ;; registered after the system prompt was built, sandbox sources
         ;; included
         table (tool-table agent)
         contributed (ctx-contributed-tools (:ctx agent))
         live (merge contributed table)
         ;; pi filters unknown names out of the enabled set itself
         enabled (when names (into #{} (filter #(contains? live %)) names))]
     (reset! (:active-tools agent) enabled)
     (when record? (sync-tool-declarations! agent))
     ;; the prompt's tool list is the DECLARED set under the new selection
     (refresh-system-prompt! agent)
     nil)))

(defn apply-run-tools!
  "Apply a run's `--tools` ENTRIES (a plain allowlist or only `+name`/`-name`
   modifiers) to AGENT over its effective selection, exactly as `/tools`
   applies a selection. The driver applies them when it creates the state; a
   front end applies them again after a startup session restore, which applies
   the session's own settings and clears the session override. ENTRIES nil is
   no run selection and changes nothing."
  [agent entries]
  (when entries
    (set-active-tools!
     agent
     (tools/resolve-selection entries (enabled-tool-names agent)))))

(defn add-bash-result!
  "Record a !/!! bash execution result in the agent context and session.
   While the agent is streaming the entry is deferred (pi: recordBashResult
   queues pending bash messages to preserve tool_use/tool_result ordering)
   and flushed by run-agent-turn's finally once the run settles."
  [agent command result exclude-from-context?]
  (let [entry (session/make-bash-entry command result exclude-from-context?)]
    (if (contains? #{:thinking :executing} @(:status agent))
      (swap! (:pending-bash agent) conj entry)
      (do (append-message! agent entry)
          (when-let [sess (:session agent)]
            (session/append-entry sess entry))))
    nil))

(defn flush-pending-bash-messages!
  "Add queued bash results (recorded while the agent was streaming) to the
   agent context and session (pi: _flushPendingBashMessages). run-agent-turn's
   finally calls it on every exit path — settle, error, timeout, or cancel.
   Each batch is taken and cleared in one `swap-vals!`, so a result recorded
   mid-flush lands exactly once instead of the whole batch landing twice; the
   session is read once per flush, so a swap mid-batch cannot split it. The
   atom reads empty while a taken batch is still being appended: a caller
   polling it (the session switch's settle wait) watches the queue, not the
   appends. The context-only append keeps these out of `agent-end :messages`
   (pi flushes after agent_end)."
  [agent]
  (let [sess (:session agent)]
    (loop []
      (let [[pending _] (swap-vals! (:pending-bash agent) (constantly []))]
        (when (seq pending)
          (doseq [entry pending]
            (append-context-message! agent entry)
            (when sess
              (session/append-entry sess entry)))
          (recur))))))

(defn add-context-message!
  "Inject a message into the agent's in-memory context without persisting it
   (pi: custom messages flow through the agent loop — kmet extensions
   persist a :custom-message entry via the session and inject the projection
   here). Emits :message-start so the TUI renders it (the display flag is
   honored by the TUI handler). String :content is normalized to a text
   block, matching the canonical kmet message format."
  [agent msg]
  (let [msg (assoc msg :content (message/normalize-content (:content msg)))]
    (append-message! agent msg)
    (emit agent {:type :message-start :message msg})))

(defn flush-pending-custom-messages!
  "Append custom messages deferred while the agent was streaming, once the
   current turn's tool results are in the context (pi:
   _flushPendingCustomMessages — called at every turn end, before a new
   prompt, at the pre-settle boundary, and by the prompt's settle flush).
   Drains in a CAS loop, so a defer that lands mid-flush is still included
   instead of being lost."
  [agent]
  (loop []
    (when-let [msgs (seq (drain-queue! (:pending-custom agent) :all))]
      (doseq [msg msgs]
        (append-custom-message! agent msg))
      (recur))))

(defn inject-next-turn-messages!
  "Inject the custom messages queued for the next prompt alongside its user
   message, then clear the queue (pi: prompt() pushes _pendingNextTurnMessages
   after the user message and clears them). Each is persisted and recorded in
   this attempt's messages."
  [agent]
  (loop []
    (when-let [msgs (seq (drain-queue! (:pending-next-turn agent) :all))]
      (doseq [msg msgs]
        (record-run-message! agent (append-custom-message! agent msg)))
      (recur))))

(defn inject-queued-messages!
  "Drain one batch from QUEUE (per MODE) and inject it into the live
   context: strings become user messages; maps are custom messages (pi: the
   queues carry full messages — sendMessage queues custom ones there),
   persisted and recorded in this attempt's messages here, as the loop
   consumes them (pi: message_end persistence; the loop pushes a consumed
   queue message into newMessages). Emits :queue-update when anything was
   consumed; returns the number of messages injected."
  [agent queue mode]
  (let [msgs (drain-queue! queue mode)]
    (doseq [m msgs]
      (if (map? m)
        (record-run-message! agent (append-custom-message! agent m))
        (add-user-message! agent m)))
    (when (seq msgs)
      (emit agent {:type :queue-update
                   :steering @(:steering agent)
                   :follow-up @(:follow-up agent)}))
    (count msgs)))

(defn drain-next-queue!
  "Drain the queue the next low-level run should start from and inject its
   messages into the live context (pi: Agent.continue — with an assistant
   message last it drains the steering queue first and, when that is empty,
   the follow-up queue, running the drained messages as the next run's
   prompt). Each queue drains per its mode; returns the number of messages
   injected (0 when both queues are empty)."
  [agent]
  (let [cfg @(:cfg agent)
        [queue mode] (if (seq @(:steering agent))
                       [(:steering agent) (:steering-mode cfg)]
                       [(:follow-up agent) (:follow-up-mode cfg)])]
    (inject-queued-messages! agent queue mode)))

(defn peek-queued-messages
  "Preview the batch the loop would consume next, without draining anything:
   the steering queue's while it has messages, otherwise the follow-up
   queue's (pi: Agent.peekQueuedMessages — steering wins because the inner
   loop polls it first). Each batch honors that queue's mode, so
   :one-at-a-time previews a single message."
  [agent]
  (let [cfg @(:cfg agent)
        steering (queue-batch @(:steering agent) (:steering-mode cfg))]
    (if (seq steering)
      steering
      (queue-batch @(:follow-up agent) (:follow-up-mode cfg)))))

(defn refresh-context-from-session!
  "Rebuild the live context from the session projection — the canonical
   context every request is built from (pi: _refreshFinalizedContext). Both
   compaction and the append-only context edits land here, so the session
   stays the source of truth: raw history, usage totals and the UI replay
   are untouched. In-memory-only messages (add-context-message!, which never
   persists) are not in the session and are dropped by the rebuild."
  [agent]
  (when-let [sess (:session agent)]
    (reset! (:messages agent)
            (message/drop-incomplete-tool-calls (session/build-context-messages sess)))))

(defn replace-context!
  "Replace the in-memory conversation, rebuild the session file to match, and
   emit :context-replaced so the UI can mirror the new context
   (pi: prepareNextTurnWithContext context replacement)."
  [agent messages]
  (let [msgs (message/drop-incomplete-tool-calls (vec messages))]
    (reset! (:messages agent) msgs)
    (when-let [sess (:session agent)]
      ;; Rebuild the session as a fresh linear branch mirroring the new
      ;; context — atomic (temp file + rename) so a crash mid-write can't
      ;; corrupt the file; serialized so a concurrent append (bash result)
      ;; can't interleave with the rewrite.
      (session/replace-entries! sess msgs))
    (emit agent {:type :context-replaced :messages msgs})))

(defn get-context [agent]
  @(:messages agent))

(defn restore-session-context!
  "Rebuild the agent's in-memory context from the session projection (pi: the
   session is the source of truth — buildSessionContext). build-context walks
   root→leaf through the latest compaction; compaction entries keep their roles
   in the rebuilt messages (pi: compactionSummary AgentMessage; convertToLlm
   wraps them at the wire), :info/:session_info are metadata and excluded, and
   the append-only context edits (append-context-edit!) apply — an omitted
   message is dropped, a rewritten one carries its replacement. Messages only —
   like pi's buildSessionContext consumers, the agent's model/thinking are left
   untouched here; the session-derived settings are applied on session load via
   apply-session-settings! (pi: sdk.ts createAgentSession restore logic). No-op
   without a session. Used when a session is resumed/continued (and on tree
   navigation / fork / clone, which rebuild the context without touching the
   model/thinking)."
  [agent]
  (refresh-context-from-session! agent))

(defn append-context-edit!
  "Append an append-only edit to one earlier entry's contribution to model
   context (pi: appendContextEdit): a nil REPLACEMENT omits TARGET-ID from
   every future provider context, {:content string-or-blocks} rewrites its
   content. The session keeps the raw entry — usage totals, replay and the UI
   are untouched — while the live context is rebuilt from the projection so the
   next request already sees the change (pi: _refreshFinalizedContext). Returns
   the appended :context-edit entry.

   TARGET-ID must exist, lie on the active branch, and be a message entry
   contributing editable model content (:user, :assistant, :tool, :bash,
   :custom-message); otherwise this throws (see
   kmet.app.session.core/append-context-edit!). Throws {:type :no-session} without a
   session. Nothing is emitted: the edit changes the model projection only,
   and the UI deliberately keeps rendering the raw conversation (unlike
   :context-replaced, which makes the UI mirror a new message list)."
  [agent target-id replacement]
  (if-let [sess (:session agent)]
    (let [entry (session/append-context-edit! sess target-id replacement)]
      (refresh-context-from-session! agent)
      entry)
    (throw (ex-info "No session to append a context edit to"
                    {:type :no-session :target-id target-id}))))

(defn apply-session-settings!
  "Apply the session-derived model/thinking to the agent state (pi: sdk.ts
   createAgentSession — the session restores its settings when loaded via
   resume/continue; tree navigation, fork and clone never touch them). Only
   recorded settings are applied:
   - model: only when it resolves to an authenticated model (pi: getModel +
     hasConfiguredAuth); otherwise the current model stays (pi falls back to
     the settings default — kmet's current model IS that default).
   - thinking: only when a :thinking-level-change entry is on the branch;
     without one the current level stays (pi: hasThinkingEntry guard — the
     settings default is kept, not pi's unrecorded \"off\" default).
   Returns true when anything changed."
  [agent]
  (when-let [sess (:session agent)]
    (let [{:keys [thinking-level model provider]}
          (session/derive-context-settings sess)
          authenticated-model? (some #(and (= provider (:provider %))
                                           (= model (:id %)))
                                     (models/get-available))
          thinking-recorded? (some #(= :thinking-level-change (:role %))
                                   (session/get-branch sess))
          changed (volatile! false)]
      (when authenticated-model?
        (reset! (:model agent) model)
        (reset! (:provider agent) provider)
        (vreset! changed true))
      (when thinking-recorded?
        ;; Clamp the restored thinking level to the current model's capabilities
        ;; (only for reasoning models; non-reasoning models keep the value as-is)
        (let [model-rec (models/get-model @(:provider agent) @(:model agent))
              clamped (if (:reasoning model-rec)
                        (models/clamp-thinking-level model-rec thinking-level)
                        thinking-level)]
          (reset! (:thinking agent) clamped))
        (vreset! changed true))
      @changed)))

(defn set-model!
  "Set the active model from a Model record (the provider follows the
   record), emitting :model-select with the resolved records and persisting
   a :model-change session entry (pi: setModel → appendModelChange). A call
   selecting the current provider/id is a no-op (no entry, no event); nil is
   ignored."
  [agent model]
  (when model
    (let [previous (models/get-model @(:provider agent) @(:model agent))]
      (when-not (and (= (:provider model) @(:provider agent))
                     (= (:id model) @(:model agent)))
        (reset! (:provider agent) (:provider model))
        (reset! (:model agent) (:id model))
        (when-let [sess (:session agent)]
          (session/append-model-change! sess (:provider model) (:id model)))
        (emit agent {:type :model-select
                     :model model
                     :previous-model previous
                     :source :set})))))

(defn set-scoped-models!
  "Set the session scoped model list used by cycle-model! (pi:
   session.setScopedModels — the list holds \"provider/id\" full ids; empty
   = no scoping, cycle over all available models). Duplicate entries are
   dropped (order-preserving): cycling steps one entry at a time, so a
   duplicate would stall it."
  [agent models]
  (reset! (:scoped-models agent) (vec (distinct models))))

(defn init-scoped-models!
  "Seed the session scoped model list from the config at startup (pi:
   parsed.models ?? settingsManager.getEnabledModels → resolveModelScope at
   runtime creation): CLI/config :models patterns when set, else the settings
   :enabled-models patterns. Patterns resolve against the catalog; unresolved
   ones print a warning to stderr and are skipped (pi: no-match diagnostics).
   Nothing set leaves the list empty — cycling falls back to all available
   models and /model shows no scope toggle. Returns AGENT."
  [agent config]
  (when-let [patterns (or (seq (:models config))
                          (seq (cfg/get-enabled-models config)))]
    (let [{:keys [models warnings]}
          (resolver/resolve-model-scope-models patterns (models/get-models))]
      (doseq [w warnings]
        (binding [*out* *err*] (println "Warning:" w)))
      (set-scoped-models!
       agent (mapv (fn [m] (str (name (:provider m)) "/" (:id m))) models))))
  agent)

(defn set-block-images!
  "Block images from provider calls live (pi: setBlockImages) — the next
   request strips every image block (see
   kmet.app.loop.message/block-message-images); the transcript and the
   stored session keep theirs."
  [agent blocked?]
  (swap! (:cfg agent) assoc :block-images (boolean blocked?)))

(defn set-auto-compact!
  "Toggle proactive compaction live (pi: setAutoCompact); overflow recovery
   is unaffected."
  [agent enabled?]
  (swap! (:cfg agent) assoc :auto-compact (boolean enabled?)))

(defn set-compactor!
  "Select the context compactor live (:llm or :vcc); the next compaction
   reads it."
  [agent compactor]
  (when-not (contains? #{:llm :vcc} compactor)
    (throw (ex-info (str "Unknown compactor: " (pr-str compactor))
                    {:type :invalid-compactor :compactor compactor})))
  (swap! (:cfg agent) assoc :compactor compactor))

(defn set-http-idle-timeout-ms!
  "Set the SSE idle timeout live (pi: setHttpIdleTimeoutMs); 0 disables."
  [agent ms]
  (swap! (:cfg agent) assoc :http-idle-timeout-ms (long ms)))

(defn set-http-total-timeout-ms!
  "Set the whole-request total deadline live; nil follows the idle timeout,
   while zero disables the total deadline without changing the idle timeout."
  [agent ms]
  (swap! (:cfg agent) assoc :http-total-timeout-ms (some-> ms long)))

(declare switch-thinking-level set-thinking-level!)

(defn- scoped-model-entries
  "Resolve scoped-list entries to available Model records (pi
   _cycleScopedModel — filtered to the available snapshot; entries with no
   auth drop out). Bare ids resolve against CURRENT-PROVIDER first."
  [entries current-provider]
  (let [available (set (map (fn [m] [(name (:provider m)) (:id m)])
                            (models/get-available)))]
    (into []
          (keep (fn [entry]
                  (let [m (resolver/resolve-scoped-model entry current-provider)]
                    (when (and m (contains? available [(name (:provider m)) (:id m)])) m))))
          entries)))

(defn cycle-model!
  "Cycle to the next/previous model in the scoped model list (pi: cycleModel
   → _cycleScopedModel / _cycleAvailableModel; kmet deviation — thinking
   follows the switch-thinking-level rank rule instead of pi's keep-with-
   clamp). The session scoped list (set via /scoped-models, seeded from
   config :models / settings :enabled-models) is used when non-empty;
   otherwise all available models cycle. Entries are filtered to
   authenticated models; a scoped entry may switch the provider. Returns the
   new model id, or nil when fewer than two models are available."
  [agent direction]
  (let [current-provider @(:provider agent)
        scoped (or (seq @(:scoped-models agent))
                   (mapv (fn [m] (str (name (:provider m)) "/" (:id m)))
                         (models/get-available)))
        models (scoped-model-entries scoped current-provider)]
    (when (> (count models) 1)
      (let [current [(name @(:provider agent)) @(:model agent)]
            idx (or (first (keep-indexed (fn [i m]
                                           (when (= current [(name (:provider m)) (:id m)])
                                             i))
                                         models))
                    -1)
            previous @(:model agent)
            next (nth models (mod (+ idx direction) (count models)))
            old-model (models/get-model current-provider previous)
            new-thinking (switch-thinking-level old-model next @(:thinking agent) nil)]
        (reset! (:provider agent) (:provider next))
        (reset! (:model agent) (:id next))
        (when-let [sess (:session agent)]
          (session/append-model-change! sess (:provider next) (:id next)))
        (set-thinking-level! agent new-thinking)
        (emit agent {:type :model-select
                     :model next
                     :previous-model old-model
                     :source :cycle})
        (:id next)))))

(defn set-thinking-level!
  "Set the thinking level, persisting a :thinking-level-change session entry
   only when the level actually changes (pi: setThinkingLevel — only
   persisted on change) and emitting :thinking-level-select with both
   levels (pi ThinkingLevelSelectEvent)."
  [agent level]
  (when-not (= level @(:thinking agent))
    (let [previous @(:thinking agent)]
      (reset! (:thinking agent) level)
      (when-let [sess (:session agent)]
        (session/append-thinking-level-change! sess level))
      (emit agent {:type :thinking-level-select
                   :level level
                   :previous-level previous}))))

(defn cycle-thinking-level!
  "Advance the thinking level through the current model's supported levels
   (pi: session.cycleThinkingLevel), applying it via set-thinking-level! and
   returning the new level. Returns nil when the model offers fewer than
   two levels (pi: the command/action surfaces a status instead)."
  [agent]
  (let [model (models/get-model @(:provider agent) @(:model agent))
        levels (if model (models/get-supported-thinking-levels model) [:off])]
    (when (> (count levels) 1)
      (let [current @(:thinking agent)
            idx (or (first (keep-indexed (fn [i l] (when (= l current) i)) levels))
                    0)
            next-level (nth levels (mod (inc idx) (count levels)))]
        (set-thinking-level! agent next-level)
        next-level))))

(defn switch-thinking-level
  "Thinking level when switching OLD-MODEL → NEW-MODEL (kmet-specific rule;
   the rank mapping is a deliberate deviation from pi's keep-with-clamp):
   the current level's rank among the old model's supported thinking levels
   (highest = 1) maps to the same rank on the new model, clamped to the new
   model's level count — an old highest stays the new highest, the old
   second-highest becomes the new second-highest, and so on. With thinking
   :off, a reasoning NEW-MODEL jumps to its highest level (pi parity); a
   non-reasoning one stays :off. EXPLICIT-LEVEL wins when given (clamped to
   the new model). Levels the old model can't express are clamped to its
   range first; when there is no position to preserve (non-reasoning/unknown
   old model), falls back to clamping CURRENT-LEVEL to the new model."
  [old-model new-model current-level explicit-level]
  (cond
    explicit-level (models/clamp-thinking-level new-model explicit-level)

    (= current-level :off)
    (if (:reasoning new-model)
      (last (models/get-supported-thinking-levels new-model))
      :off)

    :else
    (let [old-think (vec (remove #{:off} (models/get-supported-thinking-levels old-model)))
          new-think (vec (remove #{:off} (models/get-supported-thinking-levels new-model)))
          old-effective (when (seq old-think)
                          (models/clamp-thinking-level old-model current-level))
          i (when old-effective
              (first (keep-indexed (fn [j l] (when (= l old-effective) j)) old-think)))]
      (if (and i (seq new-think))
        (let [rank (- (count old-think) i)                ;; 1 = highest
              new-i (max 0 (min (dec (count new-think))
                                (- (count new-think) rank)))]
          (nth new-think new-i))
        (models/clamp-thinking-level new-model current-level)))))

(defn set-run-signal!
  "Set the run's cancel signal (true cancels; the next prompt resets it).
   The driver and a manual compaction share this setter so no module writes
   the field directly."
  [agent signal?]
  (reset! (:signal agent) (boolean signal?)))

(defn- enqueue!
  "Queue TEXT on AGENT's :steering / :follow-up queue (QUEUE-KEY) and emit
   the queue-update snapshot — both queues ride every emit. Returns nil."
  [agent queue-key text]
  (swap! (get agent queue-key) conj text)
  (emit agent {:type :queue-update
               :steering @(:steering agent)
               :follow-up @(:follow-up agent)})
  nil)

(defn steer!
  "Queue a user message for mid-turn injection.
   The agent loop polls the steering queue between turns (after tool results,
   before the next LLM call) and injects queued messages into the context.
   A message map is injected as a custom message (pi: the queues carry full
   messages — sendMessage queues custom ones there)."
  [agent text]
  (enqueue! agent :steering text))

(defn follow-up!
  "Queue a user message to be processed after the current run settles.
   The outer loop drains the follow-up queue when the inner loop finishes and
   continues the run with the queued messages. A message map is injected as a
   custom message (see steer!)."
  [agent text]
  (enqueue! agent :follow-up text))

(defn clear-queues!
  "Drop all pending steering and follow-up messages. REASON, when given, is
   carried on the :queue-update as :reason — cancel-turn passes :aborted so
   a headless consumer can tell a dropped queue from one the loop drained
   (a drain that delivered everything also reports empty queues)."
  ([agent] (clear-queues! agent nil))
  ([agent reason]
   (reset! (:steering agent) [])
   (reset! (:follow-up agent) [])
   (emit agent (cond-> {:type :queue-update :steering [] :follow-up []}
                 reason (assoc :reason reason)))
   nil))

(defn queued-messages
  "Return {:steering [...] :follow-up [...]} of currently queued messages."
  [agent]
  {:steering @(:steering agent)
   :follow-up @(:follow-up agent)})

(defn has-queued-messages?
  "True if either queue has pending messages."
  [agent]
  (or (seq @(:steering agent))
      (seq @(:follow-up agent))))

(defn defer-custom-message!
  "Defer a custom message sent while the agent is streaming: appending now
   would put it between an assistant tool call and its result (pi:
   _pendingCustomMessages). Nothing is persisted or emitted until the flush,
   which lands the message once the turn's tool results are in the context
   (see flush-pending-custom-messages!)."
  [agent msg]
  (swap! (:pending-custom agent) conj msg)
  nil)

(defn queue-next-turn-message!
  "Queue a custom message that is injected with the next prompt rather than
   the current turn (pi: deliverAs \"nextTurn\" → _pendingNextTurnMessages).
   It never triggers a turn and never joins the steering/follow-up queues."
  [agent msg]
  (swap! (:pending-next-turn agent) conj msg)
  nil)

(def queue-batch-modes
  "The modes :steering-mode / :follow-up-mode accept (pi: queue batch
   modes)."
  #{:all :one-at-a-time})

(defn- set-queue-batch-mode!
  [agent k mode]
  (when-not (contains? queue-batch-modes mode)
    (throw (ex-info (str "Unknown queue mode: " (pr-str mode))
                    {:type :invalid-mode :mode mode})))
  (swap! (:cfg agent) assoc k mode))

(defn set-steering-mode!
  "Set how many queued steering messages one injection delivers (pi:
   setSteeringMode): :all drains the queue, :one-at-a-time delivers the
   oldest. Live — the next drain reads the new value. Persisting belongs to
   the caller (the /settings row saves it; the RPC command is
   session-scoped)."
  [agent mode]
  (set-queue-batch-mode! agent :steering-mode mode))

(defn set-follow-up-mode!
  "Set how many queued follow-up messages one drain delivers (pi:
   setFollowUpMode): :all drains, :one-at-a-time delivers the oldest.
   Live, like set-steering-mode!."
  [agent mode]
  (set-queue-batch-mode! agent :follow-up-mode mode))
