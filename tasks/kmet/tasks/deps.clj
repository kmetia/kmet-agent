(ns kmet.tasks.deps
  "The `check-deps` task: run the pinned sibling checkouts' own test suites.

   `check-pins` proves every checkout is the revision deps.edn pins. This task
   then runs each checkout's `bb test` from its own root, so a dependency's
   gate is never re-implemented here. The checkouts are the pin table
   `kmet.tasks.build/pinned-checkouts` returns; name arguments select one or
   more libs by full name or short name (`kmet/loader` or `loader`)."
  (:require [babashka.process :as p]
            [clojure.string :as str]
            [kmet.tasks.build :as build]))

(defn- select-pins
  "PINS selected by NAMES (a full lib name or its short name); every pin
   when NAMES is empty. An unknown name fails before any suite runs."
  [pins names]
  (if (empty? names)
    pins
    (let [by-name (into {}
                        (mapcat (fn [{:keys [lib] :as pin}]
                                  [[(str lib) pin] [(name lib) pin]])
                                pins))
          available (str/join ", " (map (comp str :lib) pins))]
      (mapv (fn [n]
              (or (by-name n)
                  (throw (ex-info
                          (str "unknown dependency: " n
                               " (available: " available ")")
                          {:type ::unknown-dependency
                           :name n
                           :available (mapv :lib pins)}))))
            (distinct names)))))

(defn- run-suite!
  "Run one checkout's `bb test`; returns {:lib :root :exit}."
  [{:keys [lib root]}]
  (println (str "\n== " lib " (" root ")"))
  (let [{:keys [exit]} (p/shell {:dir root :continue true} "bb" "test")]
    (when-not (zero? exit)
      (println (str "FAIL " lib " (exit " exit ")")))
    {:lib lib :root root :exit exit}))

(defn check-deps!
  "Run every selected checkout's `bb test`, then fail with all non-zero exits.
   ARGS may name libs; an empty ARGS runs every pinned checkout."
  [args]
  (let [pins (select-pins (build/pinned-checkouts) args)]
    (build/check-dependency-pins! false)
    (let [results (mapv run-suite! pins)
          failures (filterv (comp pos? :exit) results)]
      (if (seq failures)
        (let [failed (mapv (comp str :lib) failures)]
          (println (format "\n%d of %d dependency suites failed: %s"
                           (count failures) (count results)
                           (str/join ", " failed)))
          (throw (ex-info (str "dependency test failures: " (str/join ", " failed))
                          {:type ::dependency-tests-failed
                           :failures failures})))
        (println (format "\nAll %d dependency suites passed." (count results)))))))
