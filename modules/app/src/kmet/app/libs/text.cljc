(ns kmet.app.libs.text
  "Small text helpers shared by the app, the TUI and extensions."
  (:require [clojure.string :as str]))

(defn first-nonblank-line
  "The first non-blank line of S, or nil when S has none. Multi-line script
   arguments may open with a newline; a caller that wants the first real line
   must not settle for the empty one."
  [s]
  (when (string? s)
    (first (remove str/blank? (str/split-lines s)))))

(defn title-line
  "The first non-blank line of S shortened to MAX characters (80 by default)
   with a trailing ellipsis, or nil when S has no non-blank line. The shared
   quiet-title body for tools whose argument is a multi-line script."
  ([s] (title-line s 80))
  ([s max-chars]
   (when-let [line (first-nonblank-line s)]
     (if (> (count line) max-chars)
       (str (subs line 0 max-chars) "…")
       line))))

(defn truncate-at-word
  "Truncate S to LENGTH chars at a word boundary with a trailing ellipsis;
   nil and empty become \"\"."
  [s length]
  (let [s (or s "")]
    (if (<= (count s) length)
      s
      (let [cut (subs s 0 length)
            space (str/last-index-of cut " ")]
        (str (if space (subs cut 0 space) cut) "…")))))

(defn splits-surrogate-pair?
  "True when cutting S before index CUT would split a surrogate pair: the
   character before CUT is a high surrogate. Only bb/JVM strings are UTF-16;
   a Jolt string holds code points, so a cut between them never splits a
   pair."
  [s cut]
  (and (pos? cut)
       (<= 0xD800 (int (nth s (dec cut))) 0xDBFF)))

(defn trim-leading-blank-lines
  "S without its leading blank lines (lines that are empty or hold only
   spaces, tabs or carriage returns). The first non-blank line keeps its own
   indentation; a non-string S passes through."
  [s]
  (if (string? s)
    (str/replace s #"\A(?:[ \t\r]*\n)+" "")
    s))

(defn edit-distance
  "How many single-character edits turn A into B. An insertion, deletion,
   substitution, or a swap of two neighbours each count one, so `porfile` is
   one edit from `profile`."
  [a b]
  (let [a (vec a)
        b (vec b)
        n (count a)
        m (count b)]
    (loop [i 1
           prev-prev nil
           prev (vec (range (inc m)))]
      (if (> i n)
        (nth prev m)
        (let [row (loop [j 1
                         cur [(inc i)]]
                    (if (> j m)
                      cur
                      (let [cost (if (= (nth a (dec i)) (nth b (dec j))) 0 1)
                            value (min (inc (nth prev j))
                                       (inc (nth cur (dec j)))
                                       (+ (nth prev (dec j)) cost))
                            value (if (and (> i 1) (> j 1)
                                           (= (nth a (dec i)) (nth b (- j 2)))
                                           (= (nth a (- i 2)) (nth b (dec j))))
                                    (min value (inc (nth prev-prev (- j 2))))
                                    value)]
                        (recur (inc j) (conj cur value)))))]
          (recur (inc i) prev row))))))

(defn nearest-words
  "The CANDIDATES a mistyped WORD most likely meant, in candidate order, at
   most LIMIT. A candidate qualifies when its edit distance is within
   MAX-DISTANCE (default one third of WORD's length, at least one); ties keep
   candidate order. With no close candidate, the single longer CANDIDATE that
   WORD prefixes is returned. Returns [] when nothing is close enough.

   Case-sensitive: callers that want a case-insensitive surface lowercase
   their input and candidates before calling."
  ([word candidates]
   (nearest-words word candidates nil))
  ([word candidates {:keys [limit max-distance] :or {limit 3}}]
   (if (and (string? word) (pos? (count word)))
     (let [candidates (vec (distinct (filter string? candidates)))
           allowed (if (some? max-distance)
                     max-distance
                     (max 1 (quot (count word) 3)))
           scored (->> candidates
                       (keep (fn [candidate]
                               (let [distance (edit-distance word candidate)]
                                 (when (<= distance allowed)
                                   [distance candidate]))))
                       vec)]
       (if (seq scored)
         (let [best (apply min (map first scored))]
           (->> scored
                (filter (fn [[distance _]] (= best distance)))
                (take limit)
                (mapv second)))
         (let [begun (filterv (fn [candidate]
                                (and (>= (count word) 2)
                                     (> (count candidate) (count word))
                                     (str/starts-with? candidate word)))
                              candidates)]
           (if (= 1 (count begun)) begun []))))
     [])))

;; ─── Percent decoding ────────────────────────────────────────────────────
(defn- hex-digit
  "The value of the hex digit C, or nil when C is not one."
  [c]
  (cond
    (<= (int \0) (int c) (int \9)) (- (int c) (int \0))
    (<= (int \a) (int c) (int \f)) (+ 10 (- (int c) (int \a)))
    (<= (int \A) (int c) (int \F)) (+ 10 (- (int c) (int \A)))
    :else nil))

(defn- percent-tokens
  "S as characters and decoded byte values: a %HH escape becomes its
   byte; nil when an escape is malformed."
  [s]
  (let [n (count s)]
    (loop [i 0, acc []]
      (if (>= i n)
        acc
        (let [c (nth s i)]
          (if (= c \%)
            (let [hi (when (< (+ i 2) n) (hex-digit (nth s (inc i))))
                  lo (when hi (hex-digit (nth s (+ i 2))))]
              (if (and hi lo)
                (recur (+ i 3) (conj acc (+ (* 16 hi) lo)))
                nil))
            (recur (inc i) (conj acc c))))))))

(defn- code-point-chars
  "CP as characters: one for the BMP, a surrogate pair on a UTF-16 host
   and the code point itself on Jolt."
  [cp]
  #?(:jolt [(char cp)]
     :default (if (< cp 0x10000)
                [(char cp)]
                [(char (bit-or 0xD800 (bit-shift-right (- cp 0x10000) 10)))
                 (char (bit-or 0xDC00 (bit-and (- cp 0x10000) 0x3FF)))])))

(defn- continuation-byte?
  [tokens i]
  (and (< i (count tokens))
       (not (char? (nth tokens i)))
       (<= 0x80 (nth tokens i) 0xBF)))

(defn- utf8-length
  "The byte length of the UTF-8 sequence led by B, or nil when B cannot lead
   one."
  [b]
  (cond
    (<= 0 b 0x7F) 1
    (<= 0xC2 b 0xDF) 2
    (<= 0xE0 b 0xEF) 3
    (<= 0xF0 b 0xF4) 4))

(defn- valid-code-point?
  "True when an N-byte sequence's CP is neither overlong, a surrogate, nor
   beyond Unicode."
  [n cp]
  (case n
    1 true
    2 true
    3 (and (>= cp 0x800) (not (<= 0xD800 cp 0xDFFF)))
    4 (<= 0x10000 cp 0x10FFFF)))

(defn- decode-token
  "The characters the UTF-8 sequence at I decodes to and the next index,
   or nil for an invalid sequence."
  [tokens i]
  (let [b (nth tokens i)
        n (utf8-length b)]
    (when (and n (every? #(continuation-byte? tokens (+ i %)) (range 1 n)))
      (let [cp (reduce (fn [cp j]
                         (bit-or (bit-shift-left cp 6)
                                 (bit-and (nth tokens (+ i j)) 0x3F)))
                       (bit-and b (case n 1 0x7F, 2 0x1F, 3 0x0F, 4 0x07))
                       (range 1 n))]
        (when (valid-code-point? n cp)
          [(code-point-chars cp) (+ i n)])))))

(defn percent-decode
  "Decode the %HH escapes in S as UTF-8. Returns nil when an escape is
   malformed or the decoded bytes are not valid UTF-8, so a caller reading
   an untrusted URI can treat the whole value as unknown instead of
   failing (JSON Pointer segments use this)."
  [s]
  (when (string? s)
    (if-not (str/includes? s "%")
      s
      (when-let [tokens (percent-tokens s)]
        (loop [i 0, out []]
          (if (>= i (count tokens))
            (apply str out)
            (if (char? (nth tokens i))
              (recur (inc i) (conj out (nth tokens i)))
              (when-let [[chars next-i] (decode-token tokens i)]
                (recur next-i (into out chars))))))))))

;; ─── ANSI stripping ───────────────────────────────────────────────────────

(def ANSI-CODE-RE
  "ANSI CSI (ESC [ … final byte) and OSC (ESC ] … BEL/ST/0x9C) sequences."
  #"\u001b\[[0-9;]*[a-zA-Z]|\u001b\][^\u0007\u001b\u009c]*(?:\u001b\\|\u0007|\u009c)")

(defn strip-ansi-codes
  "Strip ANSI CSI/OSC sequences from S. This portable helper uses the regex
   form, matching the terminal layer's default implementation; front ends
   with a host-optimal scanner may still use kmet.tui.utils for width work."
  [s]
  (str/replace s ANSI-CODE-RE ""))
