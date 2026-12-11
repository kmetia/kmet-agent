(ns kmet.extensions.clojure.eval-source-test
  "The :clj eval source: its namespace shape, help contracts and editing path."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :as t]
            [kmet.app.test-eval-support :as support]
            [kmet.extensions.clojure.eval-source :as eval-source]))

(t/deftest ^:bb-only the-source-contributes-the-clj-namespace
  (let [source (eval-source/source {:cwd "." :signal (atom false)})
        vars (get-in source [:ns 'clj])]
    (t/is (= #{"edit-form" "replace-sexp" "paren-repair" "nrepl-eval"}
             (set (map name (keys vars)))))
    (t/is (str/includes? (:doc source) "clj/edit-form"))
    (doseq [[name f] vars]
      (t/is (string? (:doc (meta f))) (str name " has a doc"))
      (t/is (seq (:arglists (meta f))) (str name " has arglists")))))

(t/deftest ^:bb-only the-source-edits-through-the-eval-sandbox
  (let [env (support/eval-ctx)
        _ (support/register-clj-source! env)
        path (str (fs/path (:cwd env) "edit-me.clj"))]
    (spit path "(ns edit-me)\n\n(defn f [] 1)\n")
    (let [result (support/eval! env (str "(clj/edit-form {:path \"edit-me.clj\" "
                                         ":form_type \"defn\" "
                                         ":form_identifier \"f\" "
                                         ":operation \"replace\" "
                                         ":content \"(defn f [] 2)\"})"))]
      (t/is (not (:is-error result)) (:content result))
      (t/is (str/includes? (slurp path) "(defn f [] 2)")))
    (let [result (support/eval! env (str "(clj/replace-sexp {:path \"edit-me.clj\" "
                                         ":match_form \"(defn f [] 2)\" "
                                         ":new_form \"(defn f [] 3)\" "
                                         ":operation \"replace\"})"))]
      (t/is (not (:is-error result)) (:content result))
      (t/is (str/includes? (slurp path) "(defn f [] 3)")))))

(t/deftest ^:bb-only the-source-help-is-self-contained
  (let [env (support/eval-ctx)
        _ (support/register-clj-source! env)]
    (support/eval! env ":warm")
    (t/is (str/includes? (str (:content (support/eval! env "(help :clj)")))
                         "edit-form"))
    (t/is (str/includes? (str (:content (support/eval! env "(help 'clj/replace-sexp)")))
                         "match_form"))))
