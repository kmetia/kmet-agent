(ns kmet.test-file-budget
  "Guard: a source file does not become a god file.

   The budget is 1,500 source lines and 150 top-level defns per file, over
   the product source roots (modules, bundled extensions and every sibling
   dependency checkout under ../). Current offenders are grandfathered with
   per-file ceilings: they may shrink but not grow, and an entry must
   disappear once the file is within the general budget. The ceilings are a
   ratchet, not an exemption."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [edamame.core :as e]
            [kmet.tasks.modules :as modules]))

(def ^:private max-loc 1500)
(def ^:private max-defns 150)

(defn- dependency-src-roots
  "Every sibling dependency checkout's source tree under ../."
  []
  (->> (fs/list-dir "..")
       (filter #(and (fs/directory? (fs/path % "src"))
                     (or (fs/exists? (fs/path % "deps.edn"))
                         (fs/exists? (fs/path % "bb.edn")))))
       (map #(str (fs/path % "src")))
       sort))

(defn- slash
  "PATH with the platform separator normalized to /."
  [path]
  (str/replace (str path) (str (char 92)) "/"))

(defn- source-roots
  "Every product source root the budget covers."
  []
  (concat (modules/module-src-paths)
          (modules/extension-src-paths)
          (dependency-src-roots)))

(defn- source-files
  "Every Clojure source file under the product roots, normalized and sorted."
  []
  (->> (source-roots)
       (filter fs/directory?)
       (mapcat #(fs/glob % "**/*.{clj,cljc}"))
       (filter fs/regular-file?)
       (map slash)
       sort))

(defn- defn-form?
  "True for a top-level function or macro definition."
  [form]
  (and (seq? form)
       (contains? '#{defn defn- defmacro defmethod} (first form))))

(def ^:private reader-views
  "Both reader branches a #? source can define behavior in."
  [#{:bb :clj} #{:jolt :clj}])

(defn- defn-count
  "SOURCE's largest top-level defn count across reader views, so a #?
   branch cannot hide definitions from the budget."
  [source]
  (->> reader-views
       (map #(count (filter defn-form?
                            (e/parse-string-all
                             source
                             {:all true
                              :read-cond :allow
                              :features %
                              :auto-resolve (constantly 'kmet.file-budget)}))))
       (apply max)))

(defn- measure
  "FILE's source line and top-level defn counts."
  [file]
  (let [source (slurp file)]
    {:loc (count (str/split-lines source))
     :defns (defn-count source)}))

(defn- over-general?
  "True when MEASURE is over either general limit."
  [{:keys [loc defns]}]
  (or (> loc max-loc) (> defns max-defns)))

(def ^:private grandfathered
  "Current offenders and their per-file ceilings. Shrink, do not raise;
   re-snapshot the ceilings when a dependency pin changes."
  {"modules/app/src/kmet/app/eval.clj" {:loc 2740 :defns 179}
   "../ai/src/kmet/ai/model_gen.clj" {:loc 3079 :defns 117}
   "../tui/src/kmet/tui/core.clj" {:loc 2502 :defns 113}
   "../tk/src/kmet/tk/dsl.clj" {:loc 1832 :defns 119}
   "modules/app/src/kmet/app/tools/script.cljc" {:loc 2335 :defns 127}
   "modules/app/src/kmet/app/extensions/core.cljc" {:loc 2035 :defns 148}
   "modules/app/src/kmet/app/compaction/vcc.clj" {:loc 1882 :defns 108}
   "../tui/src/kmet/tui/components/editor.clj" {:loc 1804 :defns 94}
   "modules/app/src/kmet/app/extensions/context.cljc" {:loc 1658 :defns 64}
   "modules/app/src/kmet/app/loop/state.clj" {:loc 1648 :defns 95}
   "modules/app/src/kmet/app/libs/clj_edit.clj" {:loc 1597 :defns 108}})

(defn- limit-for
  "FILE's budget: its grandfather ceiling, or the general limits."
  [file]
  (get grandfathered file {:loc max-loc :defns max-defns}))

(defn- over-limit
  "A description when FILE is over its limit, else nil."
  [file]
  (let [{:keys [loc defns]} (measure file)
        limit (limit-for file)]
    (when (or (> loc (:loc limit)) (> defns (:defns limit)))
      (format "%s: %d lines / %d defns (limit %d / %d)"
              file loc defns (:loc limit) (:defns limit)))))

(deftest source-files-stay-within-budget
  (let [files (source-files)
        violations (keep over-limit files)]
    (is (seq files) "the guard found no source files")
    (is (some #(str/starts-with? % "modules/app/src/") files)
        "the app source tree was not scanned")
    (is (seq (dependency-src-roots)) "no dependency checkouts were scanned")
    (is (empty? violations)
        (str "source files over budget:\n  " (str/join "\n  " violations)))))

(deftest grandfather-list-shrinks
  (let [stale (->> (keys grandfathered)
                   (remove #(and (fs/exists? %)
                                 (over-general? (measure %))))
                   sort)]
    (is (empty? stale)
        (str "remove from grandfathered (missing or within budget): "
             (str/join ", " stale)))))
