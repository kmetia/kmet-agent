;; kmet.app.libs.clj-edit-delimiters — Shared delimiter parsing and repair.
;;
;; Edamame-based parse reports and indentation-aware, delimiter-only
;; repair shared by the clj-edit engine, clojure extension tools and eval.

(ns kmet.app.libs.clj-edit-delimiters
  (:require [clojure.string :as str]
            [edamame.core :as e]
            [parinferish.core :as parinferish]))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Parse errors and delimiter repair
;; ═══════════════════════════════════════════════════════════════════════════════

(defn parse-error-details
  "Nil when S parses cleanly; otherwise the edamame ex-data map of the
   first reader error (:type :edamame/error, carrying :row :col — plus
   :edamame/expected-delimiter / :edamame/opened-delimiter /
   :edamame/opened-delimiter-loc and a :message string when the failure is
   a delimiter imbalance). Failures that are not edamame reader errors
   (raw exceptions) return nil."
  [s]
  (try
    (e/parse-string-all s {:all true
                           :features #{:bb :clj :cljs :cljr :default}
                           :read-cond :allow
                           :readers (fn [_tag] (fn [data] data))
                           :auto-resolve name})
    nil
    (catch clojure.lang.ExceptionInfo ex
      (when (= :edamame/error (:type (ex-data ex)))
        (assoc (ex-data ex) :message (ex-message ex))))
    (catch Exception _ nil)))

(defn- delimiter-details?
  "True when edamame ex-data describes a delimiter error."
  [data]
  (or (contains? data :edamame/opened-delimiter)
      (contains? data :edamame/expected-delimiter)))

(defn delimiter-details
  "Nil when S has no DELIMITER error; otherwise the edamame ex-data map
   with :row :col :edamame/expected-delimiter :edamame/opened-delimiter
   and :edamame/opened-delimiter-loc. Only delimiter errors are returned —
   unbalanced parens/brackets/braces and unterminated strings. Other parse
   failures (bad token) return nil; use parse-error-details to see those."
  [s]
  (when-let [data (parse-error-details s)]
    (when (delimiter-details? data)
      data)))

(defn delimiter-error?
  "True when S has a delimiter error (unbalanced parens/brackets/braces).
   Detection via edamame: parse with all reader features enabled; an
   :edamame/error carrying an unclosed opener or an unexpected closer is a
   delimiter error. Non-delimiter parse failures (e.g. bad token) and
   unknown exceptions are NOT delimiter errors."
  [s]
  (boolean (delimiter-details s)))

;; ── Parse problem reports ─────────────────────────────────────────────────
;; Shared rejection/warning text for every consumer of parse validation:
;; the three tools (clojure_edit, clojure_edit_replace_sexp,
;; clojure_paren_repair) and the write/edit hooks. Every report states WHAT
;; failed (file path or argument label), WHERE (line/col from edamame) and
;; WHY (expected vs opened delimiter, or the reader's message).

(defn- char-at-pos
  "The character at 1-based ROW/COL in SOURCE, or nil when out of range."
  [source row col]
  (when (and source row col (pos? row) (pos? col))
    (let [line (get (vec (str/split-lines source)) (dec row))]
      (when (and line (<= col (count line)))
        (subs line (dec col) col)))))

(defn delimiter-report
  "Human-readable report for DETAILS (from delimiter-details) about the
   text SOURCE, labeled WHAT — a file path or an argument label like
   \"content\". SOURCE supplies the offending character: on an unexpected
   closer edamame reports BLANK delimiter strings — truthy empty strings
   that would render as '' — so the report reads the character at the error
   position instead. Includes expected vs opened delimiters and opened-at
   location when available, so the agent can pinpoint the imbalance."
  [what details source]
  (let [row        (:row details)
        col        (:col details)
        expected   (:edamame/expected-delimiter details)
        opened     (:edamame/opened-delimiter details)
        opened-loc (:edamame/opened-delimiter-loc details)
        orow       (:row opened-loc)
        ocol       (:col opened-loc)
        ;; blank strings are truthy in Clojure — test blankness, not nil
        non-blank? #(and (string? %) (not (str/blank? %)))
        expected?  (non-blank? expected)
        opened?    (non-blank? opened)
        found      (when-not (or expected? opened?)
                     (char-at-pos source row col))]
    (str "Unbalanced delimiters in " what
         (when (and row col)
           (str " at line " row ", col " col))
         (cond
           (and expected? opened?) (str ": expected '" expected "' to close '" opened "'")
           expected?               (str ": unexpected '" expected "'")
           opened?                 (str ": unclosed '" opened "'")
           found                   (str ": unexpected '" found "'")
           :else                   ": unexpected closing delimiter")
         (when (and orow ocol)
           (str " (opened at line " orow ", col " ocol ")"))
         ".")))

(defn- syntax-report
  "Human-readable report for a non-delimiter reader error DETAILS,
   labeled WHAT: \"Syntax error in <what> at line r, col c:
   <reader message>.\""
  [what details]
  (let [loc (when (and (:row details) (:col details))
              (str " at line " (:row details) ", col " (:col details)))
        msg (:message details)]
    (str "Syntax error in " what loc
         (when-not (str/blank? msg) (str ": " msg))
         ".")))

(defn parse-problem
  "The first parse problem in SOURCE, labeled WHAT (a file path or an
   argument label like \"content\"): {:kind :delimiter|:syntax :report str},
   or nil when SOURCE parses cleanly. :kind separates repair strategies —
   a delimiter-only repair can fix delimiters, syntax errors need
   manual edits."
  [what source]
  (when-let [details (parse-error-details source)]
    (if (delimiter-details? details)
      {:kind :delimiter
       :report (delimiter-report what details source)}
      {:kind :syntax
       :report (syntax-report what details)})))

;; ── Delimiter-only repair ─────────────────────────────────────────────────
;; parinferish indent mode is made for interactive editing: when a matching
;; closer is followed by deeper-indented continuation lines it *moves* that
;; closer past them, pulling tokens into the inner form — e.g.
;; ((var status/show-status-indicator!) cs :compaction
;;  (status-indicator/make-compaction-status-indicator)) becomes
;; ((var status/show-status-indicator! cs :compaction ...)), breaking the
;; call. Repair must never restructure valid code, so parinferish is used
;; only as a tokenizer ({:mode nil} never rebalances) and the
;; indentation-based closing decisions live here: explicit matched pairs
;; are authoritative — never moved, closed early, or dropped — while
;; stray/mismatched closers are dropped and openers with no explicit
;; closer are closed at the end of their indentation block (or before
;; trailing whitespace/comments at EOF).

(defn- delim-end
  "The closing delimiter for OPEN, or nil when OPEN is not an opener.
   Openers include the `#{` set literal."
  [open]
  (get {"(" ")" "[" "]" "{" "}" "#{" "}"} open))

(defn- flat-tokens
  "S's tokens as a vector, in order, with parinferish's :line/:column/:indent
   and :whitespace? metadata. `:mode nil` builds the tree from the explicit
   delimiters without rebalancing, so this is exactly S's token sequence."
  [s]
  (letfn [(leaves [x]
            (if (and (vector? x) (= :collection (first x)))
              (mapcat leaves (rest x))
              [x]))]
    (vec (mapcat leaves
                 (parinferish/flatten identity (parinferish/parse s {:mode nil}))))))

(defn- close-delim? [s] (contains? #{")" "]" "}"} s))

(defn- token-text
  "The text of a parinferish token."
  [token]
  (str/join (rest token)))

(defn- delimiter-token [delimiter]
  [:delimiter delimiter])

(defn- matched-delims
  "Which delimiter tokens form an explicit matched pair: [OPENS CLOSES],
   sets of token indices from a plain stack scan. Matched pairs are
   authoritative — repair never moves, drops, or closes them early."
  [tokens]
  (loop [i 0 st [] opens #{} closes #{}]
    (if (= i (count tokens))
      [opens closes]
      (let [s (token-text (nth tokens i))]
        (cond
          (delim-end s)
          (recur (inc i) (conj st i) opens closes)

          (close-delim? s)
          (if (and (seq st)
                   (= (delim-end (token-text (nth tokens (peek st)))) s))
            (recur (inc i) (pop st) (conj opens (peek st)) (conj closes i))
            (recur (inc i) st opens closes))

          :else
          (recur (inc i) st opens closes))))))

(defn- pop-unmatched
  "Pop unmatched openers deeper than INDENT, returning [STACK CLOSERS]."
  [stack indent]
  (loop [stack stack closers []]
    (if-let [top (peek stack)]
      (if (and (not (:matched? top)) (< indent (:indent top)))
        (recur (pop stack) (conj closers (delim-end (:open top))))
        [stack closers])
      [stack closers])))

(defn- balance-delimiters
  "Delimiter-only repair: explicit matched pairs are kept exactly where the
   author wrote them; unmatched closers are dropped; an opener with no
   explicit closer is closed at the end of its indentation block (or before
   trailing whitespace/comments at EOF). No existing delimiter or token is
   ever moved."
  [s]
  (let [tokens (flat-tokens s)
        [matched-opens matched-closes] (matched-delims tokens)]
    (loop [i 0 out [] trivia [] stack []]
      (if (< i (count tokens))
        (let [t (nth tokens i)
              txt (token-text t)
              tag (first t)]
          (cond
            (and (= :delimiter tag) (delim-end txt))
            (recur (inc i)
                   (into out (conj trivia t))
                   []
                   (conj stack {:open txt
                                :indent (:indent (meta t))
                                :matched? (matched-opens i)}))

            (and (= :delimiter tag) (close-delim? txt))
            (if (matched-closes i)
              (recur (inc i) (into out (conj trivia t)) [] (pop stack))
              (recur (inc i) out trivia stack))

            (= :newline-and-indent tag)
            (let [[stack closers] (pop-unmatched stack (:indent (meta t)))]
              (recur (inc i)
                     (into out (map delimiter-token closers))
                     (conj trivia t)
                     stack))

            (true? (:whitespace? (meta t)))
            (recur (inc i) out (conj trivia t) stack)

            :else
            (recur (inc i) (into out (conj trivia t)) [] stack)))
        (let [pending (map (comp delimiter-token delim-end :open) (rseq stack))]
          (str/join "" (map token-text (concat out pending trivia))))))))

(defn repair-delimiters
  "Fix unbalanced delimiters in S. Returns [text fixed?]:
   - no delimiter error → [s false]
   - balanced by inserting/deleting delimiter characters → [repaired true]
   - still unbalanced (e.g. unterminated string) → [s false]"
  [s]
  (if (delimiter-error? s)
    (try
      (let [repaired (balance-delimiters s)]
        (if (delimiter-error? repaired)
          [s false]
          [repaired (not= s repaired)]))
      (catch Exception _ [s false]))
    [s false]))
