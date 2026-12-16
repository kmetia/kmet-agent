(ns kmet.ui.tui.interactive.turn
  "Turn lifecycle for the interactive mode: the agent event handlers,
   the submit/cancel/queue paths, the compaction-queue display, and the
   terminal-progress indicator (pi: session.prompt input events, agent
   event handlers, flushCompactionQueue). The agent handle owns the run, the
   submission chain and the compaction queue (landing 8); this namespace
   keeps the UI reactions."
  (:require [clojure.string :as str]
            [kmet.app.debug :as debug]
            [kmet.app.config :as cfg]
            [kmet.app.session.core :as session]
            [kmet.tui.core :as tui]
            [kmet.tui.keybindings :as tui-kb]
            [kmet.tui.theme :as th]
            [kmet.tui.terminal :as term]
            [kmet.tui.components.container :as container]
            [kmet.ui.client :as runtime]
            [kmet.ui.tui.chat-history :as chat-history]
            [kmet.ui.tui.bash-execution :as be]
            [kmet.app.tools.bash-executor :as bash-exec]
            [kmet.app.tools.bash :as bash-tool]
            [kmet.app.tools.util :as tools-util]
            [kmet.app.extensions.core :as extensions]
            [kmet.app.commands :as commands]
            [kmet.app.keybindings :as app-kb]
            [kmet.ui.tui.interactive.state :as state]
            [kmet.ui.tui.interactive.status :as status]))

;; Forward reference inside this namespace (the turn teardown path).
(declare heal-stale-scrollback-when-idle!)

;; ─── Compaction queue + turn progress ───────

(defn compaction-status-message
  "Pi: CompactionStatusIndicator label — reason-specific, with the cancel
   hint (escape aborts compaction)."
  [reason]
  (let [cancel (str " (" (status/fmt-key-display (app-kb/key-text "app.interrupt"))
                    " to cancel)")]
    (case reason
      :manual (str "Compacting context" cancel)
      :overflow (str "Context overflow detected, auto-compacting" cancel)
      (str "Auto-compacting" cancel))))

(defn set-terminal-progress!
  "Show/clear the OSC 9;4 terminal progress indicator. Activation is gated
   on the show-terminal-progress setting (pi: showTerminalProgress —
   getShowTerminalProgress gates setProgress; default off); the CLEAR always
   passes: pi gates both ends, so disabling the setting mid-turn leaves its
   keepalive interval asserting the indicator forever — kmet cancels it on
   the turn end regardless (the terminal's clear is a no-op when nothing is
   active; see kmet.tui.terminal/apply-progress!)."
  [cs active?]
  (when cs
    (when-let [term (some-> cs :tui :terminal deref)]
      (when (or (not active?)
                (cfg/get-show-terminal-progress (runtime/config (:engine cs))))
        (term/set-progress! term active?)))))

;; ─── Agent response handler ────────────────────────────────────────────────

(defn on-agent-text
  "Called for each text delta from the LLM during streaming. A pure data
   append: the swap hits the message map's text atom (shared with the
   assistant component), whose track! watch invalidates the cache and
   schedules the frame (§3.4). Before the placeholder's first render the
   anim timer (started at turn start) provides frames — no manual poke
   needed here."
  [cs text]
  (try
    (chat-history/chat-history-append-streaming-text! (:chat-history cs) text)
    (catch Exception e
      (debug/log "on-agent-text callback: " e)
      (binding [*out* *err*] (println "on-agent-text error:" (ex-message e) (.getClass e))))))

(defn on-agent-thinking
  "Called for each thinking/reasoning delta from the LLM during streaming
   (pure data append — see on-agent-text)."
  [cs text]
  (try
    (chat-history/chat-history-append-thinking-text! (:chat-history cs) text)
    (catch Exception e
      (debug/log "on-agent-thinking callback: " e)
      (binding [*out* *err*] (println "on-agent-thinking error:" (ex-message e) (.getClass e))))))

(defn on-agent-done
  "Called when the loop settles a turn (`:agent-settled`): completed, or
   aborted by a cancel this front end did not run itself.
   The run has already settled its turn flag by now — a handle's settle
   callback runs before :agent-settled is emitted, and the legacy prompt! wrapper
   clears it before the front end's callbacks — so a background status
   completion (share, branch summary: status/release-background-status!)
   racing this teardown sees the turn over and its post-revival re-check stops
   it; the teardown never writes the flag, which belongs to the run. Finalize
   streaming FIRST (captures thinking text), then clear thinking. Session
   persistence is handled by the agent loop internally."
  [cs]
  (try
    (status/stop-anim-timer! cs)
    (status/clear-status-indicator! cs)
    (chat-history/chat-history-finalize-streaming! (:chat-history cs))
    (chat-history/chat-history-finalize-thinking! (:chat-history cs))
    ;; Heal stale above-window scrollback now that the turn has ended: the turn
    ;; itself produced the stale lines (tool output and streamed text that
    ;; changed above the window), and the document is bottom-pinned with the
    ;; user watching its end, so the rebuild's ESC[3J viewport jump lands on
    ;; the turn transition. Gated on streaming-free — a user `!` bash command
    ;; or a compaction may still be live — and a no-op unless dirty.
    (heal-stale-scrollback-when-idle! cs)
    (state/update-footer! cs)
    (tui/tui-request-render (:tui cs))
    (debug/log "agent turn settled")
    (catch Exception e
      (debug/log "on-agent-done callback: " e)
      (binding [*out* *err*] (println "on-agent-done error:" (ex-message e) (.getClass e))))))

(defn on-agent-error
  "Called when an error occurs during the agent turn (the loop's :error event,
   which it emits before settling; the run's flag is already settled — see
   on-agent-done)."
  [cs error-msg]
  (try
    (status/stop-anim-timer! cs)
    (status/clear-status-indicator! cs)
    ;; If streaming placeholder is still empty, remove it
    ;; so we don't get a blank assistant entry before the error message.
    ;; Removed by identity — a consumed steering/follow-up message or a
    ;; tool execution can sit after the placeholder, and popping the last
    ;; entry would delete that message instead (pi: agent_end removes the
    ;; streamingComponent by reference).
    (let [ch (:chat-history cs)]
      (if (and @(:streaming-atom ch)
               (chat-history/chat-history-streaming-empty? ch))
        (chat-history/chat-history-remove-streaming-placeholder! ch)
        (do (chat-history/chat-history-finalize-streaming! ch)
            (chat-history/chat-history-finalize-thinking! ch))))
    (chat-history/chat-history-add-message! (:chat-history cs)
                                            {:role :assistant :content (th/fg th/dark-theme :error (str "Error: " error-msg))})
    ;; A failed turn still produced above-window changes while streaming, so
    ;; heal here too (gated on streaming-free; no-op unless dirty).
    (heal-stale-scrollback-when-idle! cs)
    (state/update-footer! cs)
    (tui/tui-request-render (:tui cs))
    (debug/log "agent turn error: " error-msg)
    (catch Exception e
      (debug/log "on-agent-error callback: " e)
      (binding [*out* *err*] (println "on-agent-error error:" (ex-message e) (.getClass e))))))

;; ─── Submit handler ────────────────────────────────────────────────────────

(defn- record-bash-result!
  "Record RESULT in the session the command started in: the live agent while
   its branch is unchanged, else the captured outgoing session's log. A result
   whose branch moved is dropped rather than written to the wrong branch."
  [cs bash-session bash-leaf command result exclude-from-context?]
  (if (runtime/remote? (:engine cs))
    ;; The server owns the session log; never append to the local shadow.
    (runtime/add-bash-result! (:engine cs) command result exclude-from-context?)
    (let [live (runtime/live-session (:engine cs))]
      (cond
        (nil? bash-session)
        (runtime/add-bash-result! (:engine cs) command result exclude-from-context?)

        (not (identical? bash-session live))
        (session/record-bash-result! bash-session command result
                                     exclude-from-context?)

        (= bash-leaf (some-> live :leaf-id deref))
        (runtime/add-bash-result! (:engine cs) command result exclude-from-context?)

        :else
        (debug/log "bash result dropped after a branch move: " command)))))

(defn- bash-pending?
  "True while the last bash future has not completed, including after a
   cancel dropped the running flag but the executor is still unwinding."
  [cs]
  (when-let [f (some-> (:bash-future cs) deref)]
    (not (realized? f))))

(defn- handle-bash-command
  "Execute a ! or !! bash command.
   !! → exclude-from-context (output not sent to LLM)
   !  → normal execution (output goes to LLM context)
   Pi: handleBashCommand() in interactive-mode.ts. Returns the background
   future so the caller can settle it before a branch move."
  [cs command exclude-from-context?]
  (debug/log "bash command: " command " (exclude-context: " exclude-from-context? ")")

  (if (or @(:bash-running? cs) (bash-pending? cs))
    (do
      (debug/log "bash: already running, ignoring")
      (chat-history/show-warning! (:chat-history cs)
                                  "A bash command is already running. Press Escape to cancel it first."))
    (do
      (reset! (:bash-signal cs) false)
      (reset! (:bash-running? cs) true)

      ;; Create the UI component
      ;; no :theme — the component subscribes to ui.subs/theme-sub (Stage 5)
      (let [bash-session (runtime/live-session (:engine cs))
            bash-leaf (some-> bash-session :leaf-id deref)
            bash-comp (be/make-bash-execution
                       :command command
                       :exclude-from-context? exclude-from-context?
                       ;; link to the chat-wide expansion toggle so ctrl+o
                       ;; reaches live bash executions too (reactive read)
                       :tools-expanded-atom (:tools-expanded-atom (:chat-history cs)))
            ;; ── The shell this command runs with ────────────────────────
            ;; The agent's own :shell value (the settings it was created
            ;; with). Passed to the executor explicitly because the command
            ;; runs in a future, which conveys no dynamic bindings, and bound
            ;; around the user-bash emit so an extension handler's bash sees
            ;; the same shell (docs/architecture.md § Service catalog).
            shell (runtime/shell (:engine cs))

            ;; ── Build session env (pi: resolveSpawnContext) ─────────────
            session-env
            (bash-tool/session-env {:session (runtime/session (:engine cs))
                                    :provider (runtime/provider (:engine cs))
                                    :model (runtime/model (:engine cs))
                                    :thinking-level (runtime/thinking-level (:engine cs))})

            ;; ── Emit user-bash event for extensions (pi: emitUserBash) ──
            ;; Bind the ! cancel signal so extension handlers reacting to
            ;; user-bash can run cancellable bash via execute-tool, and the
            ;; session-env thunk so their bash tools see the same KMET_*
            ;; metadata as the ! command itself (pi: the execute ctx).
            _ (binding [bash-tool/*cancel-signal* (:bash-signal cs)
                        bash-tool/*shell* shell
                        bash-tool/*session-env-fn* (constantly session-env)
                        ;; relative paths in extension bash/tool calls resolve
                        ;; against the runtime cwd, as in an agent run
                        tools-util/*cwd* (state/runtime-cwd cs)]
                (runtime/emit! (:engine cs)
                               {:type :user-bash
                                :command command
                                :exclude-from-context? exclude-from-context?
                                :cwd (state/runtime-cwd cs)}))

            ;; ── Spawn hook (pi: BashSpawnHook) — extensions can modify command ──
            spawn-hook nil]

        ;; Add to chat (or pending container if agent is streaming)
        ;; Pi: pendingMessagesContainer sits between chat and footer
        (if (runtime/turn-running? (:engine cs))
          (do
            (container/container-add-child (:pending-messages-container cs) bash-comp)
            (swap! (:pending-bash-components cs) conj bash-comp))
          (chat-history/chat-history-add-message! (:chat-history cs)
                                                  {:role :bash :command command
                                                   :component bash-comp}))

        (state/update-footer! cs)
        (tui/tui-request-render (:tui cs))

        ;; Execute in background
        (future
          (try
            (let [result (bash-exec/execute-bash
                          {:command command
                           :cwd (state/runtime-cwd cs)
                           :env session-env
                           :shell-path (:shell-path shell)
                           :command-prefix (:command-prefix shell)
                           :on-chunk (fn [chunk]
                                       ;; pure data append: the component's
                                       ;; track! watch schedules the frame
                                       ;; (§3.4); the mount frame above has
                                       ;; installed the watches
                                       (be/bash-execution-append-output!
                                        bash-comp chunk))
                           :signal (:bash-signal cs)
                           :spawn-hook spawn-hook
                           :timeout 300})
                  {:keys [exit-code cancelled truncated full-output-path]} result]
              (debug/log "bash done: exit=" exit-code " cancelled=" cancelled " truncated=" truncated)

              ;; Mark complete on component (pi: truncation metadata from the executor)
              (be/bash-execution-set-complete! bash-comp exit-code cancelled
                                               :truncation (:truncation result)
                                               :full-output-path full-output-path)

              ;; Record in context + session — deferred while the agent is
              ;; streaming so tool_use/tool_result ordering is preserved
              ;; (pi: recordBashResult queues pending bash messages, flushed
              ;; by run-agent-turn once the run settles)
              (record-bash-result! cs bash-session bash-leaf command result
                                   exclude-from-context?)

              ;; Move pending bash from pending container to chat (pi: pendingMessagesContainer)
              (when (runtime/turn-running? (:engine cs))
                (let [pending (:pending-bash-components cs)]
                  (when (seq @pending)
                    (doseq [comp @pending]
                      (container/container-remove-child (:pending-messages-container cs) comp)
                      (chat-history/chat-history-add-message! (:chat-history cs)
                                                              {:role :bash :command command :component comp}))
                    (reset! pending []))))

              (reset! (:bash-running? cs) false)
              (state/update-footer! cs)
              (tui/tui-request-render (:tui cs)))

            (catch Exception e
              (let [err-msg (or (ex-message e) "Unknown error")]
                (debug/log "bash command error: " e)
                (be/bash-execution-set-complete! bash-comp nil false)
                (chat-history/show-error! (:chat-history cs) err-msg)
                (reset! (:bash-running? cs) false)
                (state/update-footer! cs)
                (tui/tui-request-render (:tui cs))))))))))

;; ─── Message submission (pi: session.prompt input event + agent run) ──────

(defn- streaming-free?
  "True when nothing is streaming — no agent turn, bash command, or
   compaction in flight. The only moments where the destructive clearing
   full redraw (ESC[3J) may be emitted: landing one mid-stream yanks the
   viewport, which is the scroll-to-top bug."
  [cs]
  (and (not (runtime/turn-running? (:engine cs)))
       (not @(:bash-running? cs))
       (not (runtime/compacting? (:engine cs)))))

(defn heal-stale-scrollback-when-idle!
  "Heal a stale above-window scrollback when the app is streaming-free (see
   streaming-free?) — at the end of a turn (on-agent-done / on-agent-error /
   handle-cancel) and on idle user input. All bring the destructively-clearing
   ESC[3J rebuild to a boundary where nothing is streaming, so its viewport
   jump lands on a screen transition instead of mid-stream (the scroll-to-top
   bug). The idle-input trigger also covers input that never starts a turn
   (slash/bash commands, text typed then cancelled), which would otherwise
   leave stale lines until the next turn. The TUI latches the request and
   checks the dirt after its next frame — including one follow-up settle
   frame for a renderer that corrects its state mid-render, e.g. a tool
   result's preview correction (see kmet.tui.core/tui-heal-scrollback!), so a
   heal racing the frame that records the dirt — the fast-tool case, where
   the tool's final render and the heal land in the same instant — still
   fires instead of leaving the stale scrollback until the next keystroke."
  [cs]
  (when (streaming-free? cs)
    (tui/tui-heal-scrollback! (:tui cs))))

(defn global-quit-listener
  "Build the TUI input listener for the global quit shortcut (app.quit,
   ctrl+q by default). The listener chain runs before the overlay modality
   guard and focus dispatch, so the shortcut quits from anywhere — the
   editor, a selector, a dialog — and consumes the event so neither the
   focused component nor an extension shortcut sees the key. The binding
   is resolved per event through the global manager, so keybindings.edn
   overrides apply (and /reload moves the shortcut live)."
  [t]
  (fn [data]
    (when (tui-kb/matches-key (tui-kb/get-global-keybindings) data "app.quit")
      (tui/tui-stop t)
      {:consume true})))

(defn request-global-reflow-render!
  "Request a render after a global reflow — a discrete toggle that
   re-renders many messages at once (tool expansion, thinking visibility,
   the extension set-tools-expanded API). The first changed line is then an
   early message, above the window, so an ordinary diff would clamp: the
   window repaints correctly but the scrolled-off scrollback keeps the
   pre-reflow content — stale for as long as the turn streams. These are
   explicit user actions (the shrinking direction of the same toggle is
   already rebuilt by the shrink-above-window fallback), so force the
   clearing full redraw: the scrollback is rebuilt immediately.
   Automatic above-window changes — streaming text, tool output updates —
   still clamp and mark the scrollback dirty for a later heal; only an
   explicit reflow asks for the clear."
  [cs]
  (tui/tui-request-render (:tui cs) true))

(defn start-agent-run!
  "Start an agent run: hand the prompt to the handle (the one start-or-queue
   rule) and let the loop's events present it — the working indicator and
   animation timer come up on :agent-start, streaming text and thinking on
   :message-update, and the teardown on :agent-settled (pi: message_start →
   addMessageToChat / new streaming component). The user message and the
   assistant streaming placeholder are created from :message-start, so the
   initial prompt and consumed steering/follow-up messages all land in the
   chat at the same lifecycle point.
   MESSAGE — optional initial user message; when nil the run continues on the
   existing context without adding a message (the /continue path, where the
   last entry is an unanswered user message or a dangling tool result the
   model must pick up)."
  [cs & [message]]
  (if message
    (runtime/send-next-turn! (:engine cs) message)
    (runtime/continue-run! (:engine cs))))

(defn- submit-through-runtime!
  "Send TEXT through the runtime's submission chain (input hooks, skill/
   template expansion, steer-or-start) and record what the front end did:
   the submitted text lands in the active editor's history (pi:
   editor.addToHistory on submit — see HISTORY? below) and the pending
   display/footer refresh. HISTORY? is false for the unknown-slash-command
   fall-through, which the pre-step-3 path never recorded (only regular
   messages, steers and follow-ups did). Returns the runtime's action
   keyword (:handled | :started | :steered | :compaction-queued)."
  [cs text opts]
  (let [{:keys [action] submitted-text :text}
        (runtime/submit! (:engine cs) text opts)]
    (when (not= :handled action)
      (when-not (false? (:history? opts))
        (tui/editor-add-to-history! @(:current-editor-atom cs) (or submitted-text text)))
      (status/update-pending-messages! cs)
      (state/update-footer! cs)
      (tui/tui-request-render (:tui cs)))
    action))

(defn- queue-compaction-message!
  "Queue a message typed during compaction in the handle's queue and refresh
   the pending display (pi: queueCompactionMessage →
   updatePendingMessagesDisplay — the front end display reads the queue
   back through runtime/compaction-queued, so without the refresh a
   message queued during compaction stays invisible until the next
   queue/message event)."
  [cs text mode]
  (runtime/queue-compaction-message! (:engine cs) text mode)
  (status/update-pending-messages! cs))

(defn interactive-command-ui
  "The interactive command-UI value (ctx :ui): the shared capabilities the
   engine-portable builtins use — :message, :info (fn [label content]),
   :warning, :status, :notify, :set-title (fn []) — plus :state, the
   CoreState the mode's own view-bound handlers read."
  [cs]
  (let [chat (:chat-history cs)
        tui (:tui cs)]
    {:state cs
     :message #(chat-history/chat-history-add-message! chat {:role :assistant :content %})
     :info #(chat-history/chat-history-add-message! chat {:role :info :label %1 :content %2})
     :warning #(chat-history/show-warning! chat %)
     :status #(chat-history/chat-history-show-status! chat %)
     :notify #(tui/tui-flash! tui %)
     :set-title #(state/update-terminal-title! cs)}))

(defn command-context
  "The slash-command handler context: :runtime is the engine handle, :ui the
   front end's command-UI value (interactive-command-ui), :frontend the
   front-end kind, and :remote the client operations a remote handle answers
   without a local agent."
  [cs]
  (let [engine (:engine cs)
        engine (if (and (runtime/client-attached? engine)
                        (not (runtime/remote? engine)))
                 (assoc engine :request-compaction!
                        #(runtime/request-compaction! engine %1 %2))
                 engine)]
    {:runtime engine
     :ui (interactive-command-ui cs)
     :frontend :interactive
     :remote (when (runtime/remote? engine)
               {:continue! #(runtime/continue-run! engine)
                :turn-running? #(runtime/turn-running? engine)
                :compacting? #(runtime/compacting? engine)
                :empty-context? #(boolean (some-> (runtime/session engine)
                                                  session/get-branch
                                                  empty?))
                :session #(runtime/session engine)
                :set-session-name! #(runtime/set-session-name! engine %)
                :request-compaction! #(runtime/request-compaction! engine %1 %2)
                :export! #(runtime/export-session! engine %)
                :agent-ctx #(runtime/agent-ctx engine)})}))

(defn handle-submit [cs text]
  (let [trimmed (str/trim text)
        compacting? (runtime/compacting? (:engine cs))
        command (commands/parse-command-line trimmed)]
    (when (seq trimmed)
      (cond
        ;; Slash command; else skill command (/skill:name), prompt template
        ;; (/name), or fall through to the agent (pi: commands dispatch
        ;; first, then skill/template expansion). Only a single-line input
        ;; parses — a pasted block whose first line starts with / must not
        ;; dispatch (see commands/parse-command-line).
        command
        (let [{:keys [name args]} command]
          (if-let [c (commands/find-command name :interactive)]
            (do (if-let [eh (:extension-handler c)]
                  ;; extension commands receive the extension context
                  ;; (pi: handler(args, ctx)); builtins keep CoreState
                  (eh (extensions/build-extension-context) args)
                  ((:handler c) (command-context cs) args))
                (state/update-footer! cs))
            ;; pi: input hooks → skill command → prompt template → fall
            ;; through to the agent (unknown /cmd is sent as a message).
            ;; During compaction the raw text queues like a plain message —
            ;; the flush applies hooks + skill/template expansion at
            ;; delivery like a normal submit (pi: unknown commands fall
            ;; through to the compaction check and queue raw text).
            (if compacting?
              (do (tui/editor-add-to-history! @(:current-editor-atom cs) trimmed)
                  (queue-compaction-message! cs trimmed :steer))
              (submit-through-runtime! cs trimmed {:expand? true :history? false}))))

        ;; Bash command (! or !!) — single-line like slash commands
        (and (str/starts-with? trimmed "!")
             (commands/command-line? trimmed))
        (let [exclude-from-context? (str/starts-with? trimmed "!!")
              command (str/trim (subs trimmed (if exclude-from-context? 2 1)))]
          (when (seq command)
            (if (or @(:bash-running? cs) (bash-pending? cs))
              (do
                (chat-history/chat-history-add-message! (:chat-history cs)
                                                        {:role :assistant :content "A bash command is already running. Cancel it first."})
                ;; pi: keep the typed command — restore it into the editor
                ;; (the submit wiring cleared it before dispatch) so it can
                ;; be re-submitted once the running one is cancelled
                (tui/editor-set-text! @(:current-editor-atom cs) trimmed))
              (do
                (tui/editor-add-to-history! @(:current-editor-atom cs) trimmed)
                (reset! (:bash-future cs)
                        (handle-bash-command cs command exclude-from-context?))))))

        ;; Regular message — agent loop handles session persistence.
        ;; Input hooks (pi: input extension event) run first: a hook can
        ;; consume the input ({:action :handled}) or rewrite it
        ;; ({:action :transform :text ...}); :streaming-behavior tells hooks
        ;; whether the agent is running (input will be steered). Slash and
        ;; bash commands are native UI features and bypass the hooks.
        :else
        ;; Queue input during compaction (pi: onSubmit → isCompacting →
        ;; queueCompactionMessage(text, "steer") — addToHistory + queue;
        ;; extension commands and builtins already dispatched above, so
        ;; only plain messages land here). The compaction stage flushes
        ;; them once :compaction-end has been dispatched.
        (if compacting?
          (do (tui/editor-add-to-history! @(:current-editor-atom cs) trimmed)
              (queue-compaction-message! cs trimmed :steer))
          (submit-through-runtime! cs trimmed nil))))))

(defn queue-follow-up-text!
  "Queue TEXT as a follow-up, exactly like Alt+Enter would with the text
   in the editor (pi: followUp): during compaction extension commands
   execute immediately and everything else queues as a follow-up for after
   compaction; while the agent runs the text queues into the follow-up
   queue (processed after the run settles — drained by the run's outer
   loop); when idle it submits like a regular Enter. Shared by
   handle-follow-up (Alt+Enter) and the /followup command. Returns
   :executed | :compaction | :queued | :submitted."
  [cs text]
  (cond
    ;; Queue input during compaction (pi: handleFollowUp → isCompacting
    ;; → extension commands execute immediately via prompt(), everything
    ;; else queues as followUp).
    (runtime/compacting? (:engine cs))
    (if (runtime/extension-command? (:engine cs) text)
      (do (runtime/execute-extension-command! (:engine cs) text) :executed)
      (do (queue-compaction-message! cs text :follow-up) :compaction))

    (runtime/turn-running? (:engine cs))
    ;; Pi: handleFollowUp queues a follow-up (processed after the run
    ;; settles). Not added to the chat here — like steering, it appears
    ;; as a user message when the loop consumes it (:message-start,
    ;; pi: message_start → addMessageToChat).
    (do (runtime/send-next-turn! (:engine cs) text)
        (status/update-pending-messages! cs)
        :queued)

    :else
    (do (handle-submit cs text) :submitted)))

(defn handle-follow-up
  "Pi: handleFollowUp — Alt+Enter. While the agent is running, queue the
   editor text as a follow-up (processed after the run settles); when idle,
   submit like regular Enter."
  [cs]
  (let [ed @(:current-editor-atom cs)
        text (str/trim (tui/editor-get-expanded-text ed))]
    (when (seq text)
      (tui/editor-add-to-history! ed text)
      (tui/editor-set-text! ed "")
      (queue-follow-up-text! cs text)
      (tui/tui-request-render (:tui cs)))))

(defn restore-queued-messages!
  "Restore queued steering/follow-up messages to the editor, combined with
   the current text, and clear the queues (pi: restoreQueuedMessagesToEditor
   → clearAllQueues — the compaction queue is restored alongside the session
   queues). Returns the number of messages restored."
  [cs]
  (let [{:keys [steering follow-up]} (runtime/queues (:engine cs))
        cq (runtime/compaction-queued (:engine cs))
        all (into (vec steering) (concat follow-up (map :text cq)))]
    (when (seq all)
      (let [ed @(:current-editor-atom cs)
            current (tui/editor-get-expanded-text ed)
            queued-text (str/join "\n\n" all)
            combined (str/join "\n\n" (remove str/blank? [queued-text current]))]
        (runtime/clear-queues! (:engine cs))
        (runtime/clear-compaction-queue! (:engine cs))
        (tui/editor-set-text! ed combined)
        (status/update-pending-messages! cs)))
    (count all)))

(defn handle-dequeue
  "Pi: handleDequeue — Alt+Up. Restore all queued steering/follow-up
   messages to the editor, combined with the current text."
  [cs]
  (let [restored (restore-queued-messages! cs)]
    (chat-history/chat-history-show-status!
     (:chat-history cs)
     (if (pos? restored)
       (str "Restored " restored " queued message"
            (when (> restored 1) "s") " to editor")
       "No queued messages to restore"))
    (tui/tui-request-render (:tui cs))))

(defn handle-cancel
  "Cancel the current agent turn, bash command, or in-progress compaction.
   During compaction only the compaction's own signal fires (pi: onEscape →
   abortCompaction) — a running turn is NOT cancelled and continues on the
   pre-compaction context."
  [cs]
  (let [engine (:engine cs)]
    (if (runtime/compacting? engine)
      ;; Escape during compaction aborts ONLY the summarization (pi: onEscape
      ;; → abortCompaction — the compaction_start handler swaps the escape
      ;; handler to abortCompaction, restored at compaction_end). A running
      ;; turn is NOT cancelled: an aborted mid-run compaction leaves the turn
      ;; to continue on the pre-compaction context. The compaction-end event
      ;; clears the indicator and reports the cancellation.
      (do
        (debug/log "compaction cancelled by user")
        (runtime/abort-compaction! engine))
      (do
        (when (state/cancel-bash! cs)
          (debug/log "bash command cancelled by user")
          (state/update-footer! cs))
        (when (runtime/turn-running? (:engine cs))
          (debug/log "agent turn cancelled by user")
          ;; pi: restoreQueuedMessagesToEditor({abort: true}) — queued
          ;; steering/follow-up messages return to the editor instead of
          ;; vanishing when cancel-turn clears the queues (they reach the
          ;; chat only once the loop consumes them, so cancel would
          ;; otherwise lose them entirely).
          (let [restored (restore-queued-messages! cs)
                ch (:chat-history cs)]
            ;; cancel before the status teardown: the runtime drops the turn
            ;; flag, so a background revive racing the teardown sees the turn
            ;; over (see on-agent-done)
            (runtime/abort! (:engine cs))
            (status/stop-anim-timer! cs)
            (status/clear-status-indicator! cs)
            ;; Remove empty streaming placeholder if present — by identity, so
            ;; an entry appended after it (steered/follow-up message, tool
            ;; execution) is never popped in its place
            (when-let [s @(:streaming-atom ch)]
              (if (and (empty? @(:text-atom (:component s)))
                       (empty? @(:thinking-text-atom (:component s))))
                (chat-history/chat-history-remove-streaming-placeholder! ch)
                (do (chat-history/chat-history-finalize-streaming! ch)
                    (chat-history/chat-history-finalize-thinking! ch))))
            (chat-history/chat-history-add-message! ch
                                                    {:role :assistant
                                                     :content (th/dim "(cancelled)")})
            (when (pos? restored)
              (chat-history/chat-history-show-status!
               ch
               (str "Restored " restored " queued message"
                    (when (> restored 1) "s") " to editor"))))
          ;; A cancel is a turn end too: heal the stale scrollback it left (the
          ;; Escape keypress itself could not — the input listener ran while the
          ;; turn was still marked running). Gated + no-op unless dirty.
          (heal-stale-scrollback-when-idle! cs)
          (state/update-footer! cs))))))
