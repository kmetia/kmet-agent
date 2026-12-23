(ns kmet.extensions.clojure.eval-source
  "The clojure extension's :clj eval source: direct Clojure editing and nREPL
   verbs. The source contributes the `clj` namespace, so the verbs keep the
   `clj/edit-form` call surface but exist only while this extension is mounted."
  (:require [kmet.app.libs.clj-edit :as clj-edit]
            [kmet.app.libs.clj-eval :as clj-eval]))

(def description
  "Direct Clojure editing and nREPL verbs (clj/edit-form, clj/replace-sexp,
   clj/paren-repair, clj/nrepl-eval).")

(def verb-names
  "The canonical eval verb names the :clj source contributes, for the prompt
   manifest."
  ["clj/edit-form" "clj/nrepl-eval" "clj/paren-repair" "clj/replace-sexp"])

(defn- documented
  "F with the eval help's doc and arglists metadata."
  [f doc arglists]
  (with-meta f {:doc doc :arglists arglists}))

(defn- args-with-cwd
  [args cwd]
  (assoc (or args {}) :cwd cwd))

(defn source
  "The :clj eval source for the call context CWD and SIGNAL. Construction only
   builds closures; the editing and nREPL work happens when a verb runs."
  [{:keys [cwd signal]}]
  {:doc description
   :ns {'clj
        {'edit-form
         (documented
          (fn [args] (clj-edit/edit-form (args-with-cwd args cwd)))
          "Replace, insert or delete a top-level form by form type and identifier. ARGS: :path :form_identifier :form_type :operation (:replace, :insert_before, :insert_after) :content. Pass \"\" with :replace to delete. A relative :path resolves against the eval call's cwd. Returns the tool result map."
          '([{:keys [path form_identifier form_type operation content]}]))

         'replace-sexp
         (documented
          (fn [args] (clj-edit/replace-sexp (args-with-cwd args cwd)))
          "Replace expressions in a Clojure file by structure. ARGS: :path :match_form :new_form :operation (:replace, :insert_before, :insert_after) :replace_all. match_form and new_form are complete, balanced forms; comments are significant, a non-replace_all match must be unique, and an empty new_form with :replace deletes the match. A relative :path resolves against the eval call's cwd. Returns the tool result map."
          '([{:keys [path match_form new_form replace_all operation]}]))

         'paren-repair
         (documented
          (fn [args] (clj-edit/paren-repair (args-with-cwd args cwd)))
          "Repair unbalanced delimiters in a Clojure file. ARGS: :path :format (default true; false skips cljfmt). A relative :path resolves against the eval call's cwd. Returns the tool result map."
          '([{:keys [path format]}]))

         'nrepl-eval
         (documented
          (fn [args] (clj-eval/evaluate (args-with-cwd args cwd) signal))
          "Evaluate Clojure code in a running nREPL server. ARGS: :code :port :host :ns :timeout. Without :port, discovers the session's port files and common nREPL ports; pass :port when more than one server is running. Sessions persist per host and port. Returns the tool result map."
          '([{:keys [code port host ns timeout]}]))}}})
