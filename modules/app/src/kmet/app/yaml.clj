(ns kmet.app.yaml
  "Minimal YAML subset parser + frontmatter extraction (pi: the yaml npm
   package + utils/frontmatter.js). Self-contained, babashka-compatible
   (stdlib only). App-internal rather than a shared-layer contract; extensions
   can still require it by reference like any loaded kmet.* namespace.

   Combines the former yaml-lite (parsing) and frontmatter (--- delimiter
   extraction) helpers into a single module —
   frontmatter is a thin wrapper over the parser.

   Supports: top-level maps, plain scalars (strings, booleans incl. case
   variants, null, integers, floats), single/double-quoted scalars (with
   escapes and multi-line YAML folding), | and > block scalars (chomping
   -/+, explicit indent digit), # comments (outside quotes, preceded by
   whitespace), lists (including at a key's own indent), nested maps/lists
   via indentation, and compact mappings (a: b: c, - name: v).

   Not supported (documented): flow collections ({...}, [...]), anchors,
   aliases, tags, multi-document streams, multi-line plain scalars without
   a block indicator. Unknown double-quote escapes are kept literally;
   duplicate keys resolve to the last value (pi's yaml throws)."
  (:require [clojure.string :as str]))

;; ─── Line preprocessing ────────────────────────────────────────────────────

(defn- indent-of
  [line]
  (count (take-while #(= \space %) line)))

(defn- scan-line
  "Strip a trailing # comment from one physical line, respecting quoted
   scalars. q is the quote char still open from a previous line, or nil.
   Returns {:text cleaned-line :quote quote-still-open-or-nil}. Inside
   single quotes '' is an escaped quote; inside double quotes a backslash
   escapes the next character. A quote opens only at token start."
  [line q]
  (let [n (count line)
        out (volatile! (transient []))]
    (loop [i 0
           q q
           prev-space true]
      (if (>= i n)
        {:text (str/join (persistent! @out)) :quote q}
        (let [c (nth line i)
              next-c (when (< (inc i) n) (nth line (inc i)))]
          (cond
            (= q \')
            (cond
              (and (= c \') (= next-c \'))
              (do (vswap! out conj! c)
                  (vswap! out conj! next-c)
                  (recur (+ i 2) q false))

              (= c \')
              (do (vswap! out conj! c)
                  (recur (inc i) nil false))

              :else
              (do (vswap! out conj! c)
                  (recur (inc i) q false)))

            (= q \")
            (cond
              (= c \\)
              (if next-c
                (do (vswap! out conj! c)
                    (vswap! out conj! next-c)
                    (recur (+ i 2) q false))
                (do (vswap! out conj! c)
                    (recur (inc i) q false)))

              (= c \")
              (do (vswap! out conj! c)
                  (recur (inc i) nil false))

              :else
              (do (vswap! out conj! c)
                  (recur (inc i) q false)))

            (and (or (= c \') (= c \")) prev-space)
            (do (vswap! out conj! c)
                (recur (inc i) c false))

            (and (= c \#) prev-space)
            {:text (str/join (persistent! @out)) :quote q}

            :else
            (do (vswap! out conj! c)
                (recur (inc i) nil (or (= c \space) (= c \tab))))))))))

(defn- preprocess
  "Split into lines with indentation and blank markers. CRLF normalized.
   :raw keeps the original line (block scalar content includes # etc. as
   literal text); :text has comments stripped for key/value parsing."
  [s]
  (let [lines (str/split (str/replace s #"\r\n|\r" "\n") #"\n" -1)]
    (mapv (fn [line]
            (let [cleaned (:text (scan-line line nil))
                  indent (indent-of cleaned)]
              {:indent indent
               :text (subs cleaned indent)
               :raw line
               :blank (str/blank? cleaned)}))
          lines)))

;; ─── Scalars ───────────────────────────────────────────────────────────────

(def ^:private null-words #{"null" "Null" "NULL" "~" ""})
(def ^:private true-words #{"true" "True" "TRUE"})
(def ^:private false-words #{"false" "False" "FALSE"})

(defn- parse-double-quoted
  "Resolve double-quoted YAML escapes. Unknown escapes keep the char
   (lenient; pi's yaml throws)."
  [s]
  (let [n (count s)
        out (volatile! (transient []))
        hex (fn [start len]
              (let [h (subs s start (min n (+ start len)))]
                (try (char (Integer/parseInt h 16))
                     (catch Exception _ \uFFFD))))]
    (loop [i 0]
      (if (>= i n)
        (str/join (persistent! @out))
        (let [c (nth s i)]
          (if (not= c \\)
            (do (vswap! out conj! c) (recur (inc i)))
            (if (>= (inc i) n)
              (do (vswap! out conj! \\) (recur (inc i)))
              (let [e (nth s (inc i))]
                (case e
                  \n (do (vswap! out conj! \newline) (recur (+ i 2)))
                  \t (do (vswap! out conj! \tab) (recur (+ i 2)))
                  \r (do (vswap! out conj! \return) (recur (+ i 2)))
                  \0 (do (vswap! out conj! \u0000) (recur (+ i 2)))
                  \a (do (vswap! out conj! \u0007) (recur (+ i 2)))
                  \b (do (vswap! out conj! \u0008) (recur (+ i 2)))
                  \f (do (vswap! out conj! \u000c) (recur (+ i 2)))
                  \v (do (vswap! out conj! \u000b) (recur (+ i 2)))
                  \e (do (vswap! out conj! \u001b) (recur (+ i 2)))
                  \" (do (vswap! out conj! \") (recur (+ i 2)))
                  \\ (do (vswap! out conj! \\) (recur (+ i 2)))
                  \/ (do (vswap! out conj! \/) (recur (+ i 2)))
                  \x (do (vswap! out conj! (hex (+ i 2) 2)) (recur (+ i 4)))
                  \u (do (vswap! out conj! (hex (+ i 2) 4)) (recur (+ i 6)))
                  (do (vswap! out conj! e) (recur (+ i 2))))))))))))

(defn- parse-single-quoted
  "Single-quoted YAML scalar: '' is the escaped quote."
  [s]
  (str/replace s #"''" "'"))

(defn- parse-plain
  "Resolve a plain (unquoted) scalar per pi's yaml package (YAML 1.2 core
   subset): strings, booleans incl. case variants, null, ints, floats.
   Overflowing ints fall back to the string (parse-long is nil on
   overflow on both hosts)."
  [s]
  (let [s (str/trim s)]
    (cond
      (contains? null-words s) nil
      (contains? true-words s) true
      (contains? false-words s) false
      (re-matches #"[-+]?\d+" s) (or (parse-long s) s)
      (re-matches #"[-+]?(\d+\.\d+[eE][-+]?\d+|\d+\.\d+|\d+[eE][-+]?\d+|\.\d+)" s)
      (or (try (Double/parseDouble s) (catch Exception _ nil)) s)
      :else s)))

(defn- parse-scalar
  "Parse a single-line scalar (quoted or plain)."
  [v]
  (cond
    (and (str/starts-with? v "\"") (str/ends-with? v "\"") (>= (count v) 2))
    (parse-double-quoted (subs v 1 (dec (count v))))
    (and (str/starts-with? v "'") (str/ends-with? v "'") (>= (count v) 2))
    (parse-single-quoted (subs v 1 (dec (count v))))
    :else (parse-plain v)))

(defn- trailing-backslashes
  "Number of consecutive backslashes at the end of s."
  [s]
  (loop [i (dec (count s))
         n 0]
    (if (and (>= i 0) (= \\ (nth s i)))
      (recur (dec i) (inc n))
      n)))

(defn- trim-double-trailing-ws
  "Strip trailing whitespace from a double-quoted scalar line while keeping
   an escaped trailing whitespace char (backslash-space at line end)."
  [s]
  (loop [i (count s)]
    (if (zero? i)
      ""
      (let [c (nth s (dec i))]
        (if (or (= c \space) (= c \tab))
          (let [run-start (loop [j i]
                            (if (and (pos? j)
                                     (let [pc (nth s (dec j))]
                                       (or (= pc \space) (= pc \tab))))
                              (recur (dec j))
                              j))
                backslashes (loop [j run-start
                                   n 0]
                              (if (and (pos? j) (= \\ (nth s (dec j))))
                                (recur (dec j) (inc n))
                                n))]
            (if (odd? backslashes)
              (subs s 0 (inc run-start))
              (recur run-start)))
          (subs s 0 i))))))

(defn- fold-quoted-lines
  "Fold physical lines of a quoted scalar per YAML flow folding: breaks
   between content become spaces, blank lines become newlines, and an odd
   trailing backslash in a double-quoted line escapes the break."
  [segments quote-char]
  (let [lines (mapv (fn [seg]
                      (let [seg (str/triml seg)]
                        (if (= quote-char \")
                          (trim-double-trailing-ws seg)
                          (str/trimr seg))))
                    segments)]
    (loop [rest-lines (rest lines)
           acc (first lines)
           blanks 0]
      (if-let [seg (first rest-lines)]
        (if (empty? seg)
          (recur (rest rest-lines) acc (inc blanks))
          (let [escaped? (and (= quote-char \")
                              (odd? (trailing-backslashes acc)))
                sep (cond
                      (pos? blanks) (apply str (repeat blanks \newline))
                      escaped? ""
                      :else " ")
                acc (if (and escaped? (zero? blanks))
                      (subs acc 0 (dec (count acc)))
                      acc)]
            (recur (rest rest-lines) (str acc sep seg) 0)))
        acc))))

(defn- collect-quoted
  "Read continuation lines until the open quote closes. Returns
   [folded-scalar remaining-lines], or nil when the quote never closes."
  [v q ls]
  (loop [segments [v]
         ls ls
         q q]
    (if-let [{:keys [raw]} (first ls)]
      (let [{:keys [text quote]} (scan-line raw q)]
        (if quote
          (recur (conj segments text) (rest ls) quote)
          [(fold-quoted-lines (conj segments text) (first v)) (rest ls)]))
      nil)))

(defn- quoted-tail
  "If v starts a quoted scalar that remains open at the end of v, return
   its quote char; otherwise nil."
  [v]
  (when (and (seq v) (or (= \" (first v)) (= \' (first v))))
    (:quote (scan-line v nil))))

(defn- trim-value
  "Trim a scalar value; keep trailing whitespace while a quoted scalar is
   still open so multi-line folding can inspect it."
  [v]
  (let [v (str/triml v)]
    (if (quoted-tail v) v (str/trimr v))))

(defn- parse-scalar-node
  "Parse a scalar value from v, consuming continuation lines when v leaves
   a quoted scalar open. Returns [node remaining-lines]."
  [v ls]
  (if-let [q (quoted-tail v)]
    (if-let [[text rem] (collect-quoted v q ls)]
      [(parse-scalar text) rem]
      [(parse-scalar v) ls])
    [(parse-scalar v) ls]))

;; ─── Key/value structure ───────────────────────────────────────────────────

(defn- unquote-key
  "Strip matching quotes from a key. Keys stay strings (pi JS objects have
   string keys: 123 as a key yields the string 123)."
  [k]
  (let [k (str/trim k)]
    (cond
      (and (str/starts-with? k "\"") (str/ends-with? k "\"") (>= (count k) 2))
      (parse-double-quoted (subs k 1 (dec (count k))))
      (and (str/starts-with? k "'") (str/ends-with? k "'") (>= (count k) 2))
      (parse-single-quoted (subs k 1 (dec (count k))))
      :else k)))

(defn- parse-key-line
  "If text is a mapping entry 'key: value', return [key parsed-value]. A
   colon starts a key separator only when followed by whitespace or EOL, so
   URLs (http://x) and other colon-containing values are not split. Keys are
   unquoted but stay strings (pi JS object keys)."
  [text]
  (when-let [[_ k v] (re-matches #"([^:]+?):(?=\s|$)([\s\S]*)" text)]
    [(unquote-key k) (trim-value v)]))

(defn- inline-value?
  "True when v is a compact nested mapping (a: b) rather than a quoted
   scalar or block scalar. Used to decide map-vs-scalar for values."
  [v]
  (and (not (str/starts-with? v "\""))
       (not (str/starts-with? v "'"))
       (parse-key-line v)))

(defn- parse-inline
  "Parse an inline scalar or compact nested mapping (a: b: c). Returns
   [node remaining-lines]."
  [v ls]
  (if-let [[k v2] (inline-value? v)]
    (let [[node rem] (parse-inline v2 ls)]
      [{k node} rem])
    (parse-scalar-node v ls)))

;; ─── Block scalars (| and >) ──────────────────────────────────────────────

(defn- fold-block
  "Fold > block scalar lines: line breaks between non-empty lines become
   spaces; empty lines become newlines."
  [lines]
  (let [parts (volatile! [])]
    (loop [ls lines
           run []]
      (if-let [l (first ls)]
        (if (str/blank? l)
          (do (when (seq run) (vswap! parts conj (str/join " " run)))
              (vswap! parts conj "\n")
              (recur (rest ls) []))
          (recur (rest ls) (conj run l)))
        (do (when (seq run) (vswap! parts conj (str/join " " run)))
            (str/join "" @parts))))))

(defn- build-block
  "Build the block scalar string from collected lines (each
   {:blank bool :indent n :raw line})."
  [style chomp explicit key-indent collected]
  (let [non-blank (remove :blank collected)
        base (or (some-> explicit (+ key-indent))
                 (when (seq non-blank) (apply min (map :indent non-blank))))
        lines (mapv (fn [{:keys [blank raw]}]
                      (if blank "" (subs raw (min base (count raw)))))
                    collected)
        raw-content (str/join "\n" lines)
        content (if (= style \>) (fold-block lines) raw-content)
        content (case chomp
                  :strip (str/replace content #"\n+$" "")
                  :clip (let [trimmed (str/replace content #"\n+$" "")]
                          (cond
                            (empty? trimmed) ""
                            (str/ends-with? content "\n") (str trimmed "\n")
                            :else content))
                  :keep content)]
    content))

(defn- parse-block-scalar
  "Parse a | or > block scalar. v is the indicator (e.g. |, |-, |2, >+).
   Returns [string remaining-lines]."
  [v ls key-indent]
  (let [style (first v)
        chomp (cond (str/includes? v "-") :strip
                    (str/includes? v "+") :keep
                    :else :clip)
        explicit (when-let [d (re-find #"\d+" v)] (parse-long d))]
    (loop [ls ls
           collected []]
      (if-let [{:keys [indent raw]} (first ls)]
        (let [blank (str/blank? raw)]
          (if (or blank (> indent key-indent))
            (recur (rest ls) (conj collected {:blank blank :indent indent :raw raw}))
            [(build-block style chomp explicit key-indent
                          (if (seq collected)
                            (conj collected {:blank true :indent 0 :raw ""})
                            collected))
             ls]))
        [(build-block style chomp explicit key-indent collected) nil]))))

(defn- list-marker?
  "True when text begins with a block sequence entry marker (- followed by
   whitespace or end of line)."
  [text]
  (boolean (re-find #"^-(?:\s|$)" (str/triml text))))

;; ─── Block parsing ─────────────────────────────────────────────────────────

(declare parse-block parse-list)

(defn- parse-node
  "Parse a value after 'key:' or '- ' (v = trimmed remainder). indent = the
   key's indentation (for nested-block detection). Returns
   [node remaining-lines]."
  [v ls indent]
  (cond
    (re-matches #"[|>][0-9]*[-+]?" v)
    (parse-block-scalar v ls indent)

    (str/blank? v)
    (let [nl (first (drop-while :blank ls))]
      (if (and nl
               (or (> (:indent nl) indent)
                   (and (= (:indent nl) indent)
                        (list-marker? (:text nl)))))
        (parse-block ls)
        [nil ls]))

    :else (parse-scalar-node v ls)))

(defn- parse-map
  "Parse mapping entries at the given indent. Returns [map remaining-lines]."
  [ls block-indent]
  (loop [ls ls
         m (transient {})]
    (if-let [line (first ls)]
      (let [{:keys [indent text blank]} line]
        (cond
          blank (recur (rest ls) m)
          (< indent block-indent) [(persistent! m) ls]
          :else
          (if-let [[k v] (parse-key-line text)]
            (let [[node rem] (if (inline-value? v)
                               (parse-inline v (rest ls))
                               (parse-node v (rest ls) block-indent))]
              (recur rem (assoc! m k node)))
            ;; stray non-entry line at this depth: skip (unsupported construct)
            (recur (rest ls) m))))
      [(persistent! m) nil])))

(defn- parse-list-item
  "Parse one list item from text (content after '- ') and remaining lines.
   Returns [node remaining-lines]."
  [text ls indent]
  (cond
    (list-marker? text)
    ;; nested list item (- - x)
    (parse-list (cons {:indent (+ indent 2) :text text} ls) (+ indent 2))

    (inline-value? text)
    ;; compact mapping item (- name: v): continues as a map at the item
    ;; content indent
    (parse-map (cons {:indent (+ indent 2) :text text} ls) (+ indent 2))

    :else
    ;; scalar, block scalar, or nested block
    (parse-node text ls indent)))

(defn- parse-list
  "Parse list items at the given indent. Returns [vector remaining-lines]."
  [ls block-indent]
  (loop [ls ls
         v (transient [])]
    (if-let [line (first ls)]
      (let [{:keys [indent text blank]} line]
        (cond
          blank (recur (rest ls) v)
          (< indent block-indent) [(persistent! v) ls]
          (list-marker? text)
          (let [trimmed (str/triml text)
                rest-text (trim-value (subs trimmed 1))]
            (if (str/blank? rest-text)
              ;; "-" alone: nested block or nil item
              (let [nl (first (drop-while :blank (rest ls)))]
                (if (and nl (> (:indent nl) block-indent))
                  (let [[node rem] (parse-block (rest ls))]
                    (recur rem (conj! v node)))
                  (recur (rest ls) (conj! v nil))))
              (let [[node rem] (parse-list-item rest-text (rest ls) block-indent)]
                (recur rem (conj! v node)))))
          :else [(persistent! v) ls]))
      [(persistent! v) nil])))

(defn- parse-block
  "Parse a YAML block (map or list) starting at the first non-blank line,
   skipping leading document markers (---). Returns [node remaining-lines]."
  [ls]
  (let [ls (drop-while #(or (:blank %) (= "---" (:text %))) ls)]
    (if-let [nl (first ls)]
      (if (list-marker? (:text nl))
        (parse-list ls (:indent nl))
        (parse-map ls (:indent nl)))
      [nil nil])))

;; ─── Entry points ──────────────────────────────────────────────────────────

(defn parse
  "Parse a YAML string into Clojure data: a map with string keys for a
   mapping, a vector for a list, or the top-level scalar. Returns nil for
   empty/blank input."
  [s]
  (when (and s (not (str/blank? s)))
    (first (parse-block (preprocess s)))))

;; ─── Frontmatter extraction ────────────────────────────────────────────────

(defn parse-frontmatter
  "Parse YAML frontmatter (--- delimited) from markdown content.
   Returns {:frontmatter map :body string}. Content without frontmatter yields
   an empty frontmatter map and the full content as body (pi: extractFrontmatter)."
  [content]
  (let [normalized (str/replace content #"\r\n|\r" "\n")]
    (if-not (str/starts-with? normalized "---")
      {:frontmatter {} :body normalized}
      (let [end-idx (str/index-of normalized "\n---" 3)]
        (if (nil? end-idx)
          {:frontmatter {} :body normalized}
          ;; max clamps for empty frontmatter (---\n---): pi's slice returns ""
          {:frontmatter (or (parse (subs normalized 4 (max 4 end-idx))) {})
           :body (str/trim (subs normalized (+ end-idx 4)))})))))