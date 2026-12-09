(ns checkout-siblings
  "Check out the pinned sibling projects bb.edn and the :dev alias use.

   The git coordinates are read from deps.edn, so CI cannot drift from the
   pins. Run with an empty bb config so a missing sibling cannot break the
   classpath before the checkouts exist:

     bb --config scripts/ci/bb.edn scripts/ci/checkout_siblings.clj [--check]"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(defn- coord-entries [deps]
  (concat (seq (:deps deps))
          (for [[_ alias] (:aliases deps)
                m [(:extra-deps alias) (:override-deps alias)]
                entry m]
            entry)))

(defn- git-coords [deps]
  (->> (coord-entries deps)
       (keep (fn [[lib coord]]
               (let [sha (:git/sha coord)]
                 (when (and sha (= "kmet" (namespace lib)))
                   [(name lib) (:git/url coord) sha]))))
       (reduce (fn [m [lib url sha]]
                 (if-let [previous (get m lib)]
                   (if (= sha (nth previous 1))
                     m
                     (throw (ex-info (str "conflicting pins for " lib)
                                     {:lib lib :previous previous :sha sha})))
                   (assoc m lib [url sha])))
               {})
       (map (fn [[lib [url sha]]] [lib url sha]))
       (sort-by first)))

(defn- head [dir]
  (str/trim (:out (p/sh "git" "-C" (str dir) "rev-parse" "HEAD"))))

(defn- checkout! [[lib url sha] check?]
  (let [dir (fs/path ".." lib)
        current (when (fs/exists? (fs/path dir ".git")) (head dir))]
    (cond
      (= sha current) (println "ok" lib sha)
      check? (throw (ex-info (str lib " is not at " sha)
                             {:lib lib :dir (str dir) :head current}))
      :else
      (do
        (println "fetch" lib url sha)
        (when (fs/exists? dir) (fs/delete-tree dir))
        (p/shell "git" "clone" "--filter=blob:none" "--no-checkout" url (str dir))
        (p/shell {:dir (str dir)} "git" "fetch" "--depth" "1" "origin" sha)
        (p/shell {:dir (str dir)} "git" "checkout" "--detach" sha)
        (println "ok" lib (head dir))))))

(defn -main []
  (let [check? (= "--check" (first *command-line-args*))
        coords (git-coords (edn/read-string (slurp "deps.edn")))]
    (doseq [coord coords] (checkout! coord check?))
    (println (str (count coords) " sibling checkouts ready."))))

(-main)
