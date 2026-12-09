(ns kmet.tasks.metrics
  "The `jolt metrics` task: run jolt-metrics over a tree.

   `jolt metrics [dir] [out] [options]`; dir defaults to `.` and the rest is
   jolt-metrics' own CLI, so `jolt metrics --help` prints its options. The
   library is a Jolt program: deps.edn's `:tasks` entry carries it as
   `:extra-deps`, and babashka does not expose the task."
  (:require [clojure.string :as str]))

(defn -main
  "Run jolt-metrics' CLI with the directory defaulted to `.`."
  [& args]
  (let [tool (or (requiring-resolve 'metrics.cli/-main)
                 (throw (ex-info "jolt-metrics is not on the task classpath"
                                 {:task 'metrics})))
        args (if (or (empty? args) (str/starts-with? (first args) "-"))
               (cons "." args)
               args)]
    (apply tool args)))
