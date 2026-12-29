(ns kmet.ui.tui.interactive.layout
  "TUI layout construction for the interactive mode: the agent event
   handler and build-layout's widget tree, session wiring, and input
   listeners."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [kmet.app.debug :as debug]
            [kmet.host.concurrent :as concurrent]
            [kmet.app.config :as cfg]
            [kmet.app.invocation :as invocation]
            [kmet.app.program-resume :as program-resume]
            [kmet.tui.core :as tui]
            [kmet.tui.hikap :as hikap]
            [kmet.tui.theme :as th]
            [kmet.tui.terminal :as term]
            [kmet.tui.keybindings :as tui-kb]
            [kmet.tui.autocomplete :as ac]
            [kmet.tui.components.spacer :as spacer]
            [kmet.tui.components.editor :as editor]
            [kmet.tui.components.container :as container]
            [kmet.tui.components.expandable-text :as expandable-text]
            [kmet.tui.components.filler :as filler]
            [kmet.app.session.core :as session]
            [kmet.ui.client :as runtime]
            [kmet.app.keybindings :as app-kb]
            [kmet.app.packages :as packages]
            [kmet.ui.tui.theme-controller :as theme-ctrl]
            [kmet.app.tools.registry :as tool-registry]
            [kmet.srce.core :as srce]
            [kmet.ui.tui.chat-history :as chat-history]
            [kmet.ui.tui.bash-execution :as be]
            [kmet.ui.tui.dock :as dock]
            [kmet.ui.tui.external-editor :refer [handle-external-editor]]
            [kmet.ui.tui.footer :as footer]
            [kmet.ui.tui.footer-data-provider :as fdp]
            [kmet.ui.tui.image-block :as image-block]
            [kmet.ui.tui.loaded-resources :as loaded-resources]
            [kmet.ui.tui.model-catalog :as model-catalog]
            [kmet.ui.tui.model-selector :refer [show-model-selector sync-footer-model!]]
            [kmet.ui.tui.pending-messages :as pending-messages]
            [kmet.ui.tui.status-indicator :as status-indicator]
            [kmet.ui.tui.subs :as subs]
            [kmet.ui.tui.suspend :refer [handle-suspend]]
            [kmet.ui.tui.tool-execution :as tool-execution]
            [kmet.ui.tui.interactive.builtins :as builtins]
            [kmet.ui.tui.interactive.dialogs :as interactive-dialogs]
            [kmet.ui.tui.interactive.resources :as resources]
            [kmet.ui.tui.interactive.session-admin :as session-admin]
            [kmet.ui.tui.interactive.state :as state]
            [kmet.ui.tui.interactive.status :as status]
            [kmet.ui.tui.interactive.turn :as turn]
            [kmet.ui.tui.interactive.ui-registry :as ui-registry]))

(defn- config-theme
  "The theme record for CONFIG's :theme name — config owns the name, the TUI
   owns the theme store, so the front end resolves it here."
  [config]
  (th/get-theme (cfg/get-theme-name config)))

(defn maybe-show-cache-miss-notice!
  "pi: maybeShowCacheMissNotice — when :show-cache-miss-notices is on and
   the completed turn (RUN-MESSAGES) paid for a significant prompt-cache
   miss, add a transcript notice. Display floor: >= 20k tokens re-billed
   (pi's `missedTokens < 20_000 && missedCost < 0.1` is simplified to the
   token arm — kmet has no per-message price lookup here)."
  [cs run-messages]
  (when (and (cfg/get-show-cache-miss-notices-snapshot (runtime/config (:engine cs)))
             ;; the run must have produced an assistant message with usage
             (some #(and (= :assistant (:role %)) (:usage %)) run-messages))
    (when-let [sess (runtime/session (:engine cs))]
      (when-let [miss (session/detect-cache-miss (session/get-branch sess))]
        (when (>= (:missed-tokens miss) 20000)
          (chat-history/chat-history-add-message!
           (:chat-history cs)
           {:role :info
            :label (if (:model-changed miss)
                     "Cache miss after model switch"
                     "Cache miss")
            :content (str (:missed-tokens miss) " tokens re-billed")}))))))

(def ^:private reasoning-drop-kinds
  "Provider diagnostic types and the dropped-block noun each reports (pi:
   REASONING_DROP_DIAGNOSTICS). The transformation :type values are the
   provider's wire strings; the top-level diagnostic :type is kmet's keyword."
  {:openai-input-transformations
   {:provider "OpenAI"
    :dropped-type "reasoning"
    :nouns ["reasoning item" "reasoning items"]}
   :anthropic-input-transformations
   {:provider "Anthropic"
    :dropped-type "thinking_dropped"
    :nouns ["thinking block" "thinking blocks"]}})

(defn- dropped-reasoning
  "The last provider-reported drop on MESSAGE: {:diagnostic :provider :nouns
   :count :reasons}, or nil. Counts the transformations of the diagnostic
   kind's dropped type; reasons keep their first-seen order."
  [message]
  (some (fn [{:keys [type details]}]
          (when-let [{:keys [provider dropped-type nouns]} (get reasoning-drop-kinds type)]
            (let [drops (filter #(= dropped-type (:type %))
                                (:transformations details))]
              (when (seq drops)
                {:diagnostic type
                 :provider provider
                 :nouns nouns
                 :count (count drops)
                 :reasons (vec (distinct (keep :reason drops)))}))))
        (:diagnostics message)))

(defn- reasoning-drop-notice
  "pi's maybeShowThinkingDropNotice comparison over BRANCH entries: the last
   two assistant entries are the current response and the previous one; show
   only when the current count is higher, or the previous response carries
   no diagnostic of the same kind. A current entry stopped as :aborted or
   :error is gated even if it somehow carries diagnostics."
  [entries]
  (let [assistants (filter #(= :assistant (:role %)) entries)
        [previous current] (take-last 2 assistants)]
    (when-not (#{:aborted :error} (:stop-reason current))
      (when-let [drop (dropped-reasoning current)]
        (let [prev (dropped-reasoning previous)]
          (when (or (nil? prev)
                    (not= (:diagnostic prev) (:diagnostic drop))
                    (> (:count drop) (:count prev)))
            drop))))))

(defn maybe-show-reasoning-drop-notice!
  "pi: maybeShowThinkingDropNotice — when :show-reasoning-drop-notices is on
   and the completed assistant message reports more withheld reasoning blocks
   than the previous response, add a transcript notice. Reads the session
   branch because :message-end fires after the entry is appended."
  [cs]
  (when (cfg/get-show-reasoning-drop-notices-snapshot (runtime/config (:engine cs)))
    (when-let [sess (runtime/session (:engine cs))]
      (when-let [{:keys [provider count nouns reasons]}
                 (reasoning-drop-notice (session/get-branch sess))]
        (let [noun (nouns (if (= 1 count) 0 1))
              reasons (when (seq reasons) (str ": " (str/join ", " reasons)))]
          (chat-history/chat-history-add-message!
           (:chat-history cs)
           {:role :info
            :content (str provider " dropped " count " " noun reasons)}))))))

;; ─── Layout setup ──────────────────────────────────────────────────────────

(defn- on-tool-execution
  "Tool-execution events: the transcript's tool components. Parallel tool
   calls each own a component in PENDING-TOOL-COMPS keyed by tool-call id,
   so updates and ends correlate by id."
  [{:keys [chat-history tui pending-tool-comps cs-ref]} evt]
  (case (:type evt)
    :tool-execution-start
    ;; Pi: create pending component once, update in place.
    ;; The assistant message's :message-end finalized the streaming
    ;; placeholder already, so the tool box lands after it. Finalize here
    ;; too for an event sequence that skipped that end (and mark the message
    ;; tool-call-bearing FIRST so a tool-call-only assistant message stays
    ;; invisible instead of bubbling '(no response)' — pi: hasToolCalls;
    ;; loop-continue turns are usually tool-call-only).
    (let [msg {:role :tool
               :tool-name (:tool-name evt)
               :arguments (:args evt {})
               :content ""
               :is-error false}]
      (chat-history/chat-history-mark-streaming-tool-calls! chat-history)
      (chat-history/chat-history-finalize-streaming! chat-history)
      (let [comp (chat-history/chat-history-add-message! chat-history msg)]
        ;; Store tool call ID for correlation
        (reset! (:tool-call-id-atom comp) (:tool-call-id evt))
        ;; Args are complete when received (kmet: no streaming args)
        (tool-execution/tool-execution-set-args-complete! comp)
        ;; Pi: pendingTools.set(toolCallId, component) — parallel tool
        ;; calls each own a component; updates/ends correlate by id
        (swap! pending-tool-comps assoc (:tool-call-id evt) comp))
      ;; mount poke stays: the new message lands in the untracked
      ;; messages-atom, so no watch exists for it yet. A call arriving
      ;; before any delta (a provider that emits the whole message at once)
      ;; ends the wait for the model here — the first sign of output.
      (when-let [cs @cs-ref]
        (status/show-working-phase! cs :working))
      (tui/tui-request-render tui))

    :tool-execution-prepared
    ;; The call cleared its hooks and the permission gate (a permission
    ;; `:ask` was answered): the tool is about to run, so the elapsed timer
    ;; starts here — not at :tool-execution-start, which fires while the
    ;; dialog is still waiting for a human and would count their thinking
    ;; time as the tool's.
    (when-let [comp (get @pending-tool-comps (:tool-call-id evt))]
      (tool-execution/tool-execution-mark-execution-started! comp)
      ;; a pre-mount prepared event has no track! watch yet
      (when (nil? @(:cache-atom comp))
        (tui/tui-request-render tui)))

    :tool-execution-update
    ;; Pi: live partial content from streaming tools (bash). For a
    ;; :status tool the elapsed counter ticks via the tool component's own
    ;; 1s ticker (pi: setInterval → context.invalidate), so a silent
    ;; long-running tool still updates Elapsed steadily — this event
    ;; only pushes the new output chunks.
    ;; No manual render request: set-content! swaps a track!-watched
    ;; atom, which schedules the frame itself (§3.4).
    (when-let [comp (get @pending-tool-comps (:tool-call-id evt))]
      (when-let [content (:content evt)]
        (reset! (:content-atom comp) content)
        ;; A newly-created component has no watch until its first render.
        ;; Keep the normal reactive path after that, but cover an update
        ;; racing the mount frame as well.
        (when (nil? @(:cache-atom comp))
          (tui/tui-request-render tui))))

    :tool-execution-end
    ;; Pi: update the component by id and remove it from pendingTools.
    ;; The explicit request covers a tool that finishes before its first
    ;; frame, when no track! watch exists yet to schedule completion.
    (when-let [comp (get @pending-tool-comps (:tool-call-id evt))]
      (let [result (:result evt)]
        (reset! (:content-atom comp) (:content result))
        (tool-execution/tool-execution-set-error! comp (:is-error result false))
        (when-let [truncation (:truncation result)]
          (reset! (:truncation-atom comp) truncation))
        (when-let [details (:details result)]
          (reset! (:details-atom comp) details))
        (when-let [images (:images result)]
          (tool-execution/tool-execution-set-images! comp images))
        (swap! pending-tool-comps dissoc (:tool-call-id evt))
        (tui/tui-request-render tui)))))

(defn- on-message
  "Message lifecycle events: the transcript entry for each message role.
   Streaming text/thinking itself arrives through the on-text/on-thinking
   callbacks, so :message-update needs no UI action. An assistant
   :message-end finalizes the streaming placeholder here (pi sets its
   streamingComponent undefined at message_end): the response becomes an
   ordinary transcript entry immediately, so a message posted after it lands
   below it while only a TRULY live stream stays the last entry."
  [{:keys [chat-history tui cs-ref]} evt]
  (case (:type evt)
    :message-start
    ;; Pi: message_start → user messages (the initial
    ;; prompt and consumed steering/follow-up messages)
    ;; land in the chat here; assistant message starts
    ;; finalize the previous turn's streaming placeholder
    ;; (a no-op after its message-end finalized it) and
    ;; open a fresh one, so a follow-up continuation
    ;; never merges into the prior response; before-
    ;; agent-start injected messages (role :info) display
    ;; as labeled info boxes above the response. Content
    ;; is normalized from text blocks to a string for
    ;; the info box.
    (case (:role (:message evt))
      :user (do (chat-history/chat-history-add-message! chat-history (:message evt))
                (when-let [cs @cs-ref]
                  (status/update-pending-messages! cs))
                (tui/tui-request-render tui))
      :assistant (do (chat-history/chat-history-finalize-streaming! chat-history)
                     (chat-history/chat-history-finalize-thinking! chat-history)
                     (chat-history/chat-history-start-streaming! chat-history)
                     (tui/tui-request-render tui))
      :info (let [m (:message evt)]
              (chat-history/chat-history-insert-before-streaming!
               chat-history
               (assoc m
                      :content (session-admin/message-text m)
                      :images (image-block/content-images (:content m))))
              (tui/tui-request-render tui))
      ;; extension custom messages (pi: custom messages render when
      ;; display=true — same rule as the session-restore path)
      :custom (do (when-let [msg (session-admin/custom-message-display (:message evt))]
                    (chat-history/chat-history-insert-before-streaming! chat-history msg))
                  (tui/tui-request-render tui))
      nil)

    :message-update
    ;; the streaming delta the run callbacks used to deliver (pi:
    ;; text_delta / thinking_delta). The delta's type picks the sink; a tool
    ;; call's has no UI of its own (the tool-execution events carry it), but
    ;; it — like a thinking signature — closes the live thinking phase the
    ;; :stream-last display follows.
    (when-let [cs @cs-ref]
      (status/show-working-phase! cs :working)
      (case (:type (:delta evt))
        :text (turn/on-agent-text cs (:content (:delta evt)))
        :thinking (turn/on-agent-thinking cs (:content (:delta evt)))
        (:tool-call :signature) (chat-history/chat-history-end-thinking! chat-history)
        nil))

    :message-end
    ;; A failed attempt finalizes empty when the stream delivered
    ;; nothing before the deadline: drop that placeholder instead of
    ;; letting it settle into a bare "(no response)" bubble. Any
    ;; partial text/thinking stays (record-abandoned-attempt! kept
    ;; it), and the reason surfaces once per attempt with the retry
    ;; line — or, for a terminal failure, through on-agent-error.
    ;; Then a completed assistant message finalizes its placeholder
    ;; (pi: message_end clears streamingComponent): the response is an
    ;; ordinary entry from here on, so an entry or message posted after
    ;; it appends below it. A tool-call message is marked first — the
    ;; finalized map and component keep :tool-calls? (the quiet-mode run
    ;; grouping and the '(no response)' suppression read it).
    (let [{:keys [role tool-calls error-message diagnostics]} (:message evt)]
      (when (and error-message
                 (chat-history/chat-history-streaming-empty? chat-history))
        (chat-history/chat-history-remove-streaming-placeholder! chat-history)
        (tui/tui-request-render tui))
      (when (= :assistant role)
        (when (seq tool-calls)
          (chat-history/chat-history-mark-streaming-tool-calls! chat-history))
        ;; finalize also closes the live thinking phase
        (chat-history/chat-history-finalize-streaming! chat-history)
        (when (and (seq diagnostics) @cs-ref)
          (maybe-show-reasoning-drop-notice! @cs-ref)))
      (when-let [cs @cs-ref]
        (status/show-working-phase! cs :working)))))

(defn- resync-after-gap!
  "Rebuild the transcript from the durable log after a deferred dropped gap."
  [cs]
  (when (and (:gap-resync? cs) @(:gap-resync? cs))
    (reset! (:gap-resync? cs) false)
    (session-admin/resync-session! cs))
  nil)

(defn- add-bash-message!
  "Append a bash execution component to the chat transcript."
  [cs command comp]
  (chat-history/chat-history-add-message!
   (:chat-history cs)
   {:role :bash :command command :component comp}))

(defn- move-pending-bash!
  "Move a completed pending bash component from the pending area into the
   chat transcript."
  [cs comp]
  (when-let [pending (:pending-bash-components cs)]
    (swap! pending (fn [v] (vec (remove #(identical? % comp) v)))))
  (container/container-remove-child (:pending-messages-container cs) comp)
  (add-bash-message! cs (get @(:state-atom comp) :command "") comp))

(defn- flush-pending-bash!
  "Move every pending bash component to the chat (pi: agent_settled flushes
   the pending bash area)."
  [cs]
  (let [pending (some-> (:pending-bash-components cs) deref)]
    (when (seq pending)
      (doseq [comp pending] (move-pending-bash! cs comp))
      (tui/tui-request-render (:tui cs)))))

(defn- on-run-lifecycle
  "Run-level events: the spinner/animation presentation, the footer, and the
   transcript notices that belong to a whole run (the repeat-loop guard)."
  [{:keys [chat-history tui cs-ref]} evt]
  (case (:type evt)
    :agent-start
    ;; Pi: agent_start → setProgress(true) (showTerminalProgress gated).
    ;; Every run presents here — the editor's, an extension's send, the
    ;; compaction-queue flush — because the front end only sends. The anim
    ;; timer is nil exactly while no presentation is up, so this is
    ;; idempotent across retry attempts.
    (when-let [cs @cs-ref]
      (turn/set-terminal-progress! cs true)
      ;; The first prompt creates the server agent; refresh the footer from the
      ;; now-live state, the authoritative view once the agent exists.
      (sync-footer-model! cs)
      (when (and (runtime/turn-running? (:engine cs))
                 (nil? @(:anim-timer cs)))
        (status/start-anim-timer! cs)
        (when-not (= :working (:kind @(:status-current cs)))
          (status/activate-working-indicator! cs))
        (status/show-working-phase! cs :waiting-for-model)
        (state/update-footer! cs)))

    :agent-end
    ;; Pi: maybeShowCacheMissNotice — a significant
    ;; prompt-cache miss on the completed turn (only
    ;; when the run actually produced an assistant
    ;; message — a failed run must not re-show the
    ;; previous turn's miss)
    (do (when-let [cs @cs-ref]
          (turn/set-terminal-progress! cs false)
          (maybe-show-cache-miss-notice! cs (:messages evt)))
        (tui/tui-request-render tui))

    :turn-start
    ;; A new LLM call is starting. After a retry backoff
    ;; or compaction the status container holds a
    ;; transient indicator (or the stopped working
    ;; indicator); revive the working spinner so the
    ;; call streams under "Working" (pi: the session
    ;; emits a fresh agent_start after retry/compaction
    ;; via agent.continue(), re-showing the
    ;; WorkingStatusIndicator — kmet's loop recurs
    ;; in-turn, so turn-start is the equivalent signal).
    ;; The guarded nil-swap inside activate-working-indicator!
    ;; schedules the frame when a real change happens.
    (when-let [cs @cs-ref]
      (when (and (runtime/turn-running? (:engine cs))
                 (not= :working (:kind @(:status-current cs))))
        (status/activate-working-indicator! cs))
      ;; every LLM call opens with a wait for its first token — the one
      ;; phase the transcript cannot show, so the status line names it
      (status/show-working-phase! cs :waiting-for-model))

    :turn-end nil

    :agent-before-settle nil

    :agent-settled
    ;; The run ended. A completed prompt runs the done teardown here — the
    ;; callbacks' :on-done used to — while an error was torn down by its own
    ;; event (on-agent-error) and a cancel by handle-cancel, which is what
    ;; pi's split between agent_end and abort() gives. An abort that came from
    ;; outside this front end (an extension's cancel, a handle op, a teardown)
    ;; ran neither, so an :aborted settle runs the same idempotent teardown —
    ;; the spinner would otherwise keep working on an idle agent.
    (when-let [cs @cs-ref]
      (when (#{:completed :aborted} (:outcome evt))
        (turn/on-agent-done cs))
      (flush-pending-bash! cs)
      (resync-after-gap! cs))

    :status
    ;; Pi: agent status changes keep the footer/status
    ;; layer in sync via the :status event (update-footer!'s invalidate
    ;; schedules the frame). The status atom names the run phase, so the
    ;; working line follows it: :thinking opens an LLM call (the wait for
    ;; its first token), everything else — tool execution — is plain work.
    (when-let [cs @cs-ref]
      (status/show-working-phase! cs (if (= :thinking (:status evt))
                                       :waiting-for-model
                                       :working))
      (state/update-footer! cs))

    :queue-update
    ;; Queued steering/follow-up messages changed (pi:
    ;; queue_update → updatePendingMessagesDisplay; the tracked-atom
    ;; swap schedules the frame)
    (when-let [cs @cs-ref]
      (status/update-pending-messages! cs))

    :loop-guard
    ;; Repeat-loop guard tripped (kmet-specific): show a warning line in
    ;; the transcript — the run has already settled (the final text
    ;; carries the explanation)
    (do
      (chat-history/chat-history-add-message!
       chat-history
       {:role :warning
        :content (or (:details evt) "Stopped: repeat-loop guard tripped")})
      (tui/tui-request-render tui))))

(defn- on-retry
  "Auto-retry and summarization-retry events: the retry indicator's lifecycle
   and the error line each failed attempt leaves in the transcript."
  [{:keys [chat-history tui cs-ref]} evt]
  (case (:type evt)
    :auto-retry-start
    ;; Show the retry countdown; the failed attempt's partial
    ;; text stays visible (pi: auto_retry_start only swaps in a
    ;; RetryStatusIndicator — the errored block remains in the
    ;; chat and the retried stream opens a fresh message below it)
    ;; (the :status-current swap schedules its own frame)
    ;;
    ;; The reason is recorded here, not at :message-end: this event
    ;; fires only when a retry actually follows, so a terminal failure
    ;; still reports exactly once through on-agent-error. Without it a
    ;; stalled attempt leaves nothing behind — the retried stream opens
    ;; a fresh message below it — and an unattended hang is
    ;; indistinguishable from slow work.
    (do
      (when-let [err (:error-message evt)]
        (chat-history/show-error! chat-history err))
      (when-let [cs @cs-ref]
        (status/show-status-indicator!
         cs :retry
         (status-indicator/make-retry-status-indicator
          (:attempt evt) (:max-attempts evt) (:delay-ms evt)
          :cancel-hint (status/fmt-key-display
                        (app-kb/key-text "app.interrupt")))))
      (tui/tui-request-render tui))

    :auto-retry-end
    ;; Retry finished (pi: auto_retry_end →
    ;; clearStatusIndicator("retry")). Kind-gated: when
    ;; the retried call already started (turn-start
    ;; revived the working indicator) this no-ops and
    ;; the working spinner keeps spinning.) The kind-gated nil-swap
    ;; schedules its own frame.
    (when-let [cs @cs-ref]
      (status/clear-status-indicator! cs :retry))

    :summarization-retry-scheduled
    ;; A summarization call failed transiently (pi:
    ;; summarization_retry_scheduled → showError + RetryStatusIndicator);
    ;; the error is surfaced once, before the countdown
    (do
      (when-let [err (:error-message evt)]
        (chat-history/show-error! chat-history err))
      (when-let [cs @cs-ref]
        (status/show-status-indicator!
         cs :retry
         (status-indicator/make-retry-status-indicator
          (:attempt evt) (:max-attempts evt) (:delay-ms evt)
          :cancel-hint
          (status/fmt-key-display (app-kb/key-text "app.interrupt")))))
      (tui/tui-request-render tui))

    :summarization-retry-attempt-start
    ;; The retried summarization starts (pi:
    ;; clearStatusIndicator("retry") → the compaction or branch-summary
    ;; indicator again, matching the call that is running)
    (do (when-let [cs @cs-ref]
          (status/clear-status-indicator! cs :retry)
          (if (= :branch-summary (:source evt))
            (status/show-status-indicator!
             cs :branch-summary
             (status-indicator/make-branch-summary-status-indicator))
            (status/show-status-indicator!
             cs :compaction
             (status-indicator/make-compaction-status-indicator
              :message (turn/compaction-status-message (:reason evt))))))
        (tui/tui-request-render tui))

    :summarization-retry-finished
    ;; Retry loop over (pi: summarization_retry_finished →
    ;; clearStatusIndicator("retry"))
    (when-let [cs @cs-ref]
      (status/clear-status-indicator! cs :retry))))

(defn- rebuild-transcript!
  "Rebuild the chat history to mirror a replaced context (pi:
   context_replaced). Custom messages honor the display flag — hidden ones
   stay in the LLM context only — and a registered message renderer
   overrides the labeled info box; a compaction / branch-summary message is
   followed by its billing notice (pi: addCompactionCostNotice)."
  [chat-history cs-ref evt]
  (chat-history/chat-history-rebuild!
   chat-history
   (mapcat (fn [m]
             (let [m (if (and (= :custom (:role m)) (:display m))
                       (session-admin/custom-message-display m)
                       m)]
               (if-let [notice (session-admin/compaction-cost-notice (:config @cs-ref)
                                                                     (:role m) (:usage m))]
                 [m notice]
                 [m])))
           (remove #(and (= :custom (:role %))
                         (not (:display %)))
                   (:messages evt)))))

(defn- error-text
  "An event payload's error as display text: the wire projection already
   stringifies a Throwable, while an in-process event still carries one."
  [error]
  (cond
    (string? error) error
    (instance? Throwable error) (or (ex-message error) (str error))
    (some? error) (str error)
    :else "unknown error"))

(defn- on-compaction
  "Compaction events: the terminal progress flag, the compaction indicator,
   the rebuilt transcript after a context replacement, and the engine flush's
   failure report (the flush itself runs after these listeners)."
  [{:keys [chat-history tui cs-ref]} evt]
  (case (:type evt)
    :compaction-start
    ;; Session compaction in progress (pi:
    ;; compaction_start → CompactionStatusIndicator + terminal progress);
    ;; the hint is truthful — escape aborts it
    (do (when-let [cs @cs-ref]
          (turn/set-terminal-progress! cs true)
          (status/show-status-indicator!
           cs :compaction
           (status-indicator/make-compaction-status-indicator
            :message (turn/compaction-status-message
                      (:reason evt)))))
        (tui/tui-request-render tui))

    :compaction-end
    ;; Compaction done — restore the idle status (pi:
    ;; compaction_end → clearStatusIndicator). For the
    ;; manual path the /compact future skips its reply
    ;; on abort, so the status is the only feedback;
    ;; an in-loop abort is already reported by the
    ;; full turn cancel ("(cancelled)") — no double
    ;; report.
    (do (when-let [cs @cs-ref]
          ;; the engine flushes after this event reaches its listeners, so a
          ;; live run here is an overflow retry that already owns the flag
          (when-not (runtime/turn-running? (:engine cs))
            (turn/set-terminal-progress! cs false))
          (status/clear-status-indicator! cs :compaction)
          (when (:aborted evt)
            ;; pi: compaction_end aborted — manual: error line; auto:
            ;; dim status
            (if (= :manual (:reason evt))
              (chat-history/chat-history-show-status!
               chat-history "Compaction cancelled")
              (chat-history/chat-history-show-status!
               chat-history "Auto-compaction cancelled")))
          ;; pi: compaction_end errorMessage — a failed summarization is
          ;; surfaced BEFORE the queue flush (manual: error line; auto:
          ;; dim status), so the error precedes any run the flush starts.
          (when-let [err (:error-message evt)]
            (if (= :manual (:reason evt))
              (chat-history/chat-history-add-message!
               chat-history {:role :error :content err})
              (chat-history/chat-history-show-status! chat-history err)))
          ;; the compaction stage flushes after this event reaches listeners;
          ;; only refresh what the front end displays here. A live run keeps
          ;; the gap marker until its settle so streaming is not cleared.
          (when-not (runtime/turn-running? (:engine cs))
            (resync-after-gap! cs))
          (state/update-footer! cs)
          (status/update-pending-messages! cs))
        (tui/tui-request-render tui))

    :compaction-flush-failed
    ;; The engine restored the queue after a failed flush; the error is the
    ;; front end's to show (pi's flushCompactionQueue restoreQueue shows it).
    (do (when-let [cs @cs-ref]
          (status/update-pending-messages! cs)
          (chat-history/chat-history-show-status!
           chat-history
           (str "Failed to send queued message"
                (when (> (:count evt 1) 1) "s")
                ": " (error-text (:error evt)))))
        (tui/tui-request-render tui))

    :context-replaced
    ;; Rebuild the chat history to mirror the replaced context (see
    ;; rebuild-transcript!)
    (do (rebuild-transcript! chat-history cs-ref evt)
        (tui/tui-request-render tui))

    :session-compact nil

    :session-compact-failed nil

    :session-before-compact nil))

(defn- on-model-change
  "The runtime owns model and thinking switching (extension set-model,
   cycling, compaction overrides); the footer and the editor border follow
   the event — :thinking-level-select carries the new level, :model-select
   reads the thinking the switch left in place. /model and the selector sync
   on their own path too — sync-footer-model! is idempotent."
  [{:keys [cs-ref]} evt]
  (case (:type evt)
    (:model-select :thinking-level-select)
    (when-let [cs @cs-ref]
      (state/update-editor-border-color!
       cs (or (:level evt) (runtime/thinking-level (:engine cs))))
      (sync-footer-model! cs))))

(declare tool-display-listener)

(defn- bash-component
  "Build a bash execution component for the start/end RECORD."
  [cs evt]
  (be/make-bash-execution
   :command (get evt :command "")
   :exclude-from-context? (:exclude-from-context? evt)
   :tools-expanded-atom (:tools-expanded-atom (:chat-history cs))))

(defn- start-bash-record!
  "Mount the component for a :bash-start record."
  [cs evt active]
  (let [bash-id (:bash-id evt)]
    (when (and active (not (contains? @active bash-id)))
      (let [comp (bash-component cs evt)
            pending? (boolean (:pending? evt))]
        (swap! active assoc bash-id {:component comp :pending? pending?})
        (reset! (:bash-running? cs) true)
        (if pending?
          (do
            (container/container-add-child (:pending-messages-container cs) comp)
            (swap! (:pending-bash-components cs) conj comp))
          (add-bash-message! cs (get evt :command "") comp))
        (tui/tui-request-render (:tui cs))))))

(defn- finish-bash-record!
  "Complete the component for a :bash-end record, creating one when the start
   was lost to a gap or a replay."
  [cs evt active]
  (let [bash-id (:bash-id evt)
        result (:result evt)
        {:keys [component pending?]} (get @active bash-id)
        comp (or component (bash-component cs evt))]
    (when-not component
      (be/bash-execution-append-output! comp (get result :output ""))
      (add-bash-message! cs (get evt :command "") comp))
    (be/bash-execution-set-complete!
     comp (:exit-code result) (boolean (:cancelled result))
     :truncation (:truncation result)
     :full-output-path (:full-output-path result))
    (when active (swap! active dissoc bash-id))
    (when (and component pending?
               (not (runtime/turn-running? (:engine cs))))
      (move-pending-bash! cs comp))
    (reset! (:bash-running? cs) (boolean (some-> active deref seq)))
    (tui/tui-request-render (:tui cs))))

(defn- on-bash-record
  "Apply a hub interactive bash stream record."
  [cs evt]
  (let [active (:bash-components cs)]
    (case (:type evt)
      :bash-start (start-bash-record! cs evt active)
      :bash-output (when-let [comp (get-in @active [(:bash-id evt) :component])]
                     (be/bash-execution-append-output! comp (get evt :chunk "")))
      :bash-end (finish-bash-record! cs evt active)
      nil)))
(defn- handle-extension-record!
  "Route extension stream records: dialogs and approvals mount on the dock,
   output records apply to the local UI registry, snapshots replace UI state,
   and resolutions dismiss matching dialogs."
  [cs evt]
  (case (:type evt)
    :ui-request (if (:kind evt)
                  (interactive-dialogs/answer-client! cs evt)
                  (ui-registry/apply-record! cs evt))
    :ui-state (ui-registry/apply-state! cs evt)
    :request-resolved (interactive-dialogs/resolve-client-request! cs evt)
    :request (interactive-dialogs/answer-approval!
              cs evt {:listener (tool-display-listener cs)})
    nil))

(defn- handle-stream-gap!
  "Adopt a reset or dropped gap. A reset clears extension UI state and
   dismisses its open dialogs (the new stream sends its own snapshot); a
   transport gap (dropped records) pulls the hub's current :ui-state snapshot
   so stateful output lost in the hole converges again."
  [cs evt]
  (if (:reset? evt)
    (do
      (interactive-dialogs/dismiss-all! cs)
      (ui-registry/reset-state! cs))
    (when-let [snapshot (try (runtime/ui-state (:engine cs))
                             (catch Throwable _ nil))]
      (ui-registry/apply-state! cs snapshot)))
  (session-admin/adopt-gap! cs evt))

(defn- handle-transport-closed!
  "Show a lost transport in the transcript after dismissing its dialogs."
  [cs evt]
  (interactive-dialogs/dismiss-all! cs)
  (turn/on-agent-error cs (or (:error evt)
                              "the connection to the server closed"))
  (chat-history/chat-history-show-status!
   (:chat-history cs) "Connection lost — restart to reattach")
  (tui/tui-request-render (:tui cs)))

(defn- make-agent-event-handler
  "Build the agent-loop :on-event callback for the interactive UI: routes
   lifecycle events to the chat history, pending-messages display, footer,
   and status-indicator layers (pi: the TUI session's event handlers).
   DEPS — map of the layout's mutable refs:
     :chat-history        — ChatHistoryComponent (messages, streaming state)
     :tui                 — TUI record (render requests)
     :cs-ref              — atom holding the CoreState (footer/status updates;
                             nil until the layout is assembled)
     :pending-tool-comps   — atom map tool-call-id → in-flight tool component
                            (pi: pendingTools Map — parallel tool calls each
                            get their own component; end events correlate by
                            id and remove the entry, so every component's
                            elapsed ticker is cleared by its own end).
   The case is the routing table, one branch per event family (see the
   on-* fns above); its trailing nil is the safe default for events outside
   the loop vocabulary. A vocabulary event with no branch here throws — that
   is the point: the exception is swallowed by the run future and would
   leave the UI stuck on \"Working\" forever, so
   kmet.ui.tui.interactive.test-interactive walks every loop event type through
   this handler."
  [deps]
  (fn [evt]
    ;; invalidate before any branch reads the new state: :model-select has no
    ;; :level, so on-model-change reads the thinking the switch just set
    (when-let [cs @(:cs-ref deps)]
      (when (runtime/state-record? evt)
        (runtime/invalidate-state! (:engine cs)))
      (when (runtime/session-record? evt)
        (runtime/invalidate-session! (:engine cs)))
      (when (= :resources-change (:type evt))
        (runtime/reset-resources! (:engine cs))))
    (case (:type evt)
      (:tool-execution-start :tool-execution-prepared :tool-execution-update
                             :tool-execution-end)
      (on-tool-execution deps evt)

      (:message-start :message-update :message-end)
      (on-message deps evt)

      (:agent-start :agent-end :turn-start :turn-end :agent-before-settle
                    :agent-settled :status :queue-update :loop-guard)
      (do
        (when (= :agent-settled (:type evt))
          (program-resume/report-if-none!))
        (on-run-lifecycle deps evt))

      (:auto-retry-start :auto-retry-end :summarization-retry-scheduled
                         :summarization-retry-attempt-start :summarization-retry-finished)
      (on-retry deps evt)

      (:compaction-start :compaction-end :compaction-flush-failed
                         :context-replaced :session-compact
                         :session-compact-failed :session-before-compact)
      (on-compaction deps evt)

      (:model-select :thinking-level-select)
      (on-model-change deps evt)

      :session-info-changed
      (when-let [cs @(:cs-ref deps)]
        (state/update-footer! cs)
        (state/update-terminal-title! cs)
        (tui/tui-request-render (:tui cs)))

      :session-state-changed
      (when-let [cs @(:cs-ref deps)]
        (when (= :models (:field evt))
          (runtime/invalidate-models! (:engine cs))
          (model-catalog/update-available-provider-count! cs))
        (when (= :config (:field evt))
          (builtins/apply-config-local! cs (runtime/config (:engine cs))))
        (state/update-footer! cs)
        (tui/tui-request-render (:tui cs)))

      :session-start
      (when-let [cs @(:cs-ref deps)]
        (case (:reason evt)
          :reload
          (do (builtins/apply-reload-local! cs (runtime/config (:engine cs)))
              (tui/tui-request-render (:tui cs)))

          :new
          (do (when (:status-indicator cs)
                (status/clear-status-indicator! cs))
              (session-admin/clear-new-session-view! cs)
              (tui/tui-request-render (:tui cs)))

          nil))

      :session-tree
      (when-let [cs @(:cs-ref deps)]
        (when-let [sess (runtime/session (:engine cs))]
          (session-admin/replay-session! cs sess false))
        (state/update-footer! cs)
        (tui/tui-request-render (:tui cs)))

      (:ui-request :ui-state :request-resolved :request)
      (when-let [cs @(:cs-ref deps)]
        (handle-extension-record! cs evt))

      (:bash-start :bash-output :bash-cancel :bash-end)
      (when-let [cs @(:cs-ref deps)]
        (on-bash-record cs evt))

      :stream-gap
      (when-let [cs @(:cs-ref deps)]
        (handle-stream-gap! cs evt))

      :error
      ;; a terminal error (the loop reports it once, before the settle); the
      ;; teardown clears the working state and writes the transcript line
      (when-let [cs @(:cs-ref deps)]
        (turn/on-agent-error cs (:message evt)))

      :transport-closed
      ;; The socket client's read loop ended unexpectedly: show the loss in
      ;; the transcript instead of leaving the TUI silently unusable.
      (when-let [cs @(:cs-ref deps)]
        (handle-transport-closed! cs evt))

      ;; Remaining vocabulary events need no UI action: streaming deltas are
      ;; :message-update (on-message), message finalization + the idle
      ;; transition happen on :agent-settled (on-run-lifecycle), errors
      ;; surface through :error, and the /model + Ctrl+P cycling paths sync
      ;; the footer themselves. Every event must still be consumed — a case
      ;; with no matching clause throws, and the exception is swallowed by
      ;; the run future, leaving the UI stuck on "Working" forever.
      nil)))

(defn- make-editor-submit-handler
  "The app editor's on-submit callback (pi: setupEditorSubmitHandler).

   The active editor is cleared BEFORE the text is dispatched. pi's editor
   clears itself in submitValue before it calls onSubmit, and kmet must
   clear first for the same observable contract: an extension dialog
   mounted over the editor saves the editor text when it opens and restores
   it when it closes (ui-custom, see
   kmet.ui.tui.interactive.ui-registry), so clearing afterwards would make
   closing the /tools dialog put the submitted '/tools' line back into the
   editor. Clearing first also lets a command handler write to the editor
   while it runs — the app does not wipe it afterwards.

   TEXT nil is the editor's escape/cancel callback, not a submit."
  [cs]
  (fn [text]
    (when text
      (tui/editor-set-text! @(:current-editor-atom cs) "")
      (turn/handle-submit cs text)
      (tui/tui-request-render (:tui cs)))))

(defn- cycle-tool-display!
  "Cycle the transcript's tool display (collapsed → quiet → expanded): one
   reset! on the chat history's shared mode atom re-derives every tool and
   skill block, the header and loaded-resources sections follow (quiet reads
   as collapsed, pi's getStartupExpansionState), the setting persists, a
   status line names the new mode, and the reflow repaints the scrollback.
   The editor's app.tools.expand binding and the ask dialog's listener share
   this one action."
  [cs]
  (let [ch (:chat-history cs)
        mode (chat-history/chat-history-cycle-tool-display! ch)
        expanded? (= :expanded mode)]
    (try (runtime/save-setting! (:engine cs) [:tool-display-mode] mode)
         (catch Exception e
           (debug/log "Failed to persist tool-display-mode: " e)))
    (when-let [hdr (:header-comp cs)]
      (expandable-text/expandable-text-set-expanded! hdr expanded?))
    (when-let [lr (:loaded-resources-comp cs)]
      (loaded-resources/loaded-resources-set-expanded! lr expanded?))
    (chat-history/chat-history-show-status! ch (str "Tool display: " (name mode)))
    (turn/request-global-reflow-render! cs)))

(defn tool-display-listener
  "Build the TUI input listener for the tool-display cycle (app.tools.expand).
   Installed while the permission ask blocks on a human: the dialog holds
   every key, so the editor's own binding never runs, and the transcript the
   human is deciding about could not be expanded, collapsed or quieted. The
   listener chain runs before focus dispatch, the binding resolves per event
   through the global manager (keybindings.edn overrides apply), and the event
   is consumed so the dialog does not also act on it. Scoped to the ask on
   purpose: a selector that owns the same chord itself (/tree's filter cycle)
   keeps it, because nothing is installed while it is up."
  [cs]
  (fn [data]
    (when (tui-kb/matches-key (tui-kb/get-global-keybindings) data "app.tools.expand")
      (cycle-tool-display! cs)
      {:consume true})))

(defn- cycle-model-action!
  "Cycle the session model in DIRECTION (-1/1) and persist the new default
   through the hub settings command (pi: onAction cycleModelForward/
   cycleModelBackward). Reports why nothing moved when the session has a
   single model in scope."
  [cs direction]
  (let [engine (:engine cs)]
    (if (runtime/cycle-model! engine direction)
      (do
        (try
          (runtime/save-default-model! engine
                                       (runtime/provider engine)
                                       (runtime/model engine))
          (catch Exception e
            (debug/log "Failed to persist default model: " e)))
        (sync-footer-model! cs))
      (chat-history/chat-history-show-status!
       (:chat-history cs)
       (if (seq (runtime/scoped-models engine))
         "Only one model in scope"
         "Only one model available")))))

(defn- hub-edit-preview
  "A renderer edit-preview callback over ENGINE's hub; failures answer nil so
   a render never throws."
  [engine]
  (fn [raw-path cwd edits]
    (try (runtime/edit-preview engine raw-path cwd edits)
         (catch Throwable _ nil))))

(defn make-app-chat-history
  "The chat history the interactive layout mounts, wired to the app's state:
   the session's cwd (not the process's) and TOOL-FN, a 1-arg name → tool map
   lookup over the run's registry. OPTS may carry :repo-root-fn and
   :edit-preview-fn — the hub-backed renderer reads so an attached client
   touches no local project file. The per-tool renderers are the reason the
   UI layer takes the lookup from its caller instead of reaching for a
   registry itself. Kept as one fn so the wiring can be tested without booting
   a terminal."
  ([config cwd-atom tool-fn] (make-app-chat-history config cwd-atom tool-fn nil))
  ([config cwd-atom tool-fn {:keys [repo-root-fn edit-preview-fn]}]
   (chat-history/make-chat-history
    :cwd-fn #(deref cwd-atom)
    ;; a tool's own renderers are the registry's, not the UI layer's: the
    ;; lookup is supplied here so a tool result renders exactly as its live
    ;; call did
    :tool-fn tool-fn
    :repo-root-fn repo-root-fn
    :edit-preview-fn edit-preview-fn
    :thinking-mode (cfg/get-thinking-mode config)
    :tool-display-mode (cfg/get-tool-display-mode config)
    :output-pad (cfg/get-output-pad config))))

(defn create-opts
  "The session creation options a TUI run sends through the client: when the
   mode row named any, the preset names mounted under the agent's child ctx.
   Presets stay data so the same command crosses either transport; the session
   registry mounts them when it creates the agent. A profile author's EDN may
   name one preset or a list; an empty list means no presets. The hub derives
   the session config from the session cwd, so the TUI sends no full config."
  [_config opts]
  (let [p (:presets opts)
        presets (if (coll? p) (not-empty (vec p)) p)]
    (cond-> {}
      presets (assoc :presets presets))))

(defn unwind-session!
  "Release the session attachment CONNECT-SESSION! made when the layout
   never became live: close the client (which detaches it). Best-effort — the
   caller is already throwing the layout's failure, so a cleanup error must
   not replace it. Detach leaves the hub session alive for other clients."
  [{:keys [client-conn]}]
  (when client-conn
    (try (runtime/close! client-conn) (catch Throwable _ nil)))
  nil)

(defn- newest-cwd-session
  "The connection's newest stored session in this cwd, or nil when none exists
   or the listing fails."
  [conn]
  (try
    (some-> (runtime/list-sessions conn (str (fs/cwd))) first :path)
    (catch Exception _ nil)))

(defn- session-command
  "The command that registers the run's session through the connection: resolve
   `--session`, load the newest session for this cwd for `--continue`,
   otherwise create (including the landing session `--resume` opens on)."
  [conn opts]
  (cond
    (:session opts) {:type :resolve-session :path (:session opts)}
    (:continue opts) (if-let [path (newest-cwd-session conn)]
                       {:type :load-session :path path}
                       {:type :create-session})
    :else {:type :create-session}))

(defn- client-engine
  "A TUI engine handle over an attached connection: the accessors that have no
   client command read the local ctx/config/cwd/session shadows, while every
   protocol operation goes through the attached client. The TUI creates no
   local agent."
  [ctx config session client-conn]
  {:ctx ctx
   :config (atom config)
   :cwd (atom (or (:cwd session)
                  (str (fs/cwd))))
   :session (atom session)
   ;; set by a move command and consumed by the gap handler, so the initiator
   ;; does not replay the move twice (it also gets the gap)
   :session-move (atom nil)
   :tui-client client-conn
   :tui-state (atom nil)
   :tui-session (atom nil)
   :tui-resources (atom nil)
   :tui-models (atom nil)})

(defn- connection-auth
  "The auth record every TUI connection sends: its cwd, the run's explicit
   overrides (--model and friends, applied to the hub-derived session world),
   its creation options (presets) and the interactive marker that keeps the
   server's idle reaper from dropping a human-attended client. The in-process
   client also carries the hub's session root from the run config; an
   attached socket client never sends `:session-dir` (the hub owns it). The
   hub derives the rest of the session world from the session cwd; no full
   config crosses the connection. The socket handshake and the in-process
   client consume the same fields through the connection world."
  [_config opts client]
  (cond-> (merge (select-keys opts invocation/run-override-keys)
                 {:cwd (str (fs/cwd))
                  :interactive? true
                  :create-opts (create-opts _config opts)})
    (and (runtime/local-client? client)
         (or (contains? _config :session-dir)
             (contains? opts :session-dir)))
    (assoc :session-dir (cfg/get-session-dir
                         (cfg/apply-cli-overrides _config opts)))))

(defn connect-session!
  "Open the composition's `:client` connection, register the run's session
   through the session protocol (resolve, continue or create) and return the
   handle the TUI reads through. Both transports take the same path: the
   client is the only access to sessions and agents, and the hub owns them.

   Returns `:engine`, `:client-conn` and the effective `:session` view."
  [ctx config opts]
  (let [client (or (srce/get ctx :client)
                   (throw (ex-info "the TUI needs a :client service on its ctx"
                                   {:type :kmet.app/no-client
                                    :ctx (:name ctx)})))
        conn (runtime/connect! client (connection-auth config opts client))]
    (try
      (let [session (runtime/session-for-command! conn (session-command conn opts))]
        {:engine (client-engine ctx config session conn)
         :client-conn conn
         :session session})
      (catch Throwable t
        (try (runtime/close! conn) (catch Throwable _ nil))
        (throw t)))))

(defn- build-layout*
  "The layout body behind `build-layout`. Create the TUI layout and return
   CoreState.

   CTX is the composition root the run reads its tool table and system prompt
   from. It is the required argument: the entry point passes the composition
   root it booted for the `:profile tui` run.

   OPTS is the run's (`interactive/run`'s): the session choice and the preset
   names a mode row gave its agent.

   CLEANUP is an atom that receives the connection pieces right after the
   client attached; `build-layout` uses it to unwind a failure."
  ([config ctx opts cleanup]
   (let [;; The client is the only access to the session: the hub owns the
        ;; live agent and the TUI renders the records it is sent. The hub
        ;; derives the session's skills, prompts and project settings from its
        ;; cwd; a local in-process run loads the process's user-scope resources,
        ;; while an attached socket client loads no local client resources.
         client-service (srce/get ctx :client)
         _ (when (runtime/local-client? client-service)
             (packages/load-global-resources!))
         connection (connect-session! ctx config opts)
         session (:session connection)
         {:keys [engine client-conn]} connection
         _ (reset! cleanup {:client-conn client-conn})
         ;; The hub derives the session config; its settings drive display too.
         config (merge config (runtime/config engine))
         model-record (runtime/model-record engine)
         cwd-atom (:cwd engine)
         ;; The terminal is created only after the session is open, so a
         ;; refused session cannot leave a terminal (or raw mode) behind.
         tui-term (term/create-terminal)
         t (tui/create-tui tui-term)

        ;; Migrate legacy keybinding ids in keybindings.edn (pi: migrations
        ;; runner calls migrateKeybindingsConfigFile at startup)
         _ (app-kb/migrate-keybindings-config-file!)

        ;; Initialize keybindings (global singleton for key-hint + input
        ;; handling); persisted overrides load from keybindings.edn
        ;; (pi: KeybindingsManager.create)
         _ (let [kmgr (app-kb/create-agent-keybindings-manager)]
             (tui-kb/set-global-keybindings! kmgr))

        ;; Components (define before agent state so on-event can reference them)
         sp1 (spacer/make-spacer 1)
        ;; Inline image display settings (pi: terminal.showImages /
        ;; terminal.imageWidthCells) — seeded here, then read live by every
        ;; image (tool results, message attachments) through the shared sub
         _ (reset! subs/image-settings-atom
                   {:show-images (cfg/get-show-images config)
                    :image-width-cells (cfg/get-image-width-cells config)})
        ;; no :theme — message components subscribe to ui.subs/theme-sub
        ;; themselves (Stage 5)
         tool-fn (if-let [tools (srce/get ctx :tools)]
                   (fn [name] (tool-registry/get-tool tools name))
                   (constantly nil))
         ch (make-app-chat-history
             config cwd-atom tool-fn
             {:repo-root-fn #(runtime/repo-root engine)
              :edit-preview-fn (hub-edit-preview engine)})
         pending-tool-comps (atom {})  ;; Pi: pendingTools Map (tool-call-id → comp)
         cs-ref (atom nil)             ;; CoreState, filled after layout (for :status events)

        ;; Context window of the active model — drives the footer % and the
        ;; proactive auto-compaction check (pi: state.model.contextWindow)
         ctx-window (or (:context-window model-record)
                        (:context-window config))
        ;; B.1: welcome header — ExpandableText with compact/full variants
        ;; (pi: builtInHeader), toggled by app.tools.expand
         hdr (let [mode (cfg/get-tool-display-mode config)]
               (expandable-text/make-expandable-text
                state/fmt-header-compact state/fmt-header-full
                :expanded? (= :expanded mode) :padding-x 1 :padding-y 0))
        ;; B.2: loaded resources between header and chat (pi: showLoadedResources)
         lr (loaded-resources/make-loaded-resources :theme (config-theme config)
                                                    :expanded? (= :expanded (cfg/get-tool-display-mode config)))
        ;; B.3: queued steering/follow-up display (pi: updatePendingMessagesDisplay)
         pm (pending-messages/make-pending-messages
             :hint (status/fmt-key-display (app-kb/key-text "app.message.dequeue")))
        ;; B.5: editor dynamic height — max(5, rows*0.3) via :terminal-rows;
        ;; the fixed :height fallback stays at the default 12;
        ;; border color reflects the current thinking level (pi: updateEditorBorderColor)
         ed (editor/make-editor :padding-x (cfg/get-editor-padding-x config)
                                :autocomplete-max-visible (cfg/get-autocomplete-max-visible config)
                                :terminal-rows (fn [] (term/rows @(:terminal t)))
                                :border-fn (th/get-thinking-border-color
                                            (config-theme config)
                                            (or (runtime/thinking-level engine) :off)))
        ;; B.6: footer data provider + footer (pi: FooterComponent; the
        ;; model line wraps to its own line when the stats line is too narrow)
         fdp (fdp/make-footer-data-provider
              :cwd-atom cwd-atom
              :session session
              :provider-count (count (distinct (map :provider (model-catalog/scoped-or-available-models engine))))
             ;; Context window from the hub model record, falling back to the
             ;; settings value when the model is unknown (pi footer
             ;; contextPercentDisplay)
              :context-window ctx-window
              :model (runtime/model engine) :provider (runtime/provider engine) :thinking (runtime/thinking-level engine)
             ;; pi: the thinking suffix renders only for reasoning models
              :reasoning (boolean (:reasoning model-record))
              ;; the branch comes from the hub world, never a client git process
              :git-branch-fn (fn [_cwd] (runtime/git-branch engine)))
         ftr (footer/make-footer :theme (config-theme config)
                                 :provider fdp
                            ;; pi: the "(auto)" badge reflects the autoCompact
                            ;; setting; overflow-only recovery doesn't count
                                 :auto-compact (get (runtime/run-options engine)
                                                    :auto-compact
                                                    (get config :auto-compact true)))

        ;; Core state (status-indicator/status-root filled in after layout)
        ;; the active editor lives behind an atom so custom editors can swap
        ;; in; the focus home reads both atoms at restore time so a mounted
        ;; dock selector outranks the editor (tui-set-focus-home!)
         current-editor-atom (atom ed)
         dock-stack (atom [])
         cs (state/map->CoreState {:tui t
                                   :ctx ctx
                                   :engine engine
                                   :session-id (atom (:id session))
                                   :client-conn client-conn
                                  ;; the mode's one subscription to the agent's
                                  ;; events; teardown disposes it
                                   :event-subscription (atom nil)
                                   :gap-resync? (atom false)
                                   :chat-history ch
                                   :editor ed
                                   :current-editor-atom current-editor-atom
                                   :header-comp hdr
                                   :loaded-resources-comp lr
                                   :anim-timer (atom nil)
                                   :footer-comp ftr
                                   :footer-provider fdp
                                   :status-indicator nil
                                   :status-current (atom nil)
                                   :status-root nil
                                   :pending-messages-comp pm
                                   :pending-tool-comps pending-tool-comps
                                   :bash-running? (atom false)
                                   :bash-components (atom {})
                                   :pending-bash-components (atom [])
                                   :pending-messages-container (container/make-container [pm])
                                   :dock-stack dock-stack})]

    ;; Initial loaded-resources sections (rebuilt on /reload)
     (loaded-resources/loaded-resources-set-sections!
      lr (resources/build-loaded-resource-sections engine))

    ;; Focus editor
     (tui/tui-set-focus t ed)
    ;; Terminal focus fallback: when nothing capturing holds input, keys
    ;; return to the dock's top focus target if one is mounted, else the
    ;; ACTIVE editor - resolved through atoms so swaps stay live
    ;; (tui-set-focus-home!)
     (tui/tui-set-focus-home! t #(or (dock/top-focus-target (deref dock-stack))
                                     (deref current-editor-atom)))

    ;; Hardware cursor: the setting wins over the KMET_HARDWARE_CURSOR env
    ;; default (pi: showHardwareCursor)
     (tui/tui-set-show-hardware-cursor! t (cfg/get-show-hardware-cursor config))

    ;; clear-on-shrink: the setting wins over the KMET_CLEAR_ON_SHRINK env
    ;; default (pi: terminal.clearOnShrink)
     (tui/tui-set-clear-on-shrink! t (cfg/get-clear-on-shrink-snapshot config))

    ;; Register builtin slash commands (autocomplete dropdown + dispatch)
     (builtins/register-builtin-commands! config (constantly ctx))

    ;; Autocomplete provider: slash commands + prompt templates + skill
    ;; commands + file paths
     (editor/editor-set-autocomplete-provider! ed
                                               (ac/make-combined-provider
                                                :commands-fn #(ui-registry/autocomplete-commands engine)
                                               ;; a fn: path completion follows a session switch's cwd
                                                :base-path #(fdp/fdp-get-cwd fdp)))
     (editor/editor-set-autocomplete-theme! ed (th/get-select-list-theme (config-theme config)))

    ;; Status indicator: the default editor embeds the active status in its
    ;; own top border (pi: embedWorkingStatus); the standalone layer above
    ;; the editor only appears for a custom editor without a top-border fn.
     (let [si (status-indicator/make-status-indicator
               :theme (config-theme config)
              ;; Embedded color (pi: showWorkingStatusIndicator's colorFn):
              ;; while the ACTIVE editor carries the status, the spinner and
              ;; message take the editor border color — the thinking level —
              ;; resolved per call, so a level change recolors without
              ;; reinstalling; standalone keeps the accent/muted pair.
               :border-color-fn
               (fn []
                 (let [active @current-editor-atom]
                   (when (status-indicator/editor-embeds-status? active)
                     (when-some [bf (:border-fn active)] @bf)))))
          ;; Theme controller (pi: InteractiveThemeController) — created in
          ;; the layout so CoreState carries it for all handlers (slash
          ;; commands, /reload, extension registry); applies the configured
          ;; theme, drives auto light/dark sync via color-scheme
          ;; notifications, and re-themes the app components live on change
          ;; (the on-changed callback — pi: notifyChanged → onChanged). The
          ;; callback runs only after the layout is fully bound.
           tc (theme-ctrl/make-theme-controller
               t config
               (fn [msg] (tui/tui-flash! t msg :duration-ms 3000))
               (fn []
                 (let [current-theme (th/get-current-theme)]
                  ;; key hints read the live theme themselves (kmet.app.keybindings)
                  ;; transcript components subscribe to ui.subs/theme-sub —
                  ;; no walk needed (Stage 5); footer/indicator/resources
                  ;; keep their setter paths
                   (footer/footer-set-theme! ftr current-theme)
                   (status-indicator/status-indicator-set-theme! si current-theme)
                   (loaded-resources/loaded-resources-set-theme! lr current-theme)
                   (expandable-text/expandable-text-rebuild! hdr)
                   (editor/editor-set-autocomplete-theme!
                    ed (th/get-select-list-theme current-theme))
                  ;; the editor's dynamic border is a border-fn baked at
                  ;; construction — re-style it from the active theme so the
                  ;; most prominent themed element changes with the palette
                   (reset! (:border-fn ed)
                           (th/get-thinking-border-color
                            current-theme (or (runtime/thinking-level engine) :off)))
                   (tui/tui-request-render t))))
           cs (assoc cs :status-indicator si :theme-controller tc)
          ;; The default editor renders the session status in its first
          ;; line — its top border (pi: CustomEditor renderTopBorder). The
          ;; hook reads the live status per render, so swaps and spinner
          ;; ticks repaint with the normal frame.
           _ (editor/editor-set-top-border-fn!
              ed
              (fn [{:keys [width hidden-line-count rule border-fn]}]
                (status-indicator/editor-top-border
                 {:indicator (status/current-status-indicator cs)
                  :width width
                  :hidden-line-count hidden-line-count
                  :rule rule
                  :border-fn border-fn})))
          ;; Pi layout (interactive-mode.ts setupUiLayout): the TUI root is a
          ;; single flat document — the transcript (header, loaded resources,
          ;; chat) followed top-to-bottom by pending messages, status, widgets
          ;; above the editor, editor, widgets below, footer. The render loop
          ;; keeps the viewport pinned to the document end: when the document
          ;; grows past the screen height it scrolls natively into the
          ;; terminal scrollback, so the whole interface scrolls together and
          ;; the editor (document end) stays visible at the bottom.
           header-container (container/make-container [sp1 hdr sp1])
           loaded-resources-container (container/make-container [lr])
           chat-container (container/make-container [ch])
           document-container (container/make-container [header-container
                                                         loaded-resources-container
                                                         chat-container])
          ;; The screen fill (kmet.tui.components.filler): the document pass
          ;; expands it to the height the transcript leaves unused, so the
          ;; dock — pending messages, status, widgets, editor, footer — stays
          ;; at the screen end. A transcript that loses a line (a streaming
          ;; reflow) grows the fill instead of pushing the editor up and
          ;; leaving blank rows below it: the empty lines land between the
          ;; chat and the editor.
           fill (filler/make-fill)
           pending-messages-container (:pending-messages-container cs)
          ;; extension widget registries (pi: renderWidgets' maps) — read
          ;; tracked by the widget-area roots below, mutated by :set-widget
           widgets-above-atom (atom {})
           widgets-below-atom (atom {})
          ;; The status layer as a mounted DSL tree (dsl.md stage 4): the
          ;; root's reaction re-derives when :status-current swaps, and
          ;; reconcile swaps the child record — no clear/add dance. It
          ;; renders nothing while the active editor embeds the status in
          ;; its top border (the default editor), and the standalone
          ;; indicator otherwise (custom editors).
           status-root (hikap/root (status-indicator/make-status-area (:status-current cs)
                                                                      si
                                                                      (:current-editor-atom cs)))
          ;; Widget areas as mounted DSL trees (dsl.md stage 4, pi:
          ;; renderWidgets): the widget maps are read tracked, so a
          ;; :set-widget swap re-derives exactly once; the leading spacer is
          ;; a tree element reused across passes via the equal-props
          ;; fast-path (the hand-built default Spacer retires).
           widgets-above-root (hikap/root
                               (ui-registry/make-widget-area-above widgets-above-atom))
           widgets-below-root (hikap/root
                               (ui-registry/make-widget-area-below widgets-below-atom))
          ;; The editor dock as a mounted DSL tree (dsl.md stage 4): the
          ;; root re-derives when :dock-stack or the active editor swaps —
          ;; selectors mount/unmount through pure atom writes.
           dock-root (hikap/root (dock/make-dock-area (:dock-stack cs)
                                                      (:current-editor-atom cs)))
           cs (assoc cs :status-root status-root
                     :dock-root dock-root)]

      ;; Add components in pi's layout-root order: the transcript document
      ;; first, then the screen fill, then the dock children top-to-bottom
      ;; (pending messages, status, widgets above, editor, widgets below,
      ;; footer)
       (tui/tui-add-child t document-container)
       (tui/tui-add-child t fill)
       (tui/tui-add-child t pending-messages-container)
       (tui/tui-add-child t status-root)
       (tui/tui-add-child t widgets-above-root)
       (tui/tui-add-child t dock-root)
       (tui/tui-add-child t widgets-below-root)
       (tui/tui-add-child t ftr)

      ;; Global quit (app.quit, ctrl+q by default): the input-listener chain
      ;; runs before the overlay modality guard and focus dispatch, so the
      ;; shortcut quits from anywhere — editor, selector, dialog included.
      ;; Registered before the heal listener so a quit key skips it.
       (tui/tui-add-input-listener t (turn/global-quit-listener t))

      ;; Heal a stale scrollback on the next keystroke when idle (see
      ;; heal-stale-scrollback-when-idle!): short of a scroll event, input is
      ;; the only signal that the user is back at the bottom, and any render
      ;; already pulls the inline viewport there anyway.
       (tui/tui-add-input-listener
        t
        (fn [_data] (turn/heal-stale-scrollback-when-idle! cs) nil))

      ;; Wire editor submit (pi: setupEditorSubmitHandler — the clear
      ;; order is part of the contract, see make-editor-submit-handler)
       (editor/editor-set-on-submit! ed (make-editor-submit-handler cs))

      ;; Editor actions (pi: CustomEditor.onAction) — app keybindings dispatched
      ;; through the editor's action system, which also checks the autocomplete
      ;; dropdown state (e.g. escape closes the dropdown instead of cancelling)
       (editor/editor-set-on-action! ed "app.interrupt"
        ;; pi: onEscape — abort the running agent turn or bash command
                                     (fn [] (turn/handle-cancel cs)))
       (editor/editor-set-on-action! ed "app.exit"
                                     (fn [] (tui/tui-stop t)))
      ;; pi: handleCtrlZ — hand the terminal back, stop the process group
      ;; (SIGTSTP), and restart the TUI when the shell resumes us (SIGCONT)
       (editor/editor-set-on-action! ed "app.suspend"
                                     (fn [] (handle-suspend cs)))
      ;; Force a clearing full redraw on demand — the escape hatch for a
      ;; corrupted or stale screen/scrollback, and the same heuristic rebuild
      ;; the suspend/resume path uses (tui-request-render with force).
       (editor/editor-set-on-action! ed "app.view.forceRedraw"
                                     (fn [] (tui/tui-request-render t true)))
      ;; pi: handleCtrlC — single ctrl+c clears the editor, double within
      ;; 500ms quits
       (let [last-ctrl-c (atom 0)]
         (editor/editor-set-on-action! ed "app.clear"
                                       (fn []
                                         (let [now (concurrent/monotonic-ms)]
                                           (if (< (- now @last-ctrl-c) 500)
                                             (tui/tui-stop t)
                                             (do (reset! last-ctrl-c now)
                                                 (editor/editor-set-text! ed "")
                                                 (tui/tui-request-render t)))))))
       (editor/editor-set-on-action! ed "app.tools.expand"
                                     (fn []
          ;; pi: the same toggle drives tool expansion, the builtInHeader and
          ;; the loaded-resources sections; extended: ctrl+o cycles collapsed →
          ;; quiet → expanded (the ask dialog's listener calls the same cycle).
                                       (cycle-tool-display! cs)))
       (editor/editor-set-on-action! ed "app.thinking.toggle"
                                     (fn []
          ;; extended: ctrl+t cycles the three display modes (pi only toggles
          ;; hideThinkingBlock); the status line names the new mode and the
          ;; setting persists so the state survives restarts (write errors are
          ;; recorded — the cycle still applies)
                                       (let [mode (chat-history/chat-history-cycle-thinking-mode! ch)]
                                         (try (runtime/save-setting! (:engine cs) [:thinking-mode] mode)
                                              (catch Exception e
                                                (debug/log "Failed to persist thinking-mode: " e)))
                                         (chat-history/chat-history-show-status! ch
                                                                                 (str "Thinking blocks: " (name mode)))
                                         (turn/request-global-reflow-render! cs))))
      ;; pi: cycleThinkingLevel — Shift+Tab cycles through available levels
       (editor/editor-set-on-action! ed "app.thinking.cycle"
                                     (fn []
                                       (if-let [next-level (runtime/cycle-thinking-level! (:engine cs))]
                                         (do (try (runtime/save-setting! (:engine cs) [:thinking] next-level)
                                                  (catch Exception e
                                                    (debug/log "Failed to persist thinking level: " e)))
                                             (sync-footer-model! cs)
                                             (state/update-editor-border-color! cs next-level)
                                             (chat-history/chat-history-show-status! ch (str "Thinking level: " (name next-level)))
                                             (tui/tui-request-render t))
                                         (chat-history/chat-history-show-status! ch "Current model does not support thinking"))))
       (editor/editor-set-on-action! ed "app.editor.external"
                                     (fn [] (handle-external-editor cs)))
      ;; B.3: Alt+Enter queues a follow-up (pi: handleFollowUp); Alt+Up
      ;; restores queued messages to the editor (pi: handleDequeue)
       (editor/editor-set-on-action! ed "app.message.followUp"
                                     (fn [] (turn/handle-follow-up cs)))
       (editor/editor-set-on-action! ed "app.message.dequeue"
                                     (fn [] (turn/handle-dequeue cs)))
      ;; Model selection/cycling (pi: onAction selectModel/cycleModelForward/
      ;; cycleModelBackward — the session scoped list feeds cycling (set via
      ;; /scoped-models, seeded from --models / settings :models); without
      ;; scoped models all available models cycle; a scoped entry may switch
      ;; the provider)
       (editor/editor-set-on-action! ed "app.model.select"
                                     (fn [] (show-model-selector cs)))
       (editor/editor-set-on-action! ed "app.model.cycleForward"
                                     #(cycle-model-action! cs 1))
       (editor/editor-set-on-action! ed "app.model.cycleBackward"
                                     #(cycle-model-action! cs -1))

      ;; Initialize footer (header content is produced lazily by the
      ;; ExpandableText fns on first render)
       (state/update-footer! cs)

      ;; Extension UI registry (pi: ExtensionUIContext) — the local terminal
      ;; output/component surface; the event handler applies session stream
      ;; `:ui-request`/`:ui-state` records through it. Kept on CoreState so
      ;; record handlers resolve it without a process-wide extension binding.
       (let [extension-ui (ui-registry/build-extension-ui-registry
                           {:tui t :cs cs}
                           {:ed ed :ftr ftr :hdr hdr :ch ch
                            :sp1 sp1 :fdp fdp
                            :header-container header-container
                            :widgets-above-atom widgets-above-atom
                            :widgets-below-atom widgets-below-atom}
                           tc)]
         ;; Expose the fully-built CoreState to the agent on-event handler (for
         ;; :status events) — after the layout assocs so the status
         ;; indicator/container and theme controller are present
         (runtime/set-local-ui! engine extension-ui)
         (reset! cs-ref (assoc cs :extension-ui extension-ui)))

      ;; The loop's events on this agent's ctx are the front end's stream
      ;; (pi: the TUI session's event handlers): streaming deltas, the run's
      ;; lifecycle, compaction and the settle that ends the turn. One
      ;; subscription for the whole vocabulary, after cs-ref so a handler
      ;; resolves the built CoreState.
       (let [handler (make-agent-event-handler
                      {:chat-history ch :tui t :cs-ref cs-ref
                       :pending-tool-comps pending-tool-comps})]
         (reset! (:event-subscription cs)
                 (when client-conn
                   (runtime/subscribe! client-conn "tui" handler)
                   (fn [] (runtime/close! client-conn)))))

      ;; Restore a --continue session into the chat history AND the agent
      ;; context (pi: renderInitialMessages from buildContextEntries) — the
      ;; agent's in-memory messages must mirror the session branch or the
      ;; next LLM call loses the whole restored conversation (steered and
      ;; follow-up messages included)
       (when (and session (seq @(:entries session)))
         (session-admin/restore-session! cs session true))

       cs))))

(defn build-layout
  "Create TUI layout and return CoreState.

   A failure after the client attached unwinds the connection here: the client
   is closed, detaching the session; the hub keeps it alive for other
   clients."
  ([config ctx] (build-layout config ctx nil))
  ([config ctx opts]
   (let [pieces (atom nil)]
     (try
       (build-layout* config ctx opts pieces)
       (catch Throwable t
         (when-let [p @pieces]
           (unwind-session! p))
         (throw t))))))
