(ns kmet.host.edn-store
  "EDN settings and credential store primitives: pretty-printing, deep merge,
   path expansion, text-surgery persistence, and lenient read/write/update
   under a file lock. File locking and durable writes live in kmet.host.fs."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [babashka.fs :as fs]
            [kmet.host.fs :as durable]))

;; ─── Path expansion ────────────────────────────────────────────────────────

(defn expand-path
  "Expand a ~ prefix to user.home. Absolute and relative paths pass through."
  [path]
  (let [s (str path)]
    (if (str/starts-with? s "~")
      (str (System/getProperty "user.home") (subs s 1))
      s)))

;; ─── Deep merge ────────────────────────────────────────────────────────────

(defn deep-merge
  "Recursively merge maps: nested maps merge key-by-key, non-map values from
   later maps win. Vectors/lists are replaced, not merged (pi: 'Nested
   objects are merged' — only objects merge)."
  [& maps]
  (reduce (fn [acc m]
            (if (map? m)
              (merge-with (fn [a b] (if (and (map? a) (map? b)) (deep-merge a b) b)) acc m)
              acc))
          {} maps))

;; ─── Pretty EDN ────────────────────────────────────────────────────────────

(defn pretty-edn
  "Format a map as EDN with each top-level entry on its own line and
   the closing brace on its own line (pi: JSON.stringify(settings, null, 2))."
  [m]
  (str "{" (str/join "\n " (for [[k v] m] (str (pr-str k) " " (pr-str v)))) "\n}\n"))

;; ─── Lenient parsing ───────────────────────────────────────────────────────

(defn safe-parse-edn-map
  "Parse text as an EDN map, nil when malformed or not a map."
  [text]
  (when-let [parsed (try (edn/read-string text) (catch Exception _ nil))]
    (when (map? parsed) parsed)))

;; ─── Text-surgery persistence ──────────────────────────────────────────────

(defn- setting-line
  "EDN text for one pretty entry, e.g. \" :thinking-mode :hidden\"."
  [key value]
  (str " " (pr-str key) " " (pr-str value)))

(defn- top-level-key-line?
  "True when LINE is a top-level KEY entry of an EDN map (key at
   line start, possibly indented)."
  [key line]
  (boolean (re-matches (re-pattern (str "^\\s*" (java.util.regex.Pattern/quote (pr-str key)) "\\s+.*"))
                       line)))

(defn update-setting-text
  "Return EDN text with the top-level KEY entry set to VALUE, preserving
   unrelated lines (hand-written comments): the key's line is replaced when
   present, otherwise a new line is inserted with the closing brace on its own
   line (canonical pretty format), so later updates stay in-place."
  [text key value]
  (let [line (setting-line key value)
        lines (str/split-lines text)
        idx (first (keep-indexed (fn [i l] (when (top-level-key-line? key l) i)) lines))
        trailing-nl? (str/ends-with? text "\n")]
    (if idx
      (str (str/join "\n" (assoc (vec lines) idx line))
           (when trailing-nl? "\n"))
      (when-let [i (str/last-index-of text "}")]
        (if (= \newline (get text (dec i)))
          (str (subs text 0 (dec i)) "\n" line "\n}" (subs text (inc i)))
          (str (subs text 0 i) "\n" line "\n}" (subs text (inc i))))))))

(defn- ensure-parent!
  [path]
  (when-let [parent (fs/parent path)]
    (fs/create-dirs parent)))

(defn save-edn-setting!
  "Persist a single top-level setting to FILE-PATH. PATH is a key path
   (e.g. [:thinking-mode]); only that leaf is merged, so unrelated
   keys survive. Hand-written comments are preserved via line surgery; the
   file is rewritten in a canonical pretty format when surgery is unsafe
   (malformed or one-line files, nested paths). File is locked during write.
   OPTS: :prepare (fn [tmp]) runs after the temp write and before the rename."
  ([file-path path value] (save-edn-setting! file-path path value nil))
  ([file-path path value {:keys [prepare]}]
   (let [path (if (vector? path) path [path])]
     (ensure-parent! file-path)
     (durable/with-file-lock (str file-path ".lock")
       (fn []
         (if-not (fs/exists? file-path)
           (durable/publish! file-path (pretty-edn (assoc-in {} path value))
                             {:prepare prepare})
           (let [text (slurp file-path)
                 base (or (safe-parse-edn-map text) {})
                 edited (when (= 1 (count path))
                          (update-setting-text text (peek path) value))
                 edited-ok? (and edited
                                 (let [parsed (safe-parse-edn-map edited)]
                                   (and parsed
                                        (= parsed (assoc-in base path value)))))]
             (if edited-ok?
               (durable/publish! file-path edited {:prepare prepare})
               (durable/publish! file-path
                                 (pretty-edn (assoc-in base path value))
                                 {:prepare prepare})))))))))

(defn- dissoc-in
  "Remove PATH's leaf from M, pruning maps left empty by the removal."
  [m [k & ks]]
  (if ks
    (let [child (get m k)]
      (if (map? child)
        (let [child' (dissoc-in child ks)]
          (if (empty? child')
            (dissoc m k)
            (assoc m k child')))
        m))
    (dissoc m k)))

(defn remove-edn-setting!
  "Remove PATH's leaf from FILE-PATH, pruning maps left empty by the removal;
   a missing file or path is a no-op. Unrelated keys survive, but a nested
   path rewrites the file in canonical pretty format (the same fallback
   `save-edn-setting!` uses for nested paths). File is locked during write.
   OPTS: :prepare (fn [tmp]) runs after the temp write and before the rename."
  ([file-path path] (remove-edn-setting! file-path path nil))
  ([file-path path {:keys [prepare]}]
   (let [path (if (vector? path) path [path])]
     (when (fs/exists? file-path)
       (durable/with-file-lock (str file-path ".lock")
         (fn []
           (let [base (or (safe-parse-edn-map (slurp file-path)) {})
                 updated (dissoc-in base path)]
             (when (not= base updated)
               (durable/publish! file-path (pretty-edn updated)
                                 {:prepare prepare})))))))))

;; ─── EDN map store (read/write/update under lock) ─────────────────────────

(defn read-edn-map
  "Parse an EDN file as a map; nil when missing, malformed, or not a map.
   Options:
     :validate  keep only entries whose value passes it
     :on-error  (fn [path ex]) called on parse/shape failure; the callback
                may throw to make the failure fatal
     :edn-opts  options passed to clojure.edn/read-string (e.g. :default)
   A nil/omitted OPTS is the same as {}."
  ([path] (read-edn-map path nil))
  ([path opts]
   (let [{:keys [validate on-error edn-opts]} opts]
     (when (fs/exists? path)
       (let [parsed (try {:value (edn/read-string (or edn-opts {}) (slurp path))}
                         (catch Exception e {:error e}))]
         (if-let [e (:error parsed)]
           (do (when on-error (on-error path e)) nil)
           (let [value (:value parsed)]
             (cond
               (not (map? value))
               (do (when on-error
                     (on-error path (ex-info "root value must be a map"
                                             {:type ::not-a-map :path path})))
                   nil)

               validate (into {} (filter (fn [[_ v]] (validate v))) value)
               :else value))))))))

(defn update-edn-map!
  "Read-modify-write: apply F to the current map on disk, persist the result
   under the file lock, return the new map. The read and write are both
   inside the lock so concurrent callers can't lose each other's updates.
   OPTS are read-edn-map options plus:
     :prepare  (fn [tmp]) for the atomic publish
     :write-if (fn [old new]) write only when it returns truthy"
  ([path f] (update-edn-map! path f nil))
  ([path f opts]
   (let [{:keys [prepare write-if]} opts]
     (ensure-parent! path)
     (durable/with-file-lock (str path ".lock")
       (fn []
         (let [current (or (read-edn-map path opts) {})
               updated (f current)]
           (when (or (nil? write-if) (write-if current updated))
             (durable/publish! path (pretty-edn updated) {:prepare prepare}))
           updated))))))
