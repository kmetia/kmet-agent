(ns kmet.app.compaction.core
  "LLM-based context compaction aligned with pi (pi: core/compaction/compaction.js).
   Token estimation, cut-point selection over the session projection (so
   append-only context edits shape both the summarized input and the reported
   token count), conversation serialization, and the summarization prompts.
   Session replacement happens in kmet.app.session.core (compact-with-summary!,
   the append-only entry constructor), orchestration in
   kmet.app.compaction.stage. Depends on session/project-entries for the
   projected cut point and kmet.app.session.bash-text for the bash wire text
   (pi: compaction.ts imports buildSessionContext from session-manager and
   convertToLlm from the message converters).

   Deviations from pi: no file-operation tracking (kmet does not record
   read/modified files); a split turn is summarized in a single call (pi uses a
   dedicated turn-prefix prompt and merges two summaries)."
  (:require [clojure.string :as str]
            [clojure.edn :as edn]
            [kmet.app.session.bash-text :as bash-text]
            [kmet.app.session.core :as session]
            [kmet.ai.usage :as usage]))

(def ^:private image-chars 4800)
(def ^:private tool-result-max-chars 2000)

;; ─── Token estimation (pi: estimateTokens) ─────────────────────────────────

(defn- entry-text
  "Plain text of a session entry's content: a raw string, or the :text blocks
   of a block vector (tool_result blocks carry theirs in :content). Distinct
   from kmet.ai.message/content-text, which reads a wire message's blocks."
  [content]
  (if (string? content)
    content
    (str/join (for [b content
                    :when (or (= :text (:type b))
                              (= :tool_result (:type b)))]
                (or (:text b) (:content b) "")))))

(defn- text-chars
  "Char count of a content string or block vector (images count fixed chars,
   pi: estimateTextAndImageContentChars)."
  [content]
  (if (string? content)
    (count content)
    (reduce + 0
            (for [b content]
              (case (:type b)
                :image image-chars
                :text (count (or (:text b) ""))
                :thinking (count (or (:thinking b) ""))
                :tool_result (count (or (:content b) ""))
                0)))))

(defn estimate-tokens
  "Rough token estimate for a session entry (pi: estimateTokens, chars/4).
   :info, :session_info, and excluded-from-context :bash entries contribute 0
   — they never reach the LLM."
  [entry]
  (let [chars (case (:role entry)
                :info 0
                :session_info 0
                :bash (if (:exclude-from-context? entry)
                        0
                        (+ (count (or (:command entry) ""))
                           (count (or (:output entry) ""))))
                ;; summary entries keep their role in context; the summary
                ;; text is what the wire conversion sends (pi: convertToLlm)
                (:compaction :branch-summary) (count (or (:summary entry) ""))
                (+ (text-chars (:content entry))
                   (reduce + 0
                           (for [tc (:tool-calls entry)]
                             (+ (count (or (:name tc) ""))
                                (count (str (or (:arguments tc) ""))))))))]
    (quot (+ chars 3) 4))) ;; ceil(chars / 4)

(defn estimated-tokens
  "Summed estimate-tokens over a sequence of entries (or projected
   messages) — the chars/4 estimate of a context."
  [entries]
  (reduce + 0 (map estimate-tokens entries)))

;; ─── Context token measurement (pi: calculateContextTokens / estimateContextTokens) ──

(defn assistant-usage-tokens
  "Total context tokens reported by an assistant entry's normalized usage
   (pi: calculateContextTokens — input+output+cacheRead+cacheWrite), or nil
   when the entry is not an assistant or carries no usable usage.
   Assistant-only: compaction entries carry the summarization call's usage,
   which does not reflect the context."
  [entry]
  (when (and (= :assistant (:role entry))
             (some? (:usage entry)))
    (when-let [u (usage/entry-usage (:usage entry))]
      (let [n (+ (:input u) (:output u) (:cache-read u) (:cache-write u))]
        (when (pos? n) n)))))

(defn context-tokens
  "Measured token count of the active context (pi: getContextUsage →
   estimateContextTokens): the latest usage-carrying assistant entry's
   measured usage plus a chars/4 estimate of the entries after it; a pure
   estimate when no assistant entry reports usage. Entries are a session
   BRANCH. Returns nil only when the count is unknown: after the latest
   compaction only assistant responses that came after it in the branch are
   trusted — kept-tail entries carry pre-compaction usage reflecting the
   old, larger context (pi: unknown until the next LLM response — the
   footer then shows ?/window, and the compaction check must not re-trigger
   on the stale size)."
  [branch]
  (let [comp-idx (last (keep-indexed (fn [i e] (when (= :compaction (:role e)) i))
                                     branch))
        post (if comp-idx (subvec branch (inc comp-idx)) branch)
        known? (boolean (some assistant-usage-tokens post))
        ctx (session/context-entries branch)
        n (count ctx)
        usage-idx (when known?
                    (loop [i (dec n)]
                      (cond
                        (< i 0) nil
                        (assistant-usage-tokens (nth ctx i)) i
                        :else (recur (dec i)))))]
    (cond
      known? (if usage-idx
               (+ (assistant-usage-tokens (nth ctx usage-idx))
                  (estimated-tokens (subvec ctx (inc usage-idx))))
               (estimated-tokens ctx))
      (nil? comp-idx) (estimated-tokens ctx)
      :else nil)))

(defn projected-context-tokens
  "Token count of a projected context (pi: estimateProjectedContextTokens):
   the last usage-carrying assistant message's measured usage plus a chars/4
   estimate of the messages after it, unless an append-only context edit or a
   compaction invalidates that usage — the usage source must come after the
   latest of the two in the branch — in which case the whole projection is
   estimated. PROJECTED is a session projection (session/project-context),
   BRANCH the raw session branch."
  [projected branch]
  (let [msgs (vec (mapcat :messages projected))
        usage-idx (last (keep-indexed (fn [i m] (when (assistant-usage-tokens m) i)) msgs))
        ;; a projected assistant message IS its source entry (content edits
        ;; keep the entry's :id), so the usage source's branch position is a
        ;; straight id lookup
        usage-entry-idx (when usage-idx
                          (let [usage-id (:id (nth msgs usage-idx))]
                            (first (keep-indexed (fn [i e] (when (= (:id e) usage-id) i))
                                                 branch))))
        invalidating-idx (last (keep-indexed (fn [i e]
                                               (when (contains? #{:context-edit :compaction}
                                                                (:role e))
                                                 i))
                                             branch))
        usage-valid? (and usage-idx usage-entry-idx
                          (> (long usage-entry-idx) (long (or invalidating-idx -1))))]
    (if usage-valid?
      (+ (assistant-usage-tokens (nth msgs usage-idx))
         (estimated-tokens (subvec msgs (inc usage-idx))))
      (estimated-tokens msgs))))

;; ─── Cut-point selection (pi: findCutPoint) ────────────────────────────────

(defn- cut-point-message?
  "True when a projected message may start the kept tail (pi:
   isCutPointMessage): tool results and display-only entries never can."
  [m]
  (case (:role m)
    (:user :assistant :compaction :branch-summary :custom) true
    :bash (not (:exclude-from-context? m))
    false))

(defn- turn-start-message?
  "True when a projected message begins a turn (pi: isTurnStartMessage)."
  [m]
  (contains? #{:user :bash :compaction :branch-summary :custom} (:role m)))

(defn- intrinsically-visible?
  "True when ENTRY would project model messages on its own (pi:
   isIntrinsicallyVisible): a context edit never does, and neither does an
   entry with no projected messages of its own."
  [entry]
  (and (not= :context-edit (:role (:source entry)))
       (seq (session/context-messages (:source entry)))))

(defn- omitted?
  "True when ENTRY would project messages but contributes none — a recovered
   attempt its omission edit hides from context (pi: isOmitted)."
  [entry]
  (and (intrinsically-visible? entry) (empty? (:messages entry))))

(defn- recovery-omission-suffix?
  "True when SUFFIX — the projected entries after a cut — is an omitted
   assistant attempt plus edits that only omit entries (pi:
   isRecoveryOmissionSuffix): the model sees none of it, so the input before
   it was answered by an attempt it never sees. A replacement edit targeting
   anything else, or any visible entry, makes it false."
  [suffix]
  (let [omitted-ids (into #{} (keep #(when (omitted? %) (:id (:source %))) suffix))
        replaced? (fn [entry]
                    (let [source (:source entry)]
                      (and (= :context-edit (:role source))
                           (some? (:replacement source))
                           (not (contains? omitted-ids (:target-id source))))))]
    (and (not-any? replaced? suffix)
         (some #(and (= :assistant (:role (:source %))) (omitted? %)) suffix)
         (every? (fn [entry]
                   (and (not= :compaction (:role (:source entry)))
                        (or (not (intrinsically-visible? entry))
                            (omitted? entry))))
                 suffix))))

(defn- recovery-omission-cut
  "Advance CUT over a closed recovery-omission suffix (pi: `cutIndex++`), so
   the input the suffix hides is summarized rather than kept. EXCEEDED? is the
   budget walk's outcome; without a budget cut there is nothing to advance."
  [projected cut exceeded?]
  (if (and exceeded? (recovery-omission-suffix? (subvec projected (inc cut))))
    (inc cut)
    cut))

(defn find-projected-cut-point
  "Find the projected entry index to start keeping from (pi:
   findProjectedCutPoint). PROJECTED is a session projection
   (session/project-entries): each entry carries its source entry and its
   projected messages, so an omitted message contributes no tokens and is
   never a cut point, while a rewritten one contributes its replacement.
   Walks backwards from the newest entry accumulating estimated tokens; cuts
   at the closest valid cut point at/after the position where the budget
   keep-recent-tokens is reached — the newest candidate when none follows —
   then advances over a closed recovery-omission suffix and walks the cut back
   over empty projected entries. Never cuts at a tool result.
   Returns {:first-kept-index i :split-turn? bool}."
  [projected keep-recent-tokens]
  (let [n (count projected)
        valid (filterv (fn [i]
                         (let [pe (nth projected i)]
                           (and (not= :compaction (:role (:source pe)))
                                (some cut-point-message? (:messages pe)))))
                       (range n))]
    (if (empty? valid)
      {:first-kept-index 0 :split-turn? false}
      (let [acc (volatile! 0)
            cut (volatile! (first valid))
            stop (volatile! false)]
        (loop [i (dec n)]
          (when (and (>= i 0) (not @stop))
            (let [tokens (reduce + 0 (map estimate-tokens (:messages (nth projected i))))]
              ;; pi skips a zero-token entry before its budget check
              (when (pos? tokens)
                (vswap! acc + tokens)
                (when (>= @acc keep-recent-tokens)
                  (vreset! cut (or (first (filter #(>= % i) valid)) (peek valid)))
                  (vreset! stop true))))
            (recur (dec i))))
        (let [cut-idx (loop [i (recovery-omission-cut projected @cut @stop)]
                        (let [prev (nth projected (dec i) nil)]
                          (if (and (pos? i)
                                   (empty? (:messages prev))
                                   (not= :compaction (:role (:source prev))))
                            (recur (dec i))
                            i)))]
          {:first-kept-index cut-idx
           :split-turn? (not (some turn-start-message?
                                   (:messages (nth projected cut-idx))))})))))

;; ─── Preparation (pi: prepareCompaction) ───────────────────────────────────

(defn prepare
  "Compute what to compact (pi: prepareCompaction) over the session
   projection of ENTRIES (pi: findProjectedCutPoint /
   getMessagesFromProjectedEntryForCompaction): an omitted message
   contributes nothing to the summary or the token count, and a rewritten one
   its replacement text. The boundary starts after the newest non-empty
   compaction, so its kept tail is re-summarizable (pi: boundaryStart =
   previous compaction + 1 — under append-only compaction the kept tail sits
   before the compaction and must not be skipped or it is dropped from
   context without being summarized). Finds the projected cut point and
   collects the projected messages before it (compaction and system messages
   excluded). Returns {:first-kept-id str :messages [messages]
   :previous-summary str-or-nil :tokens-before int} or nil when there is
   nothing to summarize (including when the newest entry is a compaction —
   right after one just finished, pi guards this to avoid immediate
   re-compaction)."
  [entries keep-recent-tokens]
  (when (and (seq entries)
             (not= :compaction (:role (last entries))))
    (let [projected (session/project-entries (session/context-entries entries))
          prev-idx (first (keep-indexed (fn [i pe]
                                          (when (and (= :compaction (:role (:source pe)))
                                                     (seq (:messages pe)))
                                            i))
                                        projected))
          previous-summary (when prev-idx (:summary (:source (nth projected prev-idx))))
          boundary-start (if prev-idx (inc prev-idx) 0)
          cut (find-projected-cut-point (subvec projected boundary-start) keep-recent-tokens)
          cut-idx (+ boundary-start (:first-kept-index cut))
          first-kept-id (:id (:source (nth projected cut-idx)))
          pairs (vec (mapcat (fn [pe]
                               (if (= :compaction (:role (:source pe)))
                                 []
                                 (map (fn [m] [(:id (:source pe)) m])
                                      (remove #(= :system (:role %))
                                              (:messages pe)))))
                             (subvec projected boundary-start cut-idx)))
          msgs (mapv second pairs)]
      (when (and first-kept-id (seq msgs))
        {:first-kept-id first-kept-id
         :messages msgs
         :source-ids (mapv first pairs)
         :previous-summary previous-summary
         ;; pi: tokensBefore = the projected context's token count (an
         ;; omitted message is not counted, a rewritten one counts its
         ;; replacement)
         :tokens-before (projected-context-tokens projected entries)}))))

(defn- user-message?
  "True when a projected message is a user turn (the unit keep:N counts)."
  [m]
  (= :user (:role m)))

(defn find-user-turn-cut-index
  "The projected entry index to start keeping after KEEP-USER-TURNS user turns,
   or nil when the projection has fewer user turns. 0 means compact all (the
   projection length). Counts projected user messages from the end; an omitted
   user message projects none and is not a turn."
  [projected keep-user-turns]
  (if (zero? keep-user-turns)
    (count projected)
    (loop [i (dec (count projected)) seen 0]
      (if (neg? i)
        nil
        (if (some user-message? (:messages (nth projected i)))
          (if (= (inc seen) keep-user-turns)
            i
            (recur (dec i) (inc seen)))
          (recur (dec i) seen))))))

(defn prepare-keep-n
  "Prepare a compaction whose kept tail starts after KEEP-USER-TURNS user
   turns (0 compacts everything, leaving no first-kept-id). Uses the same
   projection boundary and previous-summary rules as prepare."
  [entries keep-user-turns]
  (when (and (seq entries)
             (not= :compaction (:role (last entries)))
             (some? keep-user-turns)
             (not (neg? keep-user-turns)))
    (let [projected (session/project-entries (session/context-entries entries))
          prev-idx (first (keep-indexed (fn [i pe]
                                          (when (and (= :compaction (:role (:source pe)))
                                                     (seq (:messages pe)))
                                            i))
                                        projected))
          previous-summary (when prev-idx (:summary (:source (nth projected prev-idx))))
          boundary-start (if prev-idx (inc prev-idx) 0)
          relative-cut (find-user-turn-cut-index (subvec projected boundary-start)
                                                 keep-user-turns)
          cut-idx (when relative-cut (+ boundary-start relative-cut))
          first-kept-id (when (and (some? cut-idx) (pos? keep-user-turns))
                          (:id (:source (nth projected cut-idx))))
          tail-tokens (when (some? cut-idx)
                        (estimated-tokens
                         (vec (mapcat :messages (subvec projected cut-idx)))))
          pairs (when (some? cut-idx)
                  (vec (mapcat (fn [pe]
                                 (if (= :compaction (:role (:source pe)))
                                   []
                                   (map (fn [m] [(:id (:source pe)) m])
                                        (remove #(= :system (:role %))
                                                (:messages pe)))))
                               (subvec projected boundary-start cut-idx))))
          msgs (when (some? cut-idx) (mapv second pairs))]
      (when (and (some? cut-idx)
                 (or (zero? keep-user-turns) (some? first-kept-id))
                 (seq msgs))
        {:first-kept-id first-kept-id
         :messages msgs
         :source-ids (mapv first pairs)
         :previous-summary previous-summary
         :tokens-before (projected-context-tokens projected entries)
         :tail-tokens tail-tokens
         :keep-user-turns keep-user-turns}))))

(defn prepare-with-settings
  "The cut a compactor uses: an explicit keep:N overrides the token budget;
   otherwise the ordinary :keep-recent-tokens cut applies. When SETTINGS
   carries :keep-tail-budget and the explicit tail is too large, fall back to
   the token cut and record :keep-fallback :tail-too-large on the
   preparation."
  [entries settings]
  (if (some? (:keep-user-turns settings))
    (let [prep (prepare-keep-n entries (:keep-user-turns settings))
          budget (:keep-tail-budget settings)
          too-large? (and prep budget
                          (> (or (:tail-tokens prep 0) 0) budget))
          fallback (when too-large?
                     (prepare entries (:keep-recent-tokens settings)))]
      (if too-large?
        (some-> fallback (assoc :keep-fallback :tail-too-large))
        prep))
    (prepare entries (:keep-recent-tokens settings))))

;; ─── Conversation serialization (pi: serializeConversation) ────────────────

(defn- truncate-for-summary
  "Truncate text to tool-result-max-chars, keeping the beginning with a
   truncation marker (pi: truncateForSummary)."
  [text]
  (if (<= (count text) tool-result-max-chars)
    text
    (str (subs text 0 tool-result-max-chars)
         "\n\n[... " (- (count text) tool-result-max-chars)
         " more characters truncated]")))

(defn- tool-call-str
  "Render a tool call as name(k=v, ...) (pi: serializeConversation). Args
   may be a parsed map or a string to parse."
  [tc]
  (let [args (or (:arguments tc) {})
        args (if (map? args) args
                 (try (edn/read-string (str args)) (catch Exception _ {})))
        args-str (str/join ", "
                           (for [[k v] args]
                             (str (name k) "=" (pr-str v))))]
    (str (:name tc) "(" args-str ")")))

(defn serialize-conversation
  "Serialize context messages to text for summarization (pi:
   serializeConversation over convertToLlm's messages): bash results and
   custom messages project to user messages (pi: convertToLlm), so their text
   survives a later compaction. Tool results are truncated to 2000 chars.
   Thinking is omitted (pi: replayed thinking is often not in the live
   context, so including it can make the request larger than the context it
   summarizes)."
  [entries]
  (str/join "\n\n"
            (keep (fn [e]
                    (case (:role e)
                      :user (let [t (entry-text (:content e))]
                              (when (seq t) (str "[User]: " t)))
                      :assistant
                      (let [text (entry-text (:content e))
                            tcs (:tool-calls e)
                            parts (cond-> []
                                    (seq text) (conj (str "[Assistant]: " text))
                                    (seq tcs) (conj (str "[Assistant tool calls]: "
                                                         (str/join "; " (map tool-call-str tcs)))))]
                        (when (seq parts) (str/join "\n" parts)))
                      :tool (let [t (entry-text (:content e))]
                              (when (seq t)
                                (str "[Tool result]: " (truncate-for-summary t))))
                      ;; bash results and custom messages become user messages
                      ;; at the wire (pi: convertToLlm bashExecution/custom) —
                      ;; serialize the same text so it is not lost to a later
                      ;; compaction
                      :bash (when-not (:exclude-from-context? e)
                              (let [t (str/trim (bash-text/bash-entry-text e))]
                                (when (seq t) (str "[User]: " t))))
                      (:custom :custom-message)
                      (let [t (str/trim (entry-text (:content e)))]
                        (when (seq t) (str "[User]: " t)))
                      ;; compaction/branch_summary entries project to user
                      ;; messages in context — serialize their summary text so
                      ;; it survives a later compaction (pi: convertToLlm maps
                      ;; both to user messages before serializeConversation)
                      (:compaction :branch-summary)
                      (let [t (str/trim (or (:summary e) ""))]
                        (when (seq t) (str "[User]: " t)))
                      nil))
                  entries)))

;; ─── Summarization prompts (pi: SUMMARIZATION_PROMPT / UPDATE_SUMMARIZATION_PROMPT) ──

(def ^:private summarization-system-prompt
  "You are a context summarization assistant. Your task is to read a conversation between a user and an AI assistant, then produce a structured summary following the exact format specified.

Do NOT continue the conversation. Do NOT respond to any questions in the conversation. ONLY output the structured summary.")

(def ^:private summarization-prompt
  "The messages above are a conversation to summarize. Create a structured context checkpoint summary that another LLM will use to continue the work.

Use this EXACT format:

## Goal
[What is the user trying to accomplish? Can be multiple items if the session covers different tasks.]

## Constraints & Preferences
- [Any constraints, preferences, or requirements mentioned by user]
- [Or \"(none)\" if none were mentioned]

## Progress
### Done
- [x] [Completed tasks/changes]

### In Progress
- [ ] [Current work]

### Blocked
- [Issues preventing progress, if any]

## Key Decisions
- **[Decision]**: [Brief rationale]

## Next Steps
1. [Ordered list of what should happen next]

## Critical Context
- [Any data, examples, or references needed to continue]
- [Or \"(none)\" if not applicable]

Keep each section concise. Preserve exact file paths, function names, and error messages.")

(def ^:private update-summarization-prompt
  "The messages above are NEW conversation messages to incorporate into the existing summary provided in <previous-summary> tags.

Update the existing structured summary with new information. RULES:
- PRESERVE all existing information from the previous summary
- ADD new progress, decisions, and context from the new messages
- UPDATE the Progress section: move items from \"In Progress\" to \"Done\" when completed
- UPDATE \"Next Steps\" based on what was accomplished
- PRESERVE exact file paths, function names, and error messages
- If something is no longer relevant, you may remove it

Use this EXACT format:

## Goal
[Preserve existing goals, add new ones if the task expanded]

## Constraints & Preferences
- [Preserve existing, add new ones discovered]

## Progress
### Done
- [x] [Include previously done items AND newly completed items]

### In Progress
- [ ] [Current work - update based on progress]

### Blocked
- [Current blockers - remove if resolved]

## Key Decisions
- **[Decision]**: [Brief rationale] (preserve all previous, add new)

## Next Steps
1. [Update based on current state]

## Critical Context
- [Preserve important context, add new if needed]

Keep each section concise. Preserve exact file paths, function names, and error messages.")

(defn summarization-request
  "Build the single user message for a summarization call (pi:
   generateSummaryWithUsage): <conversation> tags, optional <previous-summary>
   tags, then the (initial or update) prompt with optional custom instructions."
  [messages previous-summary custom-instructions]
  (let [prompt (if previous-summary
                 update-summarization-prompt
                 summarization-prompt)
        prompt (if (seq custom-instructions)
                 (str prompt "\n\nAdditional focus: " custom-instructions)
                 prompt)]
    {:role :user
     :content [{:type :text
                :text (str "<conversation>\n"
                           (serialize-conversation messages)
                           "\n</conversation>\n\n"
                           (when previous-summary
                             (str "<previous-summary>\n" previous-summary "\n</previous-summary>\n\n"))
                           prompt)}]}))

(defn summarization-messages
  "The full message list for a summarization call: system prompt + request."
  [messages previous-summary custom-instructions]
  [{:role :system :content [{:type :text :text summarization-system-prompt}]}
   (summarization-request messages previous-summary custom-instructions)])

;; ─── Branch summarization (pi: compaction/branch-summarization.ts) ────────

(def branch-summary-preamble
  "pi: BRANCH_SUMMARY_PREAMBLE — prepended to a generated branch summary so
   the plain summary reads as context about a branch the conversation came
   back from."
  "The user explored a different conversation branch before returning here.
Summary of that exploration:

")

(def ^:private branch-summary-prompt
  "pi: BRANCH_SUMMARY_PROMPT — structured format for summarizing an
   abandoned conversation branch."
  "Create a structured summary of this conversation branch for context when returning later.

Use this EXACT format:

## Goal
[What was the user trying to accomplish in this branch?]

## Constraints & Preferences
- [Any constraints, preferences, or requirements mentioned]
- [Or \"(none)\" if none were mentioned]

## Progress
### Done
- [x] [Completed tasks/changes]

### In Progress
- [ ] [Work that was started but not finished]

### Blocked
- [Issues preventing progress, if any]

## Key Decisions
- **[Decision]**: [Brief rationale]

## Next Steps
1. [What should happen next to continue this work]

Keep each section concise. Preserve exact file paths, function names, and error messages.")

(defn- branch-budget-step
  "One newest-first step of prepare-branch-entries: ACC is
   {:kept [entries] :total tokens :stop? bool}, ENTRY the next (older) entry
   considered, BUDGET the token ceiling (0 = unlimited). Entries that
   project to no context message neither count nor end the walk; the first
   entry that does not fit ends it, except a summary entry, which still
   joins while TOTAL stays under 90% of the budget."
  [acc entry budget]
  (if (:stop? acc)
    acc
    (let [visible? (boolean (seq (session/context-messages entry)))
          tokens (if visible? (estimate-tokens entry) 0)
          total (:total acc)]
      (cond
        (not visible?) acc

        (or (not (pos? budget)) (<= (+ total tokens) budget))
        (-> acc
            (assoc :kept (cons entry (:kept acc)))
            (assoc :total (+ total tokens)))

        (and (contains? #{:compaction :branch-summary} (:role entry))
             (< total (* 0.9 budget)))
        (-> acc
            (assoc :kept (cons entry (:kept acc)))
            (assoc :total (+ total tokens))
            (assoc :stop? true))

        :else (assoc acc :stop? true)))))

(defn prepare-branch-entries
  "The branch entries a summary should cover within TOKEN-BUDGET, in
   chronological order (pi: prepareBranchEntries — kmet has no
   file-operation tracking, so the read/modified file lists are not
   collected). A nil or zero budget keeps everything."
  [entries token-budget]
  (vec (:kept (reduce #(branch-budget-step %1 %2 (or token-budget 0))
                      {:kept [] :total 0 :stop? false}
                      (reverse entries)))))

(defn branch-summary-messages
  "The full message list for a branch summarization call (pi:
   generateBranchSummary): the summarization system prompt + a single user
   message carrying the serialized abandoned-branch entries in
   <conversation> tags and the structured-summary prompt, with optional
   custom instructions appended. REPLACE-INSTRUCTIONS? (pi:
   replaceInstructions) makes CUSTOM-INSTRUCTIONS replace the builtin
   branch-summary prompt entirely instead of being appended as
   \"Additional focus\" — used by extensions (e.g. /end-review) that ship
   their own complete summary format."
  ([entries custom-instructions]
   (branch-summary-messages entries custom-instructions false))
  ([entries custom-instructions replace-instructions?]
   [{:role :system :content [{:type :text :text summarization-system-prompt}]}
    {:role :user
     :content [{:type :text
                :text (str "<conversation>\n"
                           (serialize-conversation entries)
                           "\n</conversation>\n\n"
                           (cond
                             (and replace-instructions? (seq custom-instructions))
                             custom-instructions

                             (seq custom-instructions)
                             (str branch-summary-prompt "\n\nAdditional focus: " custom-instructions)

                             :else
                             branch-summary-prompt))}]}]))

;; ─── Failure reporting (pi: getSummarizationFailure + agent-session) ──────

(defn summarization-failure
  "The failure message for a summarization result, or nil when it succeeded
   (pi: getSummarizationFailure). LABEL names the call (\"Summarization\",
   \"Branch summarization\", ...); an aborted call is not a failure."
  [{:keys [stop-reason error-message]} label]
  (case stop-reason
    :error (str label " failed: " (or error-message "Unknown error"))
    :length (str label
                 " failed: generation hit the token cap and the summary is incomplete")
    nil))

(defn compaction-failure-message
  "The message a failed compaction reports, prefixed with its reason (pi:
   agent-session compact / _runAutoCompaction — `Compaction failed: …`
   manual, `Auto-compaction failed: …` threshold, `Context overflow recovery
   failed: …` overflow)."
  [reason message]
  (str (case reason
         :manual "Compaction failed: "
         :overflow "Context overflow recovery failed: "
         "Auto-compaction failed: ")
       (or message "compaction failed")))
