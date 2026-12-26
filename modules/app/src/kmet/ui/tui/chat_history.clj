(ns kmet.ui.tui.chat-history
  "ChatHistoryComponent — data-driven chat history.
   Holds messages as plain maps in a single messages-atom (the single source
   of truth); each message map carries its :component. Render derives the
   component tree from the data on each pass, delegating to the per-message
   component caches. There is no parallel children bookkeeping and no
   child→message reverse-engineering — persistence reads the atom directly."
  (:require [clojure.string :as str]
            [kmet.reakt.core :as r]
            [kmet.tui.protocols :as protocols]
            [kmet.tui.theme :as theme]
            [kmet.tui.hikap :as h]
            [kmet.ui.tui.subs :as subs]
            [kmet.ui.tui.user-message :as um]
            [kmet.ui.tui.assistant-message :as am]
            [kmet.ui.tui.tool-execution :as te]
            [kmet.ui.tui.custom-message :as cm]
            [kmet.ui.tui.summary-message :as summary-message]
            [kmet.ui.tui.image-block :as image-block]
            [kmet.ui.tui.skill-message :as skill-message]
            [kmet.app.skill-block :as skill-block]
            [kmet.tui.macros :refer [defcomponent]]))

;; ─── Info component at top ─────────────────────────────────────────────────

(defn- make-info-msg
  "Create a CustomMessageComponent for the top info banner.
   Supports :collapsed-content / :expanded-content variants (pi: ExpandableText),
   an :expanded? flag to restore a previously expanded banner, and :images."
  [msg output-pad-atom]
  (when msg
    (let [comp (cm/make-custom-message :label (:label msg)
                                       :content (:content msg "")
                                       :images (:images msg)
                                       :output-pad-atom output-pad-atom)]
      (when (and (some? (:collapsed-content msg))
                 (some? (:expanded-content msg)))
        (cm/custom-message-set-collapsible-content! comp
                                                    (:collapsed-content msg) (:expanded-content msg))
        (when (:expanded? msg)
          (cm/custom-message-set-expanded! comp true)))
      comp)))

;; ─── Render helpers (defined before the record) ────────────────────────────

(declare content->user-text)

(defn- message-skill-block
  "The parsed skill invocation on a message map, or nil. Attached once when
   a user message enters the transcript (:skill-block, see with-skill-block);
   a map built directly by a test or an extension is parsed here instead.
   Never parsed on a render pass: the block is immutable message data."
  [m]
  (if (contains? m :skill-block)
    (:skill-block m)
    (skill-block/parse (content->user-text (:content m "")))))

(defn- full-skill-block-role?
  "True when a :user message renders as a BARE skill invocation (its
   content parses as a skill block with no trailing user message) — in
   quiet mode it joins the tool run instead of breaking it. A block with
   trailing args also renders a user box below the skill line, so the run
   must break there. Plain data check on the message map (no component
   reverse-engineering)."
  [m]
  (and (= :user (:role m))
       (boolean
        (when-let [block (message-skill-block m)]
          (empty? (:user-message block))))))

(defn- silent-tool-call-assistant?
  "True when an :assistant message carries tool calls but no text/thinking
   of its own — it renders nothing (its ToolExecutionComponents are the
   visuals, pi: hasToolCalls), so in quiet mode it must neither open nor
   break the tool run. Plain data check (the finalized shape carries plain
   strings; the live shape carries content atoms)."
  [m]
  (and (= :assistant (:role m))
       (or (seq (:tool-calls m)) (:tool-calls? m))
       (let [text (if-let [a (:text-atom m)] @a (:content m ""))
             thinking (if-let [a (:thinking-atom m)] @a (:thinking m ""))]
         (and (empty? (str/trim (str text)))
              (empty? (str/trim (str thinking)))))))

(def ^:private separator-lines
  "The blank line that opens a message group — ONE shared object, so a
   separator is a part whose identity never changes (the transcript's lines
   cache reads part identity)."
  [""])

(defn- message-parts
  "The transcript's parts, in render order: separator-lines (when a message
   needs a leading blank line) then the message component's own line vector.

   A user message that follows any earlier content gets a leading blank line
   (the Spacer(1) the old container model stored explicitly). The info banner
   counts as earlier content, so the first user message after the banner gets
   the same separator as subsequent ones — the banner's box padding alone
   doesn't read as a visible gap between two boxed messages. In quiet mode a
   tool run renders as bare grouped lines (no per-entry separator of its
   own), so the separator moves here: a quiet run-opening entry gets the
   blank line, while continuation lines inside the run render with no
   separator. A :user message that renders as a bare skill invocation joins
   the run.

   The separator is a PART, not a join rule: the grouping decision then can
   only change the result by changing the parts sequence, so the transcript's
   line cache (protocols/concat-cached, keyed on [width]) cannot serve a
   stale order — including a live message map flipping :tool-calls?, which
   changes how the NEXT message's run is opened."
  [msgs width banner-present? quiet?]
  (persistent!
   (loop [msgs msgs, seen-any? banner-present?, in-quiet-run? false, acc (transient [])]
     (if-let [m (first msgs)]
       (let [lines (protocols/render (:component m) width)
             run-member? (and quiet?
                              (or (#{:tool :skill} (:role m))
                                  (full-skill-block-role? m)))
             ;; a tool-call-only assistant message renders nothing (its
             ;; tools are the visuals) — invisible, so it neither opens
             ;; nor breaks the run (data check, not a render-emptiness
             ;; probe: a mid-stream orchestration artifact must not depend
             ;; on what this width happens to render)
             invisible? (silent-tool-call-assistant? m)
             run-open? (and run-member? (not in-quiet-run?))
             sep? (or (and (= :user (:role m)) seen-any? (not run-member?))
                      run-open?)
             acc (if sep? (conj! acc separator-lines) acc)]
         (recur (rest msgs) true
                (if invisible? in-quiet-run? run-member?)
                (conj! acc lines)))
       acc))))

;; ─── ChatHistoryComponent record ───────────────────────────────────────────

;; chat-history-clear! is defined below the record; the dispose method
;; delegates to it.
(declare chat-history-clear!)

(defcomponent ChatHistoryComponent
              [messages-atom  ;; atom of vec of message maps, each with :component
               info-comp-atom  ;; atom of CustomMessageComponent or nil
               output-pad-atom
               cwd-fn          ;; 0-arg fn → the runtime cwd for tool components
                               ;; (pi: ToolRenderContext.cwd — path displays are
                               ;; relative to the session's cwd)
               tool-fn         ;; 1-arg fn name → tool definition map, or nil
                               ;; (pi: ToolRenderContext's tool registry): the
                               ;; history takes the lookup from its caller, so
                               ;; this layer never reaches a tool registry
               repo-root-fn    ;; 0-arg fn → hub package root (README.md dir) or nil;
                               ;; nil means standalone renderers fall back locally
               edit-preview-fn ;; 3-arg fn (raw path, cwd, edits) → preview map,
                               ;; or nil for the standalone local fallback
               streaming-atom  ;; atom of streaming message map or nil
               tools-expanded-atom   ;; tool display mode: :collapsed | :expanded | :quiet
                                      ;; (pi: toolOutputExpanded, extended with quiet)
               thinking-mode-atom    ;; display mode: :visible | :stream-last | :hidden
                                     ;; (pi has only hideThinkingBlock; kmet extends it)
               hidden-label-atom     ;; label shown in place of hidden thinking (pi: hiddenThinkingLabel)
               lines-cache]          ;; render memo (protocols/cached-lines)

  (render [_this width]
    ;; every message renders (each at its own cache); the parts — separators
    ;; included — let an unchanged transcript come back without a copy
    (let [info @info-comp-atom
          info-lines (when info (protocols/render info width))
          parts (message-parts @messages-atom width (some? info)
                               (= :quiet @tools-expanded-atom))
          parts (if info-lines (into [info-lines] parts) parts)]
      (protocols/cached-lines lines-cache [width] parts)))

  (dispose [_this]
    ;; tui-clear/container disposal must cascade into the messages, or a
    ;; dropped chat history leaves every message component rooted
    (chat-history-clear! _this))

  (invalidate [_this]
    (when-let [i @info-comp-atom] (protocols/invalidate i))
    (doseq [m @messages-atom] (protocols/invalidate (:component m)))))

;; ─── Construction ──────────────────────────────────────────────────────────

(declare normalize-tool-display-mode)
(declare normalize-thinking-mode)

(defn make-chat-history
  "Create a ChatHistoryComponent. Message components subscribe to
   ui.subs/theme-sub themselves — no theme is threaded through (Stage 5).
   Options:
     :output-pad       — horizontal padding for boxed messages (default 1)
     :thinking-mode     — initial thinking-block display mode (default
                         :visible; pi's hideThinkingBlock extended with
                         :stream-last; loaded from settings at startup)
     :tool-display-mode — initial tool display mode (default :collapsed;
                         loaded from settings at startup)
     :cwd-fn           — 0-arg fn returning the runtime working directory for
                         tool components (default: the process cwd)
     :tool-fn          — 1-arg fn name → tool definition map, supplying a tool's
                         own :render-call/:render-result/:render-shell/:status/
                         :title (extension tools win over the builtin
                         renderers). Default: none — tool results then render
                         through the builtin renderers, so a caller that wants
                         a tool's own rendering must pass this.
     :repo-root-fn     — 0-arg fn returning the hub's package root for the
                         runtime cwd, or nil for the standalone local fallback
     :edit-preview-fn  — 3-arg fn computing the edit preview on the hub, or nil
                         for the standalone local fallback"
  [& {:keys [output-pad thinking-mode tool-display-mode cwd-fn tool-fn
             repo-root-fn edit-preview-fn]
      :or {output-pad 1 thinking-mode :visible tool-display-mode :collapsed
           cwd-fn #(or (System/getProperty "user.dir") ".")
           tool-fn (constantly nil)}}]
  (map->ChatHistoryComponent {:messages-atom (atom [])
                              :info-comp-atom (atom nil)
                              :output-pad-atom (atom output-pad)
                              :cwd-fn cwd-fn
                              :tool-fn tool-fn
                              :repo-root-fn repo-root-fn
                              :edit-preview-fn edit-preview-fn
                              :streaming-atom (atom nil)
                              :tools-expanded-atom (atom (normalize-tool-display-mode tool-display-mode))
                              :thinking-mode-atom (atom (normalize-thinking-mode thinking-mode))
                              :hidden-label-atom (atom "Thinking...")
                              :lines-cache (atom nil)}))

;; ─── Adding messages ──────────────────────────────────────────────────────

(defn- content->display-text
  "Convert message content (string or block vector) to a display string.
   Handles :text blocks, :tool_result blocks (:content) and image blocks
   (pi renders image thumbnails; here a placeholder)."
  [content]
  (cond
    (string? content) content
    (nil? content) ""
    :else
    (str/join "\n"
              (for [b content]
                (cond
                  (or (= (:type b) :image) (= (:type b) "image"))
                  (str "[image " (or (:mime-type b) "?") "]")
                  :else
                  (or (:content b) (:text b) ""))))))

(defn- content->user-text
  "Display text of a user message's content: text blocks only — image
   blocks render as their own image elements (image-block), not as inline
   placeholders (pi: getUserMessageText)."
  [content]
  (cond
    (string? content) content
    (nil? content) ""
    :else (str/join "\n" (for [b content
                               :when (not (contains? #{:image "image"} (:type b)))]
                           (or (:content b) (:text b) "")))))

(defn- make-plain-msg
  "Spacer(1) + plain Text pair — pi's showError/showWarning: a
   dim/error/warning line with no background box."
  [text]
  (h/root [:container {}
           [:spacer {:lines 1}]
           [:text {:text text :padding-x 1 :padding-y 0}]]))

(defn- make-plain-md-msg
  "Spacer(1) + Markdown tinted with DEFAULT-STYLE-FN — pi's compaction
   summaries and unknown-role content render as Markdown."
  [text theme default-style-fn]
  (h/root [:container {}
           [:spacer {:lines 1}]
           [:markdown {:text text
                       :theme (theme/get-markdown-theme theme)
                       :default-style default-style-fn
                       :padding-x 0}]]))

;; ─── Status line (pi: showStatus) ──────────────────────────────────────────

;; StatusLine — a dim status entry appended to the chat (pi: showStatus
;; appends Spacer(1) + Text to the chat container). Like pi's Text, long
;; statuses wrap instead of truncating. No component kind — kind-based
;; dispatch (toggles, theme application) returns nil for it. TEXT-ATOM holds
;; the styled string: show-status rewrites the trailing entry by reset!ting
;; it and the root body re-derives the tag (the in-place update the inner
;; Text's atom used to carry).
(defcomponent StatusLine [text-atom root]
  (render [this width] (protocols/render (:root this) width))
  (invalidate [_this] (protocols/invalidate (:root _this)))
  (dispose [_this] (protocols/dispose (:root _this))))

(defn- make-status-line
  "Create a StatusLine for a status message (pi: showStatus — a Spacer(1)
   plus a dim, wrapping line)."
  [message]
  (let [text-atom (atom (theme/dim message))]
    (map->StatusLine
     {:text-atom text-atom
      :root (h/root (fn [_]
                      [:container {}
                       [:spacer {:lines 1}]
                       [:text {:text (r/tracked-deref text-atom)
                               :padding-x 1
                               :padding-y 0}]]))})))

(defn- make-user-msg
  "The component for a :user message. A message whose content is an expanded
   skill block (`/skill:name …`) renders as a skill invocation message
   instead of dumping the XML wrapper and the whole skill body into the
   transcript — the trailing args (if any) stay a normal user message below
   it, exactly as pi splits the two (pi: parseSkillBlock +
   SkillInvocationMessageComponent). Attached image blocks render inline."
  [msg output-pad-atom tools-expanded-atom]
  (let [text (content->user-text (:content msg ""))
        ;; parsed once at insertion (with-skill-block); a directly built
        ;; message map is parsed here instead — never per render pass
        block (message-skill-block msg)
        ;; live messages carry image blocks inside :content; the session
        ;; replay path attaches them as the message's :images (its content is
        ;; already flattened to text) — accept both
        images (into (vec (:images msg))
                     (image-block/content-images (:content msg)))]
    (if block
      (let [args (:user-message block)]
        (skill-message/make-skill-invocation-message
         :skill-block block
         :tools-expanded-atom tools-expanded-atom
         :output-pad-atom output-pad-atom
         ;; the trailing args render as a user message below; images attached
         ;; to the invocation ride along with it (image-only attachments get
         ;; one too, with empty text)
         :user-message (when (or (seq args) (seq images))
                         (um/make-user-message :text (or args "")
                                               :images images
                                               :output-pad-atom output-pad-atom))))
      (um/make-user-message :text text :images images
                            :output-pad-atom output-pad-atom))))

(defn- content->custom-text
  "Display text of a custom message's content (pi: CustomMessageComponent
   default rendering — text blocks only; strings pass through)."
  [content]
  (cond
    (string? content) content
    (nil? content) ""
    :else (str/join (for [b content
                          :when (= :text (:type b))]
                      (:text b)))))

(defn- message-context
  "The atoms and lookups every message component shares — read off the history
   once per message instead of at each call site."
  [ch]
  {:output-pad-atom (:output-pad-atom ch)
   :tools-expanded-atom (:tools-expanded-atom ch)
   :thinking-mode-atom (:thinking-mode-atom ch)
   :hidden-label-atom (:hidden-label-atom ch)
   :cwd-fn (:cwd-fn ch)
   :tool-fn (:tool-fn ch)
   :repo-root-fn (:repo-root-fn ch)
   :edit-preview-fn (:edit-preview-fn ch)})

(defn- make-component-for-msg
  "Create the appropriate component for a message map, given the history's
   shared context (message-context). For tool messages, the context's :tool-fn
   resolves the tool definition whose render functions win over the builtin
   ones.
   Assistant messages SHARE the chat history's thinking-mode/hidden-label
   atoms (pi: hideThinkingBlock / hiddenThinkingLabel, extended with
   :stream-last) — a toggle is one reset! that invalidates every message at
   once; tool, skill, and summary
   components share the tools-expanded toggle atom the same way, and every
   boxed component is handed the history's output-pad atom (a pad change is
   one reset! the records read at render). A message
   carrying a pre-built :component (extension renderers returning a
   component directly, and replay-built :bash executions) uses it as-is.
   :custom messages render through the default labeled box (a registered
   message renderer arrives as :component) and honor the display flag, and
   :compaction / :branch-summary render as collapsible summary boxes."
  [msg {:keys [output-pad-atom tools-expanded-atom thinking-mode-atom
               hidden-label-atom cwd-fn tool-fn repo-root-fn edit-preview-fn]}]
  (let [thm @subs/theme-sub]
    (cond
    ;; Pre-built component — extension entry/message renderers may return a
    ;; bare component (pi: renderers produce components); the interactive
    ;; wraps those as {:component comp}. :bash messages carry theirs too.
      (:component msg) (:component msg)

      :else
      (case (:role msg)
        :user (make-user-msg msg output-pad-atom tools-expanded-atom)
        :assistant (am/make-assistant-message
                  ;; content atoms come from the message map (with-assistant-data
                  ;; created them) — one home, owned by the data layer (§3.2)
                    :text-atom (:text-atom msg)
                    :thinking-atom (:thinking-atom msg)
                    :tool-calls? (boolean (seq (:tool-calls msg)))
                    :output-pad-atom output-pad-atom
                    :thinking-mode-atom thinking-mode-atom
                    :thinking-active-atom (:thinking-active-atom msg)
                    :hidden-label-atom hidden-label-atom)
        :tool (let [name (or (:tool-name msg) (:name msg) "")
                    tool (tool-fn name)
                    comp (te/make-tool-execution
                          :name name
                          :args (:arguments msg {})
                          :content (content->display-text (:content msg ""))
                          :is-error (:is-error msg false)
                          :truncation (:truncation msg)
                          :details (:details msg)
                          :output-pad-atom output-pad-atom
                          ;; pi: ToolRenderContext.cwd — path displays resolve
                          ;; against the runtime cwd (the session's), not the
                          ;; process cwd
                          :cwd (when cwd-fn (cwd-fn))
                          :repo-root (when repo-root-fn (repo-root-fn))
                          :repo-root-provided? (some? repo-root-fn)
                          :edit-preview-fn edit-preview-fn
                          :tools-expanded-atom tools-expanded-atom
                        ;; pi: ToolDefinition.renderCall/renderResult — the
                        ;; record's fns (extension tools) win over the
                        ;; builtin renderers; both get the ToolRenderContext
                        ;; map (tool-execution-context). :title feeds the
                        ;; quiet one-liner (nil → the tool name).
                          :render-call-fn (:render-call tool)
                          :render-result-fn (:render-result tool)
                          :render-shell (:render-shell tool)
                          ;; tool :status — truthy keeps the tail state line
                          ;; (Elapsed/Took, error marker); absent = none
                          :status (:status tool)
                          :title-fn (:title tool))]
            ;; a paired rebuild carries the call id so the render context's
            ;; :tool-call-id matches the live/replay paths (extension
            ;; renderers may key on it)
                (when-let [id (:tool-call-id msg)]
                  (reset! (:tool-call-id-atom comp) id))
            ;; Pi: replayed/persisted tool results are final — mark ended so
            ;; they render their final state (the tail state line, Took for
            ;; :status tools, and the footer strip).
            ;; Live pending messages (content "" + is-error false) are skipped.
                (when (or (seq (:content msg)) (:is-error msg))
                  (te/tool-execution-set-error! comp (:is-error msg false)))
                (when-let [images (:images msg)]
                  (te/tool-execution-set-images! comp images))
                comp)
        :bash (:component msg)  ;; Already-constructed BashExecutionComponent
      ;; pi: addMessageToChat case "custom" — the default labeled box. Image
      ;; blocks embedded in :content render like the call-site paths' do
      ;; (image-block/content-images); the :images key is the flattened
      ;; replay shape. The wire/stream/replay paths gate :display before
      ;; dispatching (pi: display required); a direct add without one has
      ;; nothing to gate on and renders.
        :custom (when-not (false? (:display msg))
                  (cm/make-custom-message :label (:custom-type msg)
                                          :content (content->custom-text (:content msg))
                                          :images (into (vec (:images msg))
                                                        (image-block/content-images (:content msg)))
                                          :output-pad-atom output-pad-atom))
      ;; pi: CompactionSummaryMessageComponent / BranchSummaryMessageComponent
      ;; — collapsible summary boxes (collapsed by default, expansion via
      ;; the shared ctrl+o mode atom).
        :compaction (summary-message/make-summary-message
                     :variant :compaction
                     :summary (:summary msg)
                     :tokens-before (:tokens-before msg)
                     :tools-expanded-atom tools-expanded-atom
                     :output-pad-atom output-pad-atom)
        :branch-summary (summary-message/make-summary-message
                         :variant :branch
                         :summary (:summary msg)
                         :tokens-before (:tokens-before msg)
                         :tools-expanded-atom tools-expanded-atom
                         :output-pad-atom output-pad-atom)
        :info (cm/make-custom-message :label (:label msg)
                                      :content (:content msg "")
                                      :images (:images msg)
                                      :output-pad-atom output-pad-atom)
      ;; one-shot styled entries take the palette snapshot at creation —
      ;; they are plain Text, there is nothing to re-theme
        :error (make-plain-msg (theme/fg thm :error (str "Error: " (:content msg ""))))
        :warning (make-plain-msg (theme/fg thm :warning (str "Warning: " (:content msg ""))))
        :notice (make-plain-msg (theme/fg thm (:style msg :warning) (str (:content msg ""))))
        :status (make-status-line (:content msg ""))
    ;; Fallback for roles with no dedicated component (unknown roles from
    ;; session data): render content as markdown rather than dropping it.
        (make-plain-md-msg (content->display-text (:content msg "")) thm
                           (fn [c] (theme/fg thm :text c)))))))

(defn- with-assistant-data
  "Attach the data-layer content atoms to an assistant message map
   (dsl.md §3.2 Stage 5): ONE home for text/thinking. The component shares
   them at construction; appends and reads go through the map — no
   component-facing mutation API. Non-assistant messages pass through.
   Caller-supplied atom keys win (merge order)."
  [msg]
  (if (= :assistant (:role msg))
    (merge {:text-atom (atom (content->display-text (:content msg "")))
            :thinking-atom (atom (:thinking msg ""))
            ;; :stream-last shows the tail only while the model is thinking:
            ;; the flag opens on a thinking delta and closes at the first
            ;; text/tool-call/signature delta or on finalize (replayed
            ;; messages start closed)
            :thinking-active-atom (atom false)}
           msg)
    msg))

(defn- with-skill-block
  "Attach the parsed skill invocation to a user message ONCE, as it enters
   the transcript: rendering and quiet-mode run grouping read :skill-block
   instead of re-parsing the (immutable) content on every pass. Plain user
   messages get nil, which is what the readers expect — the key's presence
   is what marks the parse as done."
  [msg]
  (if (= :user (:role msg))
    (assoc msg :skill-block (skill-block/parse (content->user-text (:content msg ""))))
    msg))

(defn chat-history-add-message!
  "Add a message to the chat history.
   Creates the appropriate component and appends the message map (with its
   :component, plus assistant content atoms) to messages-atom. Returns the
   created component (or nil)."
  [ch msg]
  (let [msg (with-skill-block (with-assistant-data msg))
        comp (make-component-for-msg msg (message-context ch))]
    (when comp
      (swap! (:messages-atom ch) conj (assoc msg :component comp)))
    comp))

(defn chat-history-insert-before-streaming!
  "Insert a message immediately before the current streaming message.
   Used for messages posted while a response is streaming (before-agent-start
   injected info, extension custom messages and custom entries) and for
   transcript entries appended from outside the loop: streamed content stays
   the last thing on screen. The placeholder is located by IDENTITY, not by
   position — a status line or another entry may have been appended after it.
   Falls back to appending when no streaming message exists. Returns the
   created component (or nil)."
  [ch msg]
  (let [msg (with-skill-block (with-assistant-data msg))
        comp (make-component-for-msg msg (message-context ch))
        streaming @(:streaming-atom ch)]
    (when comp
      (let [entry (assoc msg :component comp)]
        (swap! (:messages-atom ch)
               (fn [msgs]
                 (if-let [idx (first (keep-indexed
                                      (fn [i m] (when (identical? m streaming) i))
                                      msgs))]
                   (vec (concat (subvec msgs 0 idx) [entry] (subvec msgs idx)))
                   (conj msgs entry))))))
    comp))

(defn- split-trailing-statuses
  "Split MSGS just before its trailing :status entries (UI-only status
   lines): [KEPT DROPPED]."
  [msgs]
  (let [kept (loop [msgs msgs]
               (if (= :status (:role (peek msgs)))
                 (recur (pop msgs))
                 msgs))]
    [kept (subvec msgs (count kept))]))

(defn chat-history-remove-streaming-placeholder!
  "Remove the current streaming placeholder from the chat if still present.
   The placeholder is matched by IDENTITY, never by position: a tool
   execution or a consumed steering/follow-up user message can be appended
   after it, and popping the last entry would delete that message instead
   (pi: agent_end removes the streamingComponent by reference). Disposes the
   removed placeholder and any trailing status lines dropped with it — their
   track! watches must not outlive the transcript. Returns true when the
   placeholder was removed (and the streaming state cleared)."
  [ch]
  (let [streaming @(:streaming-atom ch)]
    (when streaming
      (let [removed? (volatile! false)
            dropped (volatile! [])]
        (swap! (:messages-atom ch)
               (fn [msgs]
                 (let [[msgs' statuses] (split-trailing-statuses msgs)]
                   (cond
                     (identical? (peek msgs') streaming)
                     (do (vreset! removed? true)
                         (vreset! dropped (conj statuses streaming))
                         (pop msgs'))

                     (some #(identical? % streaming) msgs')
                     (do (vreset! removed? true)
                         (vreset! dropped (conj statuses streaming))
                         (vec (remove #(identical? % streaming) msgs')))

                     :else msgs))))
        ;; only the entries that actually left the transcript are disposed
        (doseq [m @dropped
                :let [c (:component m)]
                :when c]
          (try (protocols/dispose c) (catch Exception _)))
        (when @removed?
          (reset! (:streaming-atom ch) nil)
          true)))))

;; ─── Streaming ────────────────────────────────────────────────────────────

(defn chat-history-start-streaming!
  "Start a new streaming assistant message.
   Creates the data atoms (on the message map) and the component sharing
   them, appends the message map to messages-atom, and returns the message
   map (callers can use chat-history-append-* to feed it — pure swaps).
   Shares the thinking-mode/hidden-label atoms with the new message
   (pi: hideThinkingBlock)."
  [ch]
  (let [msg (with-assistant-data {:role :assistant :content ""})
        comp (am/make-assistant-message
              :text-atom (:text-atom msg)
              :thinking-atom (:thinking-atom msg)
              :output-pad-atom (:output-pad-atom ch)
              :thinking-mode-atom (:thinking-mode-atom ch)
              :thinking-active-atom (:thinking-active-atom msg)
              :hidden-label-atom (:hidden-label-atom ch))]
    (am/assistant-message-set-streaming! comp true)
    (let [entry (assoc msg :component comp :streaming? true)]
      (swap! (:messages-atom ch) conj entry)
      (reset! (:streaming-atom ch) entry)
      entry)))

(defn chat-history-end-thinking!
  "End the live thinking phase of the streaming assistant message: the
   :stream-last tail is dropped here, leaving the hidden label. The phase
   closes on the first text or tool-call delta, on the provider's thinking
   signature (Anthropic's block-end marker), and on finalize; the earlier
   thinking blocks were already closed, so at most one live tail is on
   screen. No-op without a streaming message."
  [ch]
  (when-let [msg @(:streaming-atom ch)]
    (reset! (:thinking-active-atom msg) false))
  nil)

(defn chat-history-append-streaming-text!
  "Append text to the current streaming response — a pure swap on the
   message map's text atom; the component's track! watch invalidates its
   cache and schedules the frame (§3.4). If there's no streaming message,
   creates one. Arriving text closes the live thinking phase (:stream-last)."
  [ch text]
  (let [msg (or @(:streaming-atom ch)
                (chat-history-start-streaming! ch))]
    (chat-history-end-thinking! ch)
    (swap! (:text-atom msg) str text)))

(defn chat-history-append-thinking-text!
  "Append text to the current thinking display — a pure swap on the message
   map's thinking atom, opening the live thinking phase (:stream-last shows
   its tail). If there's no streaming message, creates one."
  [ch text]
  (let [msg (or @(:streaming-atom ch)
                (chat-history-start-streaming! ch))]
    (reset! (:thinking-active-atom msg) true)
    (swap! (:thinking-atom msg) str text)))

(defn chat-history-mark-streaming-tool-calls!
  "Mark the current streaming assistant message as carrying tool calls
   (pi: hasToolCalls). Call BEFORE chat-history-finalize-streaming! when the
   message's first tool starts executing: a tool-call-only assistant message
   must not settle into the '(no response)' placeholder — its tool components
   are the visuals. The flag lives on the message map too (the component
   alone is not data): the quiet run-grouping reads it to keep silent
   assistant entries from breaking a tool run. No-op without a streaming
   message."
  [ch]
  (when-let [msg @(:streaming-atom ch)]
    (am/assistant-message-set-tool-calls! (:component msg) true)
    ;; keep :streaming-atom in lockstep with the assoc'd entry: finalize
    ;; finds the streaming message by identity, so the map stored in
    ;; messages-atom must be the one the atom points at
    (let [updated (assoc msg :tool-calls? true)]
      (reset! (:streaming-atom ch) updated)
      (swap! (:messages-atom ch)
             (fn [msgs]
               (mapv (fn [m]
                       (if (identical? m msg)
                         updated
                         m))
                     msgs))))))

(defn chat-history-finalize-streaming!
  "Finalize the current streaming message: materialize the live content
   atoms into the map's plain :content/:thinking values and strip the atoms
   (post-finalize shape = replayed shape), marking it non-streaming.
   Returns the component (or nil if no streaming)."
  [ch]
  (when-let [msg @(:streaming-atom ch)]
    (let [comp (:component msg)
          text @(:text-atom msg)
          thinking @(:thinking-atom msg)]
      ;; mark non-streaming so transformers re-run with is-streaming false
      (am/assistant-message-set-streaming! comp false)
      (chat-history-end-thinking! ch)
      (swap! (:messages-atom ch)
             (fn [msgs]
               (mapv (fn [m]
                       (if (identical? m msg)
                         (-> (assoc m :content text :streaming? false)
                             (dissoc :text-atom :thinking-atom :thinking-active-atom)
                             (cond-> (seq thinking) (assoc :thinking thinking)))
                         m))
                     msgs)))
      (reset! (:streaming-atom ch) nil)
      comp)))

(defn chat-history-finalize-thinking!
  "End the live thinking phase on the streaming component — the :stream-last
   tail disappears when a turn settles without any text (an error, a cancel,
   or a tool-call-only response). No-op without a streaming message."
  [ch]
  (chat-history-end-thinking! ch))

(defn chat-history-get-streaming-text
  "Get the current streaming text (read from the message map's data atom)."
  [ch]
  (if-let [msg @(:streaming-atom ch)]
    (deref (:text-atom msg))
    ""))

(defn chat-history-streaming-empty?
  "True when the current streaming placeholder carries neither text nor
   thinking content (the drop-the-placeholder check in error paths)."
  [ch]
  (when-let [msg @(:streaming-atom ch)]
    (and (empty? (deref (:text-atom msg)))
         (empty? (deref (:thinking-atom msg))))))

;; ─── Info message ─────────────────────────────────────────────────────────

(defn chat-history-set-info-msg!
  "Set or clear the info message at the top.
   Pass {:label \"...\" :content \"...\"} or nil to clear. A replaced banner is
   disposed (its children's track! watches must not outlive it — the banner
   may be replaced by lifecycle events, e.g. loaded-resources updates)."
  [ch msg]
  (when-let [prev @(:info-comp-atom ch)]
    (try (protocols/dispose prev) (catch Exception _)))
  (if msg
    (when-let [comp (make-info-msg msg (:output-pad-atom ch))]
      (reset! (:info-comp-atom ch) comp))
    (reset! (:info-comp-atom ch) nil)))

;; ─── Toggles ─────────────────────────────────────────────────────────────

(def valid-tool-display-modes
  "The tool display modes ctrl+o cycles (pi: toolOutputExpanded, extended
   with quiet): :collapsed (5-line preview + hint), :expanded (full
   output), :quiet (one dimmed title line, no box/hint — and
   `[skill] name` for skill invocations; !/!! bash executions keep the
   collapsed preview since they are user-invoked)."
  #{:collapsed :expanded :quiet})

(defn normalize-tool-display-mode
  "Missing and invalid values fall back to :collapsed."
  [v]
  (if (contains? valid-tool-display-modes v) v :collapsed))

(defn chat-history-get-tool-display-mode
  "The tracked tool display mode (:collapsed | :expanded | :quiet)."
  [ch]
  (normalize-tool-display-mode @(:tools-expanded-atom ch)))

(defn chat-history-set-tool-display-mode!
  "Set the tool display mode directly (settings row, extension API).
   Throws on an unknown mode. The collapsible info banner is not quiet —
   it follows the expanded/collapsed projection, like loaded resources.
   Returns the mode set."
  [ch mode]
  (when-not (contains? valid-tool-display-modes mode)
    (throw (ex-info (str "Unknown tool display mode: " (pr-str mode)
                         " (expected one of :collapsed :expanded :quiet)")
                    {:mode mode})))
  (reset! (:tools-expanded-atom ch) mode)
  (when-let [info @(:info-comp-atom ch)]
    (when (cm/custom-message-collapsible? info)
      (cm/custom-message-set-expanded! info (= mode :expanded))))
  mode)

(defn chat-history-cycle-tool-display!
  "Cycle the tool display mode (:collapsed → :quiet → :expanded → …).
   One reset! on the shared mode atom — tool and skill components read it
   lexically inside their track! bodies, so existing children re-derive
   and new ones inherit with no per-child push. Bash executions (!/!!)
   and the collapsible info banner treat :quiet as :collapsed. Returns
   the new mode."
  [ch]
  (let [next (case (chat-history-get-tool-display-mode ch)
               :collapsed :quiet
               :quiet :expanded
               :expanded :collapsed
               :collapsed)]
    (chat-history-set-tool-display-mode! ch next)))

(defn chat-history-toggle-tool-expanded!
  "Toggle tool output expansion (pi: toolOutputExpanded) — kept for the
   boolean extension API and old call sites: :expanded stays, anything
   else becomes :expanded and back to :collapsed. Prefer
   chat-history-cycle-tool-display! for the 3-state ctrl+o cycle. Returns
   the new expansion state (boolean)."
  [ch]
  (let [expanded? (not (= :expanded (chat-history-get-tool-display-mode ch)))]
    (chat-history-set-tool-display-mode! ch (if expanded? :expanded :collapsed))
    expanded?))

(defn chat-history-get-tool-expanded
  "Check if tool output is expanded (the tracked expansion flag) — :quiet
   reads as not expanded, like collapsed. Kept for the boolean extension
   API; new code reads chat-history-get-tool-display-mode."
  [ch]
  (= :expanded (chat-history-get-tool-display-mode ch)))

(def valid-thinking-modes
  "The thinking-block display modes ctrl+t cycles: :visible (full markdown),
   :stream-last (the hidden label above the tail of the live thinking block
   while the model thinks, the label alone once that phase ends), :hidden
   (one italic label line — pi's hideThinkingBlock)."
  #{:visible :stream-last :hidden})

(defn normalize-thinking-mode
  "Missing and invalid values fall back to :visible."
  [v]
  (if (contains? valid-thinking-modes v) v :visible))

(defn chat-history-get-thinking-mode
  "The tracked thinking-block display mode (:visible | :stream-last | :hidden)."
  [ch]
  (normalize-thinking-mode @(:thinking-mode-atom ch)))

(defn chat-history-set-thinking-mode!
  "Set the thinking-block display mode on all assistant messages — one
   reset! on the shared atom: every AssistantMessageComponent references it,
   so track! invalidates all caches at once and the next frame reflows
   lazily (new messages share the same atom at construction). Throws on an
   unknown mode. Returns the mode set."
  [ch mode]
  (when-not (contains? valid-thinking-modes mode)
    (throw (ex-info (str "Unknown thinking display mode: " (pr-str mode)
                         " (expected one of :visible :stream-last :hidden)")
                    {:mode mode})))
  (reset! (:thinking-mode-atom ch) mode)
  mode)

(defn chat-history-cycle-thinking-mode!
  "Cycle the thinking display (:visible → :stream-last → :hidden → …). One
   reset! on the shared mode atom — every message's track! invalidates and the
   next frame reflows. Returns the new mode."
  [ch]
  (let [next (case (chat-history-get-thinking-mode ch)
               :visible :stream-last
               :stream-last :hidden
               :hidden :visible
               :visible)]
    (chat-history-set-thinking-mode! ch next)))

(defn chat-history-set-hidden-thinking-label!
  "Set the label shown in place of hidden thinking blocks (pi:
   setHiddenThinkingLabel) — one reset! on the shared label atom; all
   assistant messages reference it. Pass nil to restore the default."
  [ch label]
  (reset! (:hidden-label-atom ch) (or label "Thinking..."))
  nil)

;; ─── Status message (pi: showStatus) ────────────────────────────────────────

(defn chat-history-show-status!
  "Show a dim status message at the end of the chat (pi: showStatus — appends
   a Spacer(1) + dim Text to the chat container). The status is a regular
   trailing entry, not a pinned bottom line: subsequent messages append after
   it and it scrolls away with the transcript. When the trailing entry is
   already a status, its text is updated in place so repeated toggles don't
   accumulate. Status entries are UI-only — chat-history-get-messages excludes
   them, so they are never persisted."
  [ch message]
  (let [last-msg (peek @(:messages-atom ch))]
    (if (and last-msg (= :status (:role last-msg)))
      (reset! (:text-atom (:component last-msg))
              (theme/dim message))
      (chat-history-add-message! ch {:role :status :content message})))
  nil)

;; ─── Misc ─────────────────────────────────────────────────────────────────

(defn chat-history-clear!
  "Clear all messages, streaming state, and info. Disposes message
   components first so owned resources (e.g. bash frame drivers) stop
   instead of firing into the cleared frame hook."
  [ch]
  (doseq [m @(:messages-atom ch)]
    (when-let [c (:component m)]
      (try (protocols/dispose c) (catch Exception _))))
  (when-let [info @(:info-comp-atom ch)]
    (try (protocols/dispose info) (catch Exception _)))
  (reset! (:messages-atom ch) [])
  (reset! (:info-comp-atom ch) nil)
  (reset! (:streaming-atom ch) nil)
  ;; the memo holds the cleared messages' line vectors — drop it with them
  (when-let [cache (:lines-cache ch)]
    (reset! cache nil)))

(defn tool-result-call-id
  "The tool-call id a :tool result message answers — the first
   :tool_result block's :tool_use_id — or nil."
  [msg]
  (some (fn [b] (when (= :tool_result (:type b)) (:tool_use_id b)))
        (:content msg)))

(defn- call-message
  "The :tool message an assistant tool call renders as on rebuild: the
   call's :id, :tool-name and :arguments (the fields the live
   :tool-execution-start event carries). Content is filled by the matching
   result. We use the pi-faithful session shape throughout so a rebuilt
   message is indistinguishable from a persisted/live tool-result entry."
  [tc]
  {:role :tool
   :tool-call-id (:id tc)
   :tool-name (:name tc)
   :arguments (:arguments tc)
   :content ""
   :is-error false})

(defn- merge-tool-result
  "MSG with RESULT's outcome merged in — the keys make-component-for-msg
   reads (content, is-error, truncation, details, images)."
  [msg result]
  (cond-> (assoc msg
                 :content (:content result)
                 :is-error (:is-error result false))
    (:truncation result) (assoc :truncation (:truncation result))
    (:details result) (assoc :details (:details result))
    (:images result) (assoc :images (:images result))))

(defn tool-call-message
  "The :tool chat message for assistant tool call TC (:id, :name,
   :arguments), with RESULT's outcome merged in when present. A nil RESULT
   leaves the call unanswered — its component renders pending (no ended-at).
   Shared by the context-replaced rebuild and the session replay so both
   project calls to the same pi-faithful :tool message shape."
  [tc result]
  (cond-> (call-message tc)
    result (merge-tool-result result)))

(defn- result-with-call-name
  "A standalone :tool result message that has no matching call. Tool-result
   entries are pi-faithful — they carry :tool-name and :arguments. If a
   legacy/override message has only :name (or only :args) promote it."
  [m]
  (cond-> m
    (and (nil? (:tool-name m)) (some? (:name m)))
    (assoc :tool-name (:name m))
    (and (nil? (:arguments m)) (some? (:args m)))
    (assoc :arguments (:args m))))

(defn pair-tool-messages
  "Pair the assistant :tool-calls in an agent-context message vector with
   their :tool result messages by tool-call id (tool-call-message) — the
   same projection the session replay uses. Each call becomes a :tool
   message carrying the call's :tool-name and :arguments, filled by the
   matching result (results may arrive out of order with parallel tools);
   the raw result message is dropped. A result whose call is no longer in
   the vector still renders standalone.
   Without the pairing a rebuilt tool box carries only :tool-name, has no
   arguments, and renders its call line/title empty (result messages have
   neither name nor arguments)."
  [msgs]
  (let [results (into {}
                      (keep (fn [m]
                              (when (= :tool (:role m))
                                (when-let [id (tool-result-call-id m)]
                                  [id m]))))
                      msgs)
        call-ids (into #{}
                       (comp (filter #(= :assistant (:role %)))
                             (mapcat :tool-calls)
                             (keep :id))
                       msgs)]
    (into []
          (mapcat (fn [m]
                    (case (:role m)
                      :assistant
                      (into [m]
                            (map #(tool-call-message % (get results (:id %))))
                            (:tool-calls m))
                      :tool
                      (if (contains? call-ids (tool-result-call-id m))
                        []
                        [(result-with-call-name m)])
                      ;; wire-only declared-set marker: never a chat row
                      :tool-change []
                      [m])))
          msgs)))

(defn chat-history-rebuild!
  "Rebuild the chat history from a new message vector (context replacement).
   Clears existing messages and streaming state, preserves the top info
   banner. Agent-context messages go through pair-tool-messages first, so a
   rebuilt tool execution renders its call line (name + args) and result
   together instead of a title-less box."
  [ch msgs]
  (let [info @(:info-comp-atom ch)
        info-msg (when info
                   (cond-> {:label @(:label-atom info)
                            :content @(:content-atom info)
                            :images @(:images-atom info)}
                     (cm/custom-message-collapsible? info)
                     (assoc :collapsed-content @(:collapsed-content-atom info)
                            :expanded-content @(:expanded-content-atom info)
                            :expanded? @(:expanded-atom info))))]
    (chat-history-clear! ch)
    (doseq [m (pair-tool-messages msgs)]
      (chat-history-add-message! ch m))
    (when info-msg
      (chat-history-set-info-msg! ch info-msg))))

(defn chat-history-get-messages
  "Get all stored messages as plain maps — the data source of the chat,
   read directly from messages-atom (no component reverse-engineering).
   Includes the info banner first (its :images carried through); excludes
   bash executions (!! / !), status lines and derived notice lines, which
   are UI-only, and strips the :component/:streaming? keys, the derived
   :skill-block parse, plus live assistant content atoms (dereferenced into
   plain :content/:thinking values)."
  [ch]
  (->> (concat
        (when-let [info @(:info-comp-atom ch)]
          [{:role :info
            :label @(:label-atom info)
            :content @(:content-atom info)
            :images @(:images-atom info)}])
        @(:messages-atom ch))
       (remove #(#{:bash :status :notice} (:role %)))
       ;; deref live assistant content atoms (mid-stream reads); finalized
       ;; and replayed messages carry plain strings already
       (mapv (fn [{:keys [text-atom thinking-atom] :as m}]
               (cond-> (dissoc m :component :streaming? :text-atom :thinking-atom
                               :thinking-active-atom :skill-block)
                 text-atom (assoc :content @text-atom)
                 thinking-atom (assoc :thinking @thinking-atom))))))

(defn chat-history-set-output-pad!
  "Set horizontal padding on all messages and the info banner — one reset!
   on the atom every message component shares and reads in its render (like
   the tool-display and thinking-mode atoms): the transcript re-pads on
   the next frame with no per-kind walk, and a pad change re-wraps the
   cached assistant lines (the pad is part of their staleness key).
   Components the history did not build (a pre-built :component from an
   extension renderer) keep their own padding. Returns the pad set."
  [ch n]
  (reset! (:output-pad-atom ch) n)
  n)

;; ─── IFocusable ─────────────────────────────────────────────────────────────

(extend-type ChatHistoryComponent
  protocols/IFocusable
  (focused [_this] false)
  (set-focused! [_this _val]))

;; ─── General UI helpers (pi: showError / showWarning) ─────────────────────

(defn show-error!
  "Display an error message in the chat history.
   Pi: showError — adds spacer + Text with error color to chatContainer.
   Rendered as a plain Spacer(1) + error Text (no background box), not
   persisted (session persistence is driven by the agent loop)."
  [chat msg]
  (chat-history-add-message! chat {:role :error :content msg}))

(defn show-warning!
  "Display a warning message in the chat history.
   Pi: showWarning — adds spacer + Text with warning color to chatContainer.
   Rendered as a plain Spacer(1) + warning Text (no background box), not
   persisted (session persistence is driven by the agent loop)."
  [chat msg]
  (chat-history-add-message! chat {:role :warning :content msg}))
