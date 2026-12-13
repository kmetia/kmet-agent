(ns kmet.extensions.vcc.extract
  "Text, tool-call and tracked-command extraction for the VCC
   compactor (pi-vcc text/tool extraction)."
  (:require [clojure.string :as str]
            [kmet.app.tools.util :as tool-util]))

(def ^:private max-user-chars 300)

;; ─── Text ────────────────────────────────────────────────────────────────

(defn text-of-content
  "Plain text of a message content string or block vector. Tool-result blocks
   carry their text in :content (a string or a nested block vector)."
  [content]
  (cond
    (string? content) content
    (nil? content) ""
    (vector? content)
    (str/join "\n"
              (keep (fn [b]
                      (case (:type b)
                        :text (:text b)
                        :tool_result (text-of-content (:content b))
                        nil))
                    content))
    :else (str content)))

(defn content-summary
  "A message's text plus a compact image marker."
  [content]
  (let [text (text-of-content content)
        images (if (vector? content)
                 (count (filter #(= :image (:type %)) content))
                 0)]
    (str/join " "
              (cond-> []
                (seq (str/trim text)) (conj text)
                (pos? images) (conj (str "[" images " image(s)]"))))))

(defn sanitize
  "Strip ANSI/control bytes and normalize line endings."
  [s]
  (-> (or s "")
      (str/replace #"\u001b\[[0-9;?]*[ -/]*[@-~]" "")
      (str/replace #"[\u0000-\u0008\u000B\u000C\u000E-\u001F]" "")
      (str/replace "\r\n" "\n")
      (str/replace "\r" "\n")
      str/trim))

(defn- one-line [s]
  (str/trim (str/replace (sanitize s) #"\s+" " ")))

(defn clip
  "One line, clipped head/tail to LIMIT characters."
  [s limit]
  (let [s (one-line s)
        limit (clojure.core/max 1 (long limit))]
    (if (<= (count s) limit)
      s
      (let [head (clojure.core/max 1 (- limit 20))
            tail (clojure.core/max 0 (clojure.core/min 15 (- limit head 5)))]
        (if (pos? tail)
          (str (subs s 0 head) " ... " (subs s (- (count s) tail)))
          (subs s 0 limit))))))

(defn clip-block
  "Multi-line text clipped to MAX characters."
  [s max]
  (let [s (sanitize s)]
    (if (<= (count s) max)
      s
      (str (subs s 0 (- max 30)) "\n...[text truncated]"))))

(defn- clip-head
  "One line clipped at LIMIT characters, keeping the beginning."
  [s limit]
  (let [s (one-line s)]
    (if (<= (count s) limit) s (subs s 0 limit))))

;; ─── Text budgets (pi-vcc: brief.ts) ────────────────────────────────────

(def ^:private stop-words
  #{"a" "an" "the" "is" "are" "was" "were" "be" "been" "being"
    "have" "has" "had" "do" "does" "did" "will" "would" "could"
    "should" "may" "might" "shall" "can" "need" "must"
    "to" "of" "in" "for" "on" "with" "at" "by" "from" "as"
    "into" "through" "during" "before" "after" "above" "below"
    "between" "under" "over"
    "and" "but" "or" "nor" "not" "so" "yet" "both" "either"
    "neither" "each" "every" "all" "any" "few" "more" "most"
    "other" "some" "such" "no"
    "that" "this" "these" "those" "it" "its"
    "i" "me" "my" "we" "our" "you" "your" "he" "him" "his"
    "she" "her" "they" "them" "their" "who" "which" "what"
    "if" "then" "than" "when" "where" "how" "just" "also"})

(defn- normalize-for-token-budget [text]
  (-> (or text "")
      (str/replace #"\r\n?" "\n")
      (str/replace #"[^\S\n]+" " ")
      (str/replace #"\n{3,}" "\n\n")
      str/trim))

(defn- token-spans
  "Every letter/digit run in TEXT with its character span."
  [text]
  (loop [s text offset 0 spans []]
    (if-let [t (re-find #"[\p{L}\p{N}]+" s)]
      (let [at (str/index-of s t)]
        (recur (subs s (+ at (count t)))
               (+ offset at (count t))
               (conj spans {:start (+ offset at)
                            :end (+ offset at (count t))
                            :text t})))
      spans)))

(defn- significant-spans [text]
  (->> (token-spans text)
       (remove #(stop-words (str/lower-case (:text %))))
       vec))

(defn truncate-tokens
  "Keep the first LIMIT significant words (pi-vcc: truncateTokens)."
  [text limit]
  (let [flat (normalize-for-token-budget text)
        words (significant-spans flat)]
    (if (<= (count words) limit)
      flat
      (str (subs flat 0 (:end (nth words (dec limit))))
           "...(truncated)"))))

(defn truncate-tokens-head-tail
  "Keep HEAD and TAIL significant words, marking the cut (pi-vcc:
   truncateTokensHeadTail)."
  [text head tail]
  (let [flat (normalize-for-token-budget text)
        words (significant-spans flat)]
    (if (<= (count words) (+ head tail))
      flat
      (str (subs flat 0 (:end (nth words (dec head))))
           "\n...(middle truncated)...\n"
           (subs flat (:start (nth words (- (count words) tail))))))))

(def ^:private self-talk-prefix
  #"^\s*(?:hmm|wait|actually|oh|okay|ok|well|so)[,.!\s-]+")

(defn strip-self-talk [text]
  (loop [t (or text "") n 0]
    (if (>= n 2)
      t
      (let [next-t (str/replace t self-talk-prefix "")]
        (if (= next-t t) t (recur next-t (inc n)))))))

(def ^:private bash-cap 240)
(def ^:private pipe-tail-re
  #"\s*\|\s*(?:head|tail|sort|wc|column|tr|cut|awk|uniq|python3|node|bun)(?:\s[^|]*)?$")
(def ^:private trivial-line-re
  #"^(?:set\s+[-+]|cd\s+\S+$|export\s+\w+=|(?:source|\.)\s+\S+|pwd$|true$|:$|#)")
(def ^:private heredoc-open-re
  #"(?<![\w)])<<-?\s*[\"']?([A-Za-z_]\w*)[\"']?")
(def ^:private filewriter-heredoc-re #"(?:^|[|&;]\s*)(?:cat|tee|dd)\b")
(def ^:private heredoc-body-cap 80)
(def ^:private body-noise-re
  #"^(?:import\s|from\s+\S+\s+import|require\(|const\s+\w+\s*=\s*require|#|\/\/|\"\"\"|'''|\"use strict\"|use\s+strict|<\?php)")

(defn- heredoc-close-index
  "The line index of the heredoc terminator opened at I, or -1 when the
   opener has no closing line downstream (pi-vcc: a stray << is not a
   heredoc)."
  [lines i]
  (when-let [[_ term] (re-find heredoc-open-re (nth lines i))]
    (loop [j (inc i)]
      (when (< j (count lines))
        (if (= (str/trim (nth lines j)) term) j (recur (inc j)))))))

(defn- strip-cd-prefix [line]
  (str/trim (str/replace line #"^cd\s+\S+\s*&&\s*" "")))

(defn- strip-pipe-tail [line]
  (loop [c line n 0]
    (if (>= n 3)
      (str/trim c)
      (let [next-c (str/replace c pipe-tail-re "")]
        (if (= next-c c) (str/trim c) (recur next-c (inc n)))))))

(defn compress-bash
  "One-line semantic compression of a bash command (pi-vcc: compressBash):
   heredoc bodies are dropped or previewed, scaffolding-only lines filtered,
   and cd/pipe wrappers stripped."
  [raw]
  (let [raw (or raw "")
        raw-lines (str/split-lines raw)
        kept (loop [i 0 acc []]
               (if (>= i (count raw-lines))
                 acc
                 (let [line (nth raw-lines i)
                       close (heredoc-close-index raw-lines i)
                       preview (when (and close
                                          (not (re-find filewriter-heredoc-re line)))
                                 (first (keep (fn [j]
                                                (let [t (str/trim (nth raw-lines j))]
                                                  (when (and (seq t)
                                                             (not (re-find body-noise-re t)))
                                                    t)))
                                              (range (inc i) close))))
                       line (if preview
                              (str (str/trim line) " "
                                   (let [t (if (> (count preview) heredoc-body-cap)
                                             (str (subs preview 0 (dec heredoc-body-cap)) "…")
                                             preview)] t))
                              line)]
                   (recur (if close (inc close) (inc i))
                          (conj acc line)))))
        lines (->> kept (map str/trim) (remove str/blank?) vec)]
    (if (empty? lines)
      (str/trim raw)
      (let [meaningful (->> lines
                            (remove #(re-find trivial-line-re %))
                            (map #(strip-pipe-tail (strip-cd-prefix %)))
                            (remove str/blank?))
            chosen (if (seq meaningful)
                     meaningful
                     [(strip-pipe-tail (strip-cd-prefix (first lines)))])
            cmd (str/join "; " chosen)]
        (if (> (count cmd) bash-cap)
          (str (subs cmd 0 (- bash-cap 3)) "...")
          cmd)))))

;; ─── Skill and noise filtering (pi-vcc: skill-collapse/filter-noise) ─────

(def ^:private skill-block-pattern
  #"(?s)<skill\s+name=\"([^\"]+)\"[^>]*>.*?(?:</skill>|$)")

(defn collapse-skill-text
  "Replace each <skill name=\"X\">…</skill> block with [skill: X]."
  [text]
  (str/replace (or text "") skill-block-pattern "[skill: $1]"))

(def noise-tool-names
  #{"todowrite" "todoread" "toolsearch" "websearch" "askuser"
    "exitspecmode" "generatedroid"})

(def ^:private noise-user-strings
  ["Continue from where you left off."
   "No response requested."
   "IMPORTANT: TodoWrite was not called yet."])

(def ^:private xml-wrapper-pattern
  #"(?s)<(system-reminder|ide_opened_file|command-message|context-window-usage)[^>]*>.*?</\1>")

(defn clean-user-text
  "Remove injected XML wrappers and surrounding whitespace from user text."
  [text]
  (-> (or text "")
      (str/replace xml-wrapper-pattern "")
      str/trim))

(defn noise-user-text?
  "True when TEXT is injected boilerplate rather than the user's words."
  [text]
  (let [trimmed (str/trim (or text ""))]
    (or (some #(str/includes? trimmed %) noise-user-strings)
        (empty? (clean-user-text trimmed)))))

(defn- word-count
  "Approximate word count: whitespace-separated words, with CJK runs counted
   per character so a two-character reply is not treated as one word."
  [text]
  (reduce +
          0
          (for [segment (re-seq #"[\p{L}\p{N}]+" text)]
            (if (re-find #"[\u4e00-\u9fff\u3040-\u30ff\uac00-\ud7af]" segment)
              (count segment)
              1))))

(defn user-line
  "The user's own words in one message, on one line (pi-vcc: userLine).
   Skill-only messages and tool-injected text are not user turns; one-word
   replies are dropped, and a long message keeps its first 300 characters."
  [text]
  (let [skills (mapv second (re-seq skill-block-pattern text))
        rest (-> text
                 (str/replace skill-block-pattern " ")
                 clean-user-text
                 (str/replace #"\s+" " ")
                 str/trim)]
    (cond
      (str/starts-with? rest "<") ""
      (< (word-count rest) 2) ""
      :else (clip-head (if (seq skills)
                         (str "[skill: " (str/join ", " skills) "] " rest)
                         rest)
                       max-user-chars))))

;; ─── Tool calls ──────────────────────────────────────────────────────────

(def read-tools #{"read" "read_file" "view"})
(def edit-tools
  #{"edit" "write" "edit_file" "write_file" "multiedit" "quick_edit"
    "target_edit" "apply_patch"})

(def ^:private tool-summary-fields
  {"read" "path" "edit" "path" "write" "path"
   "glob" "pattern" "grep" "pattern"})

(defn tool-call-line
  "One tool-call line, marked when its result failed (pi-vcc: toolOneLiner)."
  [tc result]
  (let [name (or (:name tc) "tool")
        lname (tool-util/tool-name tc)
        paths (tool-util/tool-paths tc)
        field (tool-summary-fields lname)
        field-value (when field (tool-util/arg tc (keyword field)))
        v (cond
            (string? field-value) field-value
            (seq paths) (first paths)
            (= "bash" lname) (compress-bash (or (tool-util/arg tc :command) ""))
            :else (or (tool-util/arg tc :query) (tool-util/arg tc :command)
                      (tool-util/arg tc :pattern)))
        more (when (> (count paths) 1) (str " +" (dec (count paths))))
        line (str "* " name
                  (when (seq (str v))
                    (str " \"" (clip (str v) 160) "\"" more)))]
    (if (:is-error result)
      (let [error (clip (:text result) 120)]
        (str line " [failed" (when (seq error) (str ": " error)) "]"))
      line)))

;; ─── Tracked commands (pi-vcc: extract/tracked-commands.ts) ─────────────

(def command-separator " | ")
(def commands-per-name 10)
(def ^:private max-entry-chars 80)

(defn cap-items
  "Join ITEMS oldest-first, keeping the newest LIMIT behind a leading
   (+N earlier) marker (pi-vcc: capItems)."
  [items limit join-with]
  (let [items (vec items)]
    (if (<= (count items) limit)
      (str/join join-with items)
      (str "(+" (- (count items) limit) " earlier) "
           (str/join join-with (subvec items (- (count items) limit)))))))

(defn- unquoted-separators
  "Indexes of unquoted shell separators (;, &, |, newline) in CMD."
  [cmd]
  (let [n (count cmd)]
    (loop [i 0 quote nil seps []]
      (if (>= i n)
        seps
        (let [c (nth cmd i)]
          (cond
            quote
            (cond
              (and (= c \\) (= quote \")) (recur (+ i 2) quote seps)
              (= c quote) (recur (inc i) nil seps)
              :else (recur (inc i) quote seps))

            (= c \\) (recur (+ i 2) nil seps)

            (or (= c \') (= c \")) (recur (inc i) c seps)

            (and (= c \#)
                 (or (zero? i)
                     (contains? #{\space \; \& \| \( \newline} (nth cmd (dec i)))))
            (recur (loop [j (inc i)]
                     (if (and (< j n) (not= (nth cmd j) \newline))
                       (recur (inc j))
                       j))
                   nil seps)

            (and (= c \&)
                 (or (and (pos? i) (contains? #{\> \<} (nth cmd (dec i))))
                     (and (< (inc i) n) (= (nth cmd (inc i)) \>))))
            (recur (inc i) nil seps)

            (contains? #{\; \& \| \newline} c)
            (recur (inc i) nil (conj seps i))

            :else (recur (inc i) nil seps)))))))

(defn- capture-entry [text]
  (let [seps (unquoted-separators text)]
    (str/trim (if (seq seps) (subs text 0 (first seps)) text))))

(def ^:private wrappers #{"sudo" "env" "nohup" "time" "command"})
(def ^:private wrapper-value-flags
  {"sudo" #"^-[ugpCDRT]$"
   "env" #"^-[uS]$"})

(defn- token-at [cmd pos]
  (let [n (count cmd)
        pos (loop [p pos]
              (if (and (< p n) (contains? #{\space \tab} (nth cmd p)))
                (recur (inc p))
                p))
        t (or (re-find #"^\S+" (subs cmd pos)) "")]
    [t pos]))

(defn- skip-to-command [cmd pos]
  (loop [pos pos]
    (let [[tok at] (token-at cmd pos)]
      (cond
        (empty? tok) at
        (re-find #"^[A-Za-z_]\w*=" tok) (recur (+ at (count tok)))
        (not (contains? wrappers tok)) at
        :else
        (recur
         (loop [p (+ at (count tok))]
           (let [[flag fat] (token-at cmd p)]
             (if (str/starts-with? flag "-")
               (let [p (+ fat (count flag))
                     p (if (and (wrapper-value-flags tok)
                                (re-find (wrapper-value-flags tok) flag))
                         (let [[value vat] (token-at cmd p)]
                           (+ vat (count value)))
                         p)]
                 (recur p))
               p))))))))

(defn- find-top-level-invocations
  "Start positions of top-level NAME invocations (pi-vcc:
   findTopLevelInvocations)."
  [cmd name]
  (let [bounds (cons 0 (map inc (unquoted-separators cmd)))]
    (vec (keep (fn [bound]
                 (let [pos (skip-to-command cmd bound)
                       after (when (<= (+ pos (count name)) (count cmd))
                               (nth cmd (+ pos (count name)) nil))]
                   (when (and (str/starts-with? (subs cmd (min pos (count cmd))) name)
                              (or (nil? after)
                                  (contains? #{\space \tab \newline \return} after)))
                     bound)))
               bounds))))

(def ^:private ssh-bool-flag #"^-[46ACfGgKkMNTtVvXxYynaq]+$")

(defn- ssh-remote-command
  "Everything after ssh's target token, trimmed (pi-vcc: sshRemoteCommand)."
  [after-ssh]
  (let [tokens (loop [s after-ssh offset 0 acc []]
                 (if-let [t (re-find #"\S+" s)]
                   (let [at (str/index-of s t)]
                     (recur (subs s (+ at (count t)))
                            (+ offset at (count t))
                            (conj acc {:text t :start (+ offset at)})))
                   acc))]
    (loop [i 0]
      (if (and (< i (count tokens))
               (str/starts-with? (:text (nth tokens i)) "-"))
        (recur (+ i (if (re-find ssh-bool-flag (:text (nth tokens i))) 1 2)))
        (when-let [target (nth tokens i nil)]
          (let [rest (str/trim (subs after-ssh (+ (:start target)
                                                  (count (:text target)))))]
            (when (seq rest) rest)))))))

(defn- render-tracked-entry [entry]
  (let [line (-> entry
                 (str/replace #"\s+" " ")
                 (str/replace command-separator " \\| "))]
    (if (> (count line) max-entry-chars)
      (str (subs line 0 max-entry-chars) "…")
      line)))

(defn tracked-commands
  "NAME -> entries seen, in the configured names' order. Only bash tool calls
   are read; when ssh is tracked, its remote command is scanned too."
  [blocks track-commands]
  (let [names (vec track-commands)]
    (if (empty? names)
      []
      (let [track-ssh? (some #(= "ssh" %) names)
            commands (for [b blocks
                           :when (= :assistant (:role b))
                           tc (:tool-calls b)
                           :when (= "bash" (tool-util/tool-name tc))
                           :let [cmd (tool-util/arg tc :command)]
                           :when (and (string? cmd) (seq cmd))]
                       cmd)
            state (atom (zipmap names (repeat [])))]
        (doseq [cmd commands
                name names
                start (find-top-level-invocations cmd name)]
          (let [item (capture-entry (str/trim (subs cmd start)))]
            (when (seq item)
              (swap! state update name
                     (fn [entries]
                       (conj (vec (remove #(= % item) entries)) item))))))
        (when track-ssh?
          (doseq [cmd commands
                  bound (find-top-level-invocations cmd "ssh")]
            (let [seg (subs cmd bound)
                  pos (skip-to-command seg 0)
                  remote (ssh-remote-command (subs seg (+ pos 3)))]
              (when remote
                (let [unquoted (str/replace remote #"['\"]" "")]
                  (doseq [name names
                          :when (not= name "ssh")
                          start (find-top-level-invocations unquoted name)]
                    (let [item (capture-entry (str/trim (subs unquoted start)))]
                      (when (seq item)
                        (swap! state update name
                               (fn [entries]
                                 (conj (vec (remove #(= % item) entries))
                                       item)))))))))))
        (->> names
             (keep (fn [name]
                     (let [entries (get @state name)]
                       (when (seq entries)
                         {:name name
                          :entries (mapv render-tracked-entry
                                         (take-last commands-per-name entries))}))))
             vec)))))
