(ns kmet.app.libs.schema
  "Local JSON Schema references in tool declarations and search text (pi:
   resolveSchemaRef, schemaText, and the followRef path of declarations.ts).

   Tool schemas commonly factor shared or recursive types into `$defs` and
   point at them with a local `$ref`. Discovery has to read through those
   references: the search ranker otherwise misses the words inside them, and a
   script reading a declaration would have to chase pointers itself. Only
   local references (`#`, `#/…`) resolve; a remote reference, a missing target,
   or a malformed percent escape names nothing, and a recursive definition is
   read once instead of looping."
  (:require [clojure.string :as str]
            [kmet.app.libs.text :as text]))

(defn- schema-entry
  "K's [key value] entry in schema map NODE, accepting keyword and string
   keys, or nil when NODE is not a map or K is absent."
  [node k]
  (when (map? node)
    (or (find node k) (find node (name k)))))

(defn- schema-value
  "K's value in the schema NODE, accepting keyword and string keys: MCP
   schemas are keywordized, hand-written ones often are not."
  [node k]
  (some-> (schema-entry node k) val))

(defn- ref-of
  "The string `$ref` NODE holds, or nil."
  [node]
  (let [ref (schema-value node :$ref)]
    (when (string? ref) ref)))

(defn- local-ref?
  "True when REF names a schema inside its own document (`#` or `#/…`)."
  [ref]
  (and (string? ref)
       (or (= ref "#") (str/starts-with? ref "#/"))))

(defn resolve-ref
  "The subschema local REF (`#` or `#/…`) names in ROOT, or nil. Pointer
   segments are URI-decoded and JSON-Pointer unescaped (`~1` is `/`, `~0` is
   `~`); a remote reference, a malformed escape, or a missing target is
   unknown (pi: resolveSchemaRef)."
  [ref root]
  (when (local-ref? ref)
    (loop [node root
           segments (if (= ref "#")
                      []
                      (remove empty? (str/split (subs ref 2) #"/")))]
      (if-let [segment (first segments)]
        (when-let [decoded (text/percent-decode segment)]
          (when (map? node)
            (let [key (-> decoded (str/replace "~1" "/") (str/replace "~0" "~"))]
              (when-let [[_ value] (or (find node key) (find node (keyword key)))]
                (recur value (rest segments))))))
        node))))

(defn schema-text
  "The descriptions and property names of SCHEMA, recursively, following local
   `$ref`s — the words a model searches with. A definition reached through a
   reference is read once; an unreferenced `$defs` entry is not read at all
   (pi: schemaText)."
  [schema]
  (let [seen (volatile! #{schema})
        parts (volatile! [])]
    (letfn [(follow! [node]
              (when-let [target (some-> (ref-of node) (resolve-ref schema))]
                (when (and (map? target) (not (contains? @seen target)))
                  (vswap! seen conj target)
                  (walk target))))
            (properties! [node]
              (let [properties (schema-value node :properties)]
                (when (map? properties)
                  (doseq [[name property] properties]
                    (vswap! parts conj (str name))
                    (walk property)))))
            (walk [node]
              (when (map? node)
                (follow! node)
                (let [description (schema-value node :description)]
                  (when (string? description) (vswap! parts conj description)))
                (properties! node)
                (walk (schema-value node :items))
                (doseq [k [:anyOf :oneOf :allOf]
                        :let [variants (schema-value node k)]
                        :when (sequential? variants)
                        variant variants]
                  (walk variant))))]
      (walk schema)
      @parts)))

(def ^:private max-ref-expansions
  "Local reference expansions per declaration, so shared definitions cannot
   blow up the output (pi: MAX_REF_EXPANSIONS)."
  32)

(def ^:private literal-keys
  "Keys whose values are instance data or a definitions table, not schemas to
   expand in place: a `$ref` string inside them is data, not a pointer."
  #{"default" "examples" "enum" "const" "$defs" "definitions"})

(defn- key-name
  [k]
  (if (keyword? k) (name k) (str k)))

(defn- ref-pair?
  "True when key K holds the string reference V."
  [k v]
  (and (= "$ref" (key-name k)) (string? v)))

(defn- merge-ref-siblings
  "Merge expanded TARGET with SIBLINGS so a sibling wins even when the target
   and sibling spell the same key as keyword and string."
  [target siblings]
  (if (empty? siblings)
    target
    (let [names (set (map key-name (keys siblings)))]
      (merge (into {} (remove (fn [[k _]] (contains? names (key-name k))) target))
             siblings))))

(defn- expand*
  [node root resolving budget]
  (cond
    (vector? node)
    (mapv #(expand* % root resolving budget) node)

    (not (map? node)) node

    :else
    (let [siblings (reduce-kv (fn [m k v]
                                (cond
                                  (ref-pair? k v) m
                                  (contains? literal-keys (key-name k)) (assoc m k v)
                                  :else (assoc m k (expand* v root resolving budget))))
                              {} node)
          ref (ref-of node)
          target (when (and ref (not (contains? resolving ref)) (pos? @budget))
                   (resolve-ref ref root))]
      (if (map? target)
        (do (vswap! budget dec)
            (merge-ref-siblings (expand* target root (conj resolving ref) budget) siblings))
        (cond-> siblings
          ref (assoc (if (contains? node :$ref) :$ref "$ref") ref))))))

(defn- contains-local-ref?
  [node]
  (cond
    (map? node) (or (some-> (ref-of node) local-ref?)
                    (some contains-local-ref? (vals node)))
    (vector? node) (some contains-local-ref? node)
    :else false))

(defn expand-local-refs
  "SCHEMA with its local `$ref`s followed, for a model-facing declaration: the
   referenced subschema replaces the reference and the reference's siblings
   stay. A cycle, a remote reference, or the expansion budget leaves the
   reference in place; `$defs`/`definitions` are dropped only when nothing
   still points into them. Returns SCHEMA unchanged for a non-map."
  [schema]
  (if-not (map? schema)
    schema
    (let [budget (volatile! max-ref-expansions)
          expanded (expand* schema schema #{} budget)]
      (if (contains-local-ref? expanded)
        expanded
        (dissoc expanded :$defs "$defs" :definitions "definitions")))))

(defn- schema-type
  [spec]
  (let [t (schema-value spec :type)]
    (cond
      (string? t) t
      (keyword? t) (name t)
      (sequential? t) (str/join "|" (map #(if (keyword? %) (name %) (str %)) t))
      :else "any")))

(defn param-lines
  "One line per top-level property of JSON-Schema SCHEMA, sorted by name:
   `name (type, required|optional[, default: x][, enum: [...]]) — description`.
   Local `$ref`s are followed before reading properties. OPTS: `:truncate` —
   maximum description chars at a word boundary; `:enum?` — include `:enum`
   values (default true). Returns a vector of lines; empty when SCHEMA declares
   no properties."
  ([schema] (param-lines schema nil))
  ([schema {:keys [truncate enum?] :or {enum? true}}]
   (let [schema (if (map? schema) (expand-local-refs schema) {})
         properties (schema-value schema :properties)
         properties (if (map? properties) properties {})
         required (schema-value schema :required)
         required (set (map #(if (keyword? %) (name %) (str %))
                            (if (sequential? required) required [])))]
     (mapv (fn [[pname spec]]
             (let [spec (if (map? spec) spec {})
                   pname-str (if (keyword? pname) (name pname) (str pname))
                   default-entry (schema-entry spec :default)
                   enum (schema-value spec :enum)
                   parts (remove nil?
                                 [(schema-type spec)
                                  (if (contains? required pname-str) "required" "optional")
                                  (when default-entry
                                    (str "default: " (pr-str (val default-entry))))
                                  (when (and enum? (seq enum))
                                    (str "enum: " (pr-str enum)))])
                   description (str/trim (str (or (schema-value spec :description) "")))
                   description (cond-> description
                                 truncate (text/truncate-at-word truncate))]
               (str pname-str " (" (str/join ", " parts) ")"
                    (when (seq description) (str " — " description)))))
           (sort-by (comp str key) properties)))))