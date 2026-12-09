(ns kmet.test-service-keys
  "The service-catalog guard: every literal service key a plugin declares
   (`:inject`, `:provide`) or a call reads (`srce/get`, `srce/provide!`) in
   `modules/app/src` must appear in `docs/architecture.md` § Service catalog.
   Dynamic keys (`(srce/get scope service)`) are out of scope by design."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.tools.reader :as reader]
            [clojure.tools.reader.reader-types :as rt]))

(def ^:private document "docs/architecture.md")
(def ^:private catalog-heading "## Service catalog")
(def ^:private source-root "modules/app/src")

(defn- catalog-keys
  "The service keywords the catalog's first column names."
  []
  (let [lines (str/split-lines (slurp document))
        section (drop-while #(not= catalog-heading %) lines)
        rows (take-while #(not (str/starts-with? % "## ")) (rest section))]
    (->> rows
         (filter #(str/starts-with? % "|"))
         (mapcat (fn [row]
                   (->> (re-seq #"`(:[^`]+)`" (second (str/split row #"\|" 3)))
                        (map (comp keyword #(subs % 1) second)))))
         set)))

(defn- declared-keys
  "The service keys an :inject or :provide value names. A map's keys are the
   services and its values the srce modifiers (:optional or nil)."
  [value]
  (cond
    (map? value) (keys value)
    (coll? value) (filter keyword? value)
    (keyword? value) [value]
    :else []))

(defn- read-forms
  "Every form in PATH read with FEATURES; reader conditionals that match
   no feature are skipped."
  [path features]
  (let [rdr (rt/indexing-push-back-reader (slurp path))]
    (loop [forms []]
      (let [form (reader/read {:eof ::eof
                               :read-cond :allow
                               :features features}
                              rdr)]
        (if (= ::eof form)
          forms
          (recur (conj forms form)))))))

(defn- sites
  "The literal service-key sites in FORM, at PATH and LINE."
  [form path line]
  (cond
    (map? form)
    (let [line (or (:line (meta form)) line)
          here (for [k (declared-keys (:inject form))]
                 {:file path :line line :kind :inject :key k})
          here (concat here
                       (for [k (declared-keys (:provide form))]
                         {:file path :line line :kind :provide :key k}))]
      (concat here (mapcat #(sites (val %) path line) form)))

    (list? form)
    (let [line (or (:line (meta form)) line)
          key (nth form 2 nil)
          call (when (and (contains? #{'srce/get 'srce/provide!} (first form))
                          (keyword? key))
                 [{:file path
                   :line line
                   :kind (if (= 'srce/get (first form)) :get :provide)
                   :key key}])]
      (concat call (mapcat #(sites % path line) form)))

    (coll? form)
    (mapcat #(sites % path line) form)

    :else nil))

(defn- source-files
  []
  (->> (concat (fs/glob source-root "**/*.clj")
               (fs/glob source-root "**/*.cljc"))
       (map str)
       sort))

(defn- all-sites
  []
  (->> (source-files)
       (mapcat (fn [path]
                 (mapcat #(sites % path 1)
                         (concat (read-forms path #{:bb})
                                 (read-forms path #{:jolt})))))
       distinct))

(deftest test-literal-service-keys-are-in-the-catalog
  (let [catalog (catalog-keys)
        offenders (->> (all-sites)
                       (remove #(contains? catalog (:key %)))
                       (sort-by (juxt :file :line (comp str :kind) (comp str :key))))]
    (is (seq catalog) "the architecture service catalog parses")
    (is (empty? offenders)
        (str "undocumented service keys (add a row to "
             document " § Service catalog):\n"
             (str/join "\n"
                       (map (fn [{:keys [file line kind key]}]
                              (str file ":" line " " (name kind) " " key))
                            offenders))))))