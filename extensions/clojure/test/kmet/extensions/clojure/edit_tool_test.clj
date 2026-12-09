(ns kmet.extensions.clojure.edit-tool-test
  "Tests for the clojure_edit tool (kmet.extensions.clojure.edit-tool namespace).
   Each test writes a temp .clj file, calls edit-tool/execute, and asserts
   on the result map and the written file content."
  (:require [clojure.test :as t :refer [deftest testing is]]
            [clojure.string :as str]
            [babashka.fs :as fs]
            [kmet.extensions.clojure.edit-tool :as edit-tool]))

;; ─── Helpers ───────────────────────────────────────────────────────────────

(def ^:private test-dir "target/edit-tool-tests")

(defn- ensure-test-dir! []
  (fs/create-dirs test-dir))

(defn- write-test-file!
  "Write BODY to a temp .clj file under test-dir and return its path."
  [name body]
  (ensure-test-dir!)
  (let [path (str test-dir "/" name ".clj")]
    (spit path body)
    path))

(defn- read-test-file [path]
  (slurp path :encoding "UTF-8"))

(defn- edit-opts
  "Shorthand for building an execute opts map."
  [file_path form_type form_identifier content & [operation]]
  (cond-> {:file_path       file_path
           :form_type       form_type
           :form_identifier form_identifier
           :content         content}
    operation (assoc :operation operation)))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Parameter validation
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-missing-file-path
  (let [result (edit-tool/execute {:form_type "defn"
                                   :form_identifier "foo"
                                   :content "(defn foo [])"})]
    (is (:is-error result))
    (is (str/includes? (:content result) "file_path"))))

(deftest ^:bb-only test-missing-form-type
  (let [path (write-test-file! "missing-form-type" "(defn foo [] nil)")
        result (edit-tool/execute {:file_path path
                                   :form_identifier "foo"
                                   :content "(defn foo [] nil)"})]
    (is (:is-error result))
    (is (str/includes? (:content result) "form_type"))))

(deftest ^:bb-only test-missing-form-identifier
  (let [path (write-test-file! "missing-form-id" "(defn foo [] nil)")
        result (edit-tool/execute {:file_path path
                                   :form_type "defn"
                                   :content "(defn foo [] nil)"})]
    (is (:is-error result))
    (is (str/includes? (:content result) "form_identifier"))))

(deftest ^:bb-only test-missing-content
  ;; content stays required (same convention as the edit tool's newText):
  ;; omitting it is an error, deletion uses an explicit empty string.
  (let [path (write-test-file! "missing-content" "(defn foo [] nil)")
        result (edit-tool/execute {:file_path path
                                   :form_type "defn"
                                   :form_identifier "foo"})]
    (is (:is-error result))
    (is (str/includes? (:content result) "content"))
    (is (str/includes? (:content result) "empty string"))
    (is (str/includes? (read-test-file path) "(defn foo [] nil)"))))

(deftest ^:bb-only test-delete-with-empty-content
  ;; Deletion follows the edit tool's convention: a blank content with
  ;; operation "replace" removes the form and its line.
  (let [path (write-test-file! "delete-empty"
                               "(defn a [] 1)\n\n(defn b [] 2)\n\n(defn c [] 3)\n")
        result (edit-tool/execute (edit-opts path "defn" "b" ""))]
    (is (not (:is-error result)))
    (is (str/includes? (:content result) "Edit applied"))
    (let [content (read-test-file path)]
      (is (not (str/includes? content "defn b")))
      (is (str/includes? content "(defn a [] 1)\n\n(defn c [] 3)")))))

(deftest ^:bb-only test-delete-first-form
  (let [path (write-test-file! "delete-first"
                               "(defn a [] 1)\n\n(defn b [] 2)\n")
        result (edit-tool/execute (edit-opts path "defn" "a" ""))]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      (is (not (str/includes? content "defn a")))
      (is (str/includes? content "(defn b [] 2)")))))

(deftest ^:bb-only test-delete-last-form
  (let [path (write-test-file! "delete-last"
                               "(defn a [] 1)\n\n(defn b [] 2)\n")
        result (edit-tool/execute (edit-opts path "defn" "b" ""))]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      (is (not (str/includes? content "defn b")))
      (is (str/includes? content "(defn a [] 1)")))))

(deftest ^:bb-only test-insert-with-empty-content-rejected
  ;; Insert operations need content; an empty content cannot insert.
  (doseq [op ["insert_before" "insert_after"]]
    (testing op
      (let [path (write-test-file! (str "insert-empty-" op)
                                   "(defn foo [] nil)\n")
            result (edit-tool/execute (edit-opts path "defn" "foo" "" op))]
        (is (:is-error result))
        (is (str/includes? (:content result) "content"))
        (is (str/includes? (read-test-file path) "(defn foo [] nil)"))))))

(deftest ^:bb-only test-file-not-found
  (let [result (edit-tool/execute {:file_path "target/nonexistent-xyz.clj"
                                   :form_type "defn"
                                   :form_identifier "foo"
                                   :content "(defn foo [] nil)"})]
    (is (:is-error result))
    (is (str/includes? (:content result) "not found"))))

(deftest ^:bb-only test-non-clojure-file
  (let [path (do (ensure-test-dir!)
                 (str test-dir "/notes.txt"))
        _    (spit path "(defn foo [])")
        result (edit-tool/execute {:file_path path
                                   :form_type "defn"
                                   :form_identifier "foo"
                                   :content "(defn foo [] nil)"})]
    (is (:is-error result))
    ;; the rejection names the actual reason: the file's real extension
    (is (str/includes? (:content result) "Not a Clojure file"))
    (is (str/includes? (:content result) "has extension '.txt'"))))

(deftest ^:bb-only test-dialect-file-extensions
  ;; The shared clojure-file? whitelist covers same-reader dialects; the
  ;; dialect-specific forms below must survive the pipeline unchanged.
  (ensure-test-dir!)
  (doseq [ext ["cljr" "clje" "jank" "jolt" "joke" "lg" "glj"]]
    (testing ext
      (let [path  (str test-dir "/dialect." ext)
            extra (case ext
                    "jank" "\n(def cpp-value #cpp (:member (std.basic_string char) npos))\n"
                    "glj"  "\n(defn ^go/string probe [] \"x\")\n"
                    nil)]
        (spit path (str "(ns dialect)\n\n(defn foo [] nil)\n" extra))
        (let [result (edit-tool/execute (edit-opts path "defn" "foo" "(defn foo [] 1)"))]
          (is (not (:is-error result)))
          (is (str/includes? (read-test-file path) "(defn foo [] 1)"))
          (when extra
            (is (str/includes? (read-test-file path)
                               (case ext "jank" "#cpp" "glj" "^go/string")))))))))

(deftest ^:bb-only test-comment-form-type-rejected
  (let [path (write-test-file! "comment-reject" "(defn foo [] nil)")
        result (edit-tool/execute {:file_path path
                                   :form_type "comment"
                                   :form_identifier "foo"
                                   :content "(comment foo)"})]
    (is (:is-error result))
    (is (str/includes? (:content result) "comment"))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Replace a defn
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-replace-defn
  (let [path (write-test-file! "replace-defn"
                               "(defn greet [name]\n  (str \"Hello \" name))\n")
        result (edit-tool/execute (edit-opts path "defn" "greet"
                                             "(defn greet [name]\n  (str \"Hi \" name))"))]
    (is (not (:is-error result)))
    (is (str/includes? (:content result) "Edit applied"))
    (is (str/includes? (read-test-file path) "\"Hi \""))))

(deftest ^:bb-only test-replace-defn-multi-line
  (let [path (write-test-file! "replace-defn-ml"
                               "(defn compute\n  [x y]\n  (+ x y))\n")
        result (edit-tool/execute
                (edit-opts path "defn" "compute"
                           "(defn compute\n  [x y]\n  (* x y))"))]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      (is (str/includes? content "* x y"))
      (is (not (str/includes? content "+ x y"))))))

(deftest ^:bb-only test-replace-defn-multi-arity
  ;; the shape validator must accept the full multi-arity grammar:
  ;; docstring and attr-map around the arities, metadata on the arg vectors
  (let [path (write-test-file! "replace-defn-multi-arity"
                               "(defn area\n  ([w] (* w w))\n  ([w h] (* w h)))\n")
        result (edit-tool/execute
                (edit-opts path "defn" "area"
                           "(defn area\n  \"Rect or square area.\"\n  {:private true}\n  ([w] (* w w))\n  ([w h] (long (* w h))))"))]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      (is (str/includes? content "Rect or square area."))
      (is (str/includes? content ":private true"))
      (is (str/includes? content "(long (* w h))")))))

(deftest ^:bb-only test-replace-defn-multi-arity-single-clause
  (let [path (write-test-file! "replace-defn-multi-arity-one"
                               "(defn classify [x] :num)\n")
        result (edit-tool/execute
                (edit-opts path "defn" "classify"
                           "(defn classify ([x] :num))"))]
    (is (not (:is-error result)))
    (is (str/includes? (read-test-file path) "([x] :num)"))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Replace a def
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-replace-def
  (let [path (write-test-file! "replace-def"
                               "(def max-retries 3)\n")
        result (edit-tool/execute
                (edit-opts path "def" "max-retries"
                           "(def max-retries 5)"))]
    (is (not (:is-error result)))
    (is (str/includes? (read-test-file path) "5"))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Replace a defn-
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-replace-defn-private
  (let [path (write-test-file! "replace-defn-priv"
                               "(defn- helper [x] (inc x))\n")
        result (edit-tool/execute
                (edit-opts path "defn-" "helper"
                           "(defn- helper [x] (+ x 2))"))]
    (is (not (:is-error result)))
    (is (str/includes? (read-test-file path) "+ x 2"))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Replace a defmacro
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-replace-defmacro
  (let [path (write-test-file! "replace-defmacro"
                               "(defmacro when-let* [binding & body]\n  `(let ~binding (when ~(first binding) ~@body)))\n")
        result (edit-tool/execute
                (edit-opts path "defmacro" "when-let*"
                           "(defmacro when-let* [binding & body]\n  `(let ~binding ~@body))"))]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      (is (str/includes? content "defmacro"))
      (is (str/includes? content "`(let ~binding ~@body)")))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Replace a deftest
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-replace-deftest
  (let [path (write-test-file! "replace-deftest"
                               "(deftest ^:bb-only my-test\n  (is (= 1 1)))\n")
        result (edit-tool/execute
                (edit-opts path "deftest" "my-test"
                           "(deftest ^:bb-only my-test\n  (is (= 2 2)))"))]
    (is (not (:is-error result)))
    (is (str/includes? (read-test-file path) "(= 2 2)"))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Replace an ns declaration
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-replace-ns
  (let [path (write-test-file! "replace-ns"
                               "(ns my.app.core\n  (:require [clojure.string :as str]))\n")
        result (edit-tool/execute
                (edit-opts path "ns" "my.app.core"
                           "(ns my.app.core\n  (:require [clojure.string :as str]\n            [clojure.set :as set]))"))]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      (is (str/includes? content "clojure.set")))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Replace a defrecord
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-replace-defrecord
  (let [path (write-test-file! "replace-defrecord"
                               "(defrecord Point [x y])\n")
        result (edit-tool/execute
                (edit-opts path "defrecord" "Point"
                           "(defrecord Point [x y z])"))]
    (is (not (:is-error result)))
    (is (str/includes? (read-test-file path) "[x y z]"))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Replace a defprotocol
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-replace-defprotocol
  (let [path (write-test-file! "replace-defprotocol"
                               "(defprotocol IRender\n  (render [this width]))\n")
        result (edit-tool/execute
                (edit-opts path "defprotocol" "IRender"
                           "(defprotocol IRender\n  (render [this width])\n  (invalidate [this]))"))]
    (is (not (:is-error result)))
    (is (str/includes? (read-test-file path) "invalidate"))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Replace a defmethod (unqualified name, dispatch from content)
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-replace-defmethod-unqualified
  (let [path (write-test-file! "replace-defmethod-uq"
                               "(defmethod area :square\n  [{:keys [w]}] (* w w))\n")
        result (edit-tool/execute
                (edit-opts path "defmethod" "area :square"
                           "(defmethod area :square\n  [{:keys [side]}] (* side side))"))]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      (is (str/includes? content "side"))
      (is (not (str/includes? content ":keys [w]"))))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Replace a defmethod (qualified name)
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-replace-defmethod-qualified
  (let [path (write-test-file! "replace-defmethod-q"
                               "(defmethod shape/area :rectangle\n  [{:keys [w h]}] (* w h))\n")
        result (edit-tool/execute
                (edit-opts path "defmethod" "shape/area :rectangle"
                           "(defmethod shape/area :rectangle\n  [{:keys [w h]}] (long (* w h)))"))]
    (is (not (:is-error result)))
    (is (str/includes? (read-test-file path) "long (* w h)"))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Duplicate definition guard
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-replace-would-leave-duplicate-defn-rejected
  ;; A replace that redefines the anchor under a name already defined later
  ;; used to leave both copies and report "Edit applied". The pipeline now
  ;; refuses before writing.
  (let [path (write-test-file! "duplicate-replace"
                               "(defn a [] 1)\n\n(defn b [] 2)\n")
        result (edit-tool/execute (edit-opts path "defn" "a"
                                             "(defn b [] 3)"))]
    (is (:is-error result))
    (is (str/includes? (:content result) "b at lines 1, 3"))
    (is (str/includes? (:content result) "No change was written"))
    (is (str/includes? (read-test-file path) "(defn a [] 1)")
        "the anchor form is untouched")
    (is (str/includes? (read-test-file path) "(defn b [] 2)")
        "the existing form is untouched")))

(deftest ^:bb-only test-insert-would-leave-duplicate-defn-rejected
  (let [path (write-test-file! "duplicate-insert"
                               "(defn a [] 1)\n\n(defn b [] 2)\n")
        result (edit-tool/execute (edit-opts path "defn" "a"
                                             "(defn b [] 3)"
                                             "insert_after"))]
    (is (:is-error result))
    (is (str/includes? (:content result) "b at lines 3, 5"))
    (is (= "(defn a [] 1)\n\n(defn b [] 2)\n" (read-test-file path)))))

(deftest ^:bb-only test-defmethod-duplicate-dispatch-rejected
  ;; The dispatch value is part of the definition identity: another
  ;; implementation of the same multimethod is a new definition, the same
  ;; dispatch value is a duplicate.
  (let [path (write-test-file! "duplicate-defmethod"
                               "(defmethod area :square [x] (* x x))\n")
        distinct-result (edit-tool/execute
                         (edit-opts path "defmethod" "area :square"
                                    "(defmethod area :circle [x] (* 3.14 x x))"
                                    "insert_after"))]
    (is (not (:is-error distinct-result)))
    (is (str/includes? (read-test-file path) "area :circle"))
    (let [duplicate-result (edit-tool/execute
                            (edit-opts path "defmethod" "area :square"
                                       "(defmethod area :circle [x] (* 3.14 x x))"))]
      (is (:is-error duplicate-result))
      (is (str/includes? (:content duplicate-result)
                         "area :circle at lines 1, 3"))
      (is (str/includes? (read-test-file path)
                         "(defmethod area :circle [x] (* 3.14 x x))")
          "the first :circle implementation survives unchanged"))))

(deftest ^:bb-only test-duplicate-name-regardless-of-head-rejected
  ;; The key is the definition name, not the literal head: defn- vs defn and
  ;; defn vs def are the same var.
  (doseq [[file existing] [["duplicate-private-variant" "(defn- b [] 2)"]
                           ["duplicate-var-head" "(def b 2)"]]]
    (testing file
      (let [path (write-test-file! file (str "(defn a [] 1)\n\n" existing "\n"))
            result (edit-tool/execute (edit-opts path "defn" "a"
                                                 "(defn b [] 3)"))]
        (is (:is-error result))
        (is (str/includes? (:content result) "b at lines 1, 3"))
        (is (str/includes? (read-test-file path) "(defn a [] 1)")
            "the anchor form is untouched")))))

(deftest ^:bb-only test-pre-existing-duplicate-does-not-block-unrelated-edit
  ;; Only a duplicate the edit introduces is refused; an already-duplicated
  ;; name elsewhere does not block editing another form.
  (let [path (write-test-file! "duplicate-preexisting"
                               "(defn a [] 1)\n\n(defn b [] 2)\n\n(defn b [] 3)\n")
        result (edit-tool/execute (edit-opts path "defn" "a"
                                             "(defn a [] 9)"))]
    (is (not (:is-error result)))
    (is (str/includes? (read-test-file path) "(defn a [] 9)"))
    (is (str/includes? (read-test-file path) "(defn b [] 2)"))
    (is (str/includes? (read-test-file path) "(defn b [] 3)"))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Insert before
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-insert-before-defn
  (let [path (write-test-file! "insert-before"
                               "(defn second-fn [] nil)\n")
        result (edit-tool/execute
                (edit-opts path "defn" "second-fn"
                           "(defn first-fn [] 42)"
                           "insert_before"))]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      ;; first-fn should appear before second-fn
      (is (< (.indexOf content "first-fn")
             (.indexOf content "second-fn")))
      (is (str/includes? content "(defn first-fn [] 42)\n\n(defn second-fn [] nil)")
          "inserted form is newline-separated from the anchor"))))

(deftest ^:bb-only test-insert-before-with-comment
  (let [path (write-test-file! "insert-before-cmt"
                               ";; some comment\n(defn target [] nil)\n")
        result (edit-tool/execute
                (edit-opts path "defn" "target"
                           "(defn before-target [] 1)"
                           "insert_before"))]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      (is (str/includes? content "before-target")))))

(deftest ^:bb-only test-insert-before-defn-private-with-multi-line-docstring
  ;; Regression (bump session): inserting a defn- whose docstring spans
  ;; lines failed "Incomplete 'defn' form: missing the argument vector" —
  ;; the shape validator recognized only single-line (:token) docstrings,
  ;; while multi-line strings parse as :multi-line.
  (let [path (write-test-file! "insert-before-ml-doc"
                               "(defn- emit-row [x] (inc x))\n")
        result (edit-tool/execute
                (edit-opts path "defn" "emit-row"
                           "(defn- wrap-cell\n  \"Wrap CELL, closing styles after every\n   non-final fragment.\"\n  [cell max-width]\n  (vec cell))"
                           "insert_before"))]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      (is (< (.indexOf content "wrap-cell")
             (.indexOf content "emit-row")))
      (is (str/includes? content "non-final fragment.")))))

(deftest ^:bb-only test-insert-before-different-form-type
  ;; form_type names the anchor; an inserted form is independent and is
  ;; checked against its own head, so a def may be inserted beside a defn.
  (let [path (write-test-file! "insert-before-other-type"
                               "(defn target [x] (inc x))\n")
        result (edit-tool/execute
                (edit-opts path "defn" "target"
                           "(def cell-style-reset \"reset\")"
                           "insert_before"))]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      (is (< (.indexOf content "cell-style-reset")
             (.indexOf content "target"))))))

(deftest ^:bb-only test-insert-before-incomplete-own-type-rejected
  ;; The looser insert check still validates the inserted form against its
  ;; own type: a bodyless (def x) beside a defn anchor is rejected.
  (let [path (write-test-file! "insert-before-incomplete"
                               "(defn target [x] (inc x))\n")
        result (edit-tool/execute
                (edit-opts path "defn" "target"
                           "(def x)"
                           "insert_before"))]
    (is (:is-error result))
    (is (str/includes? (:content result) "expected (def name value)"))
    (is (str/includes? (read-test-file path) "(defn target [x] (inc x))"))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Insert after
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-insert-after-defn
  (let [path (write-test-file! "insert-after"
                               "(defn first-fn [] 42)\n")
        result (edit-tool/execute
                (edit-opts path "defn" "first-fn"
                           "(defn second-fn [] 99)"
                           "insert_after"))]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      (is (< (.indexOf content "first-fn")
             (.indexOf content "second-fn"))))))

(deftest ^:bb-only test-insert-after-keeps-trailing-comment
  ;; Regression: insert_after used to land between the anchor form and its
  ;; same-line trailing comment, detaching the comment onto the inserted
  ;; form. The comment must stay on the anchor's line, with the inserted
  ;; form following on its own line, blank-separated on both sides.
  (let [path (write-test-file! "insert-after-trailing-cmt"
                               "(defn probe-a [x] (* x 2)) ;; trailing comment on a\n\n(defn probe-b [x] (+ x 1))\n")
        result (edit-tool/execute
                (edit-opts path "defn" "probe-a"
                           "(defn probe-c [x] (- x 3))"
                           "insert_after"))]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      (is (str/includes? content "(defn probe-a [x] (* x 2)) ;; trailing comment on a")
          "trailing comment stays on the anchor form's line")
      (is (< (.indexOf content "trailing comment on a")
             (.indexOf content "probe-c"))
          "inserted form comes after the anchor's comment")
      (is (< (.indexOf content "probe-c")
             (.indexOf content "probe-b"))
          "next form still follows"))))

(deftest ^:bb-only test-insert-after-keeps-next-form-doc-comment
  ;; A comment starting on its own line leads the NEXT form — the inserted
  ;; form goes above it, the comment stays with its form.
  (let [path (write-test-file! "insert-after-doc-cmt"
                               "(defn probe-a [x] (* x 2))\n\n;; doc for probe-b\n(defn probe-b [x] (+ x 1))\n")
        result (edit-tool/execute
                (edit-opts path "defn" "probe-a"
                           "(defn probe-c [x] (- x 3))"
                           "insert_after"))]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      (is (< (.indexOf content "probe-c")
             (.indexOf content "doc for probe-b"))
          "own-line comment stays with the next form"))))

(deftest ^:bb-only test-insert-after-trailing-comment-at-eof
  (let [path (write-test-file! "insert-after-cmt-eof"
                               "(defn probe-a [x] (* x 2)) ;; last form\n")
        result (edit-tool/execute
                (edit-opts path "defn" "probe-a"
                           "(defn probe-c [x] (- x 3))"
                           "insert_after"))]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      (is (str/includes? content "(defn probe-a [x] (* x 2)) ;; last form")
          "comment stays with the anchor at EOF"))))

(deftest ^:bb-only test-alias-qualified-macro-matched-by-plain-tag
  ;; form_type "deftest" must match (t/deftest ...): the tag check compares
  ;; the unqualified name (consistent with the similar-matches hint) — it
  ;; used to fail with "Could not find form" unless the full "t/deftest"
  ;; was given.
  (let [path (write-test-file! "qualified-deftest"
                               "(ns foo (:require [clojure.test :as t]))\n\n(t/deftest my-test\n  (t/is (= 1 1)))\n")
        result (edit-tool/execute
                (edit-opts path "deftest" "my-test"
                           "(t/deftest other-test\n  (t/is (= 2 2)))"
                           "insert_after"))]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      (is (str/includes? content "other-test")))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Not found — error + similar matches
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-form-not-found
  (let [path (write-test-file! "not-found"
                               "(defn alpha [] 1)\n(defn beta [] 2)\n")
        result (edit-tool/execute
                (edit-opts path "defn" "gamma"
                           "(defn gamma [] 3)"))]
    (is (:is-error result))
    (is (str/includes? (:content result) "Could not find"))
    (is (str/includes? (:content result) "gamma"))))

(deftest ^:bb-only test-similar-matches-reported
  (testing "defmethod with same base name reports similar dispatch values"
    (let [path (write-test-file! "similar-dm"
                                 "(defmethod area :square\n  [{:keys [w]}] (* w w))\n(defmethod area :rectangle\n  [{:keys [w h]}] (* w h))\n")
          result (edit-tool/execute
                  (edit-opts path "defmethod" "area :circle"
                             "(defmethod area :circle\n  [{:keys [r]}] (* 3.14 r r))"))]
      (is (:is-error result))
      (is (str/includes? (:content result) "Similar forms found"))
      (is (str/includes? (:content result) "area")))))

(deftest ^:bb-only test-no-similar-for-different-names
  (testing "forms with different base names are not reported as similar"
    (let [path (write-test-file! "no-similar"
                                 "(defn alpha [] 1)\n(defn beta [] 2)\n")
          result (edit-tool/execute
                  (edit-opts path "defn" "gamma"
                             "(defn gamma [] 3)"))]
      (is (:is-error result))
      (is (not (str/includes? (:content result) "Similar"))))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Form not found for defmethod
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-defmethod-not-found
  (let [path (write-test-file! "defmethod-not-found"
                               "(defmethod area :square\n  [{:keys [w]}] (* w w))\n")
        result (edit-tool/execute
                (edit-opts path "defmethod" "area :circle"
                           "(defmethod area :circle\n  [{:keys [r]}] (* Math/PI r r))"))]
    (is (:is-error result))
    (is (str/includes? (:content result) "Could not find"))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Default operation is replace
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-default-operation-is-replace
  (let [path (write-test-file! "default-op"
                               "(defn old [] 0)\n")
        ;; No :operation key — should default to replace
        result (edit-tool/execute {:file_path path
                                   :form_type "defn"
                                   :form_identifier "old"
                                   :content "(defn new [] 1)"})]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      (is (str/includes? content "new"))
      (is (not (str/includes? content "old"))))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Formatting is applied
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-formatting-applied
  (let [path (write-test-file! "formatting"
                               "(defn foo []\n  42)\n")
        ;; Malformed content — too much indentation
        result (edit-tool/execute
                (edit-opts path "defn" "foo"
                           "(defn foo []\n        (let [x 1]\n          (+ x 2)))"))]
    (is (not (:is-error result)))
    ;; The file should have formatted code (less indentation)
    (let [content (read-test-file path)]
      (is (str/includes? content "let")))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Multiple forms in the same file — only target is replaced
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-targeted-replacement
  (let [path (write-test-file! "targeted"
                               "(defn alpha [] 1)\n(defn beta [] 2)\n(defn gamma [] 3)\n")
        result (edit-tool/execute
                (edit-opts path "defn" "beta"
                           "(defn beta [] 99)"))]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      ;; alpha and gamma unchanged
      (is (str/includes? content "(defn alpha [] 1)"))
      (is (str/includes? content "(defn gamma [] 3)"))
      ;; beta changed
      (is (str/includes? content "(defn beta [] 99)")))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Diff is included in result (when available — may be nil on read-only tmpfs)
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-diff-in-result
  (let [path (write-test-file! "diff-result"
                               "(defn old-fn [] 0)\n")
        result (edit-tool/execute
                (edit-opts path "defn" "old-fn"
                           "(defn new-fn [] 1)"))]
    (is (not (:is-error result)))
    (let [diff (get-in result [:details :diff])]
      (is (string? diff))
      (is (str/includes? diff "-1 (defn old-fn [] 0)"))
      (is (str/includes? diff "+1 (defn new-fn [] 1)")))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; No-op replacement (identical content) — still succeeds
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-identical-replacement
  (let [path (write-test-file! "identical"
                               "(defn same [] 42)\n")
        result (edit-tool/execute
                (edit-opts path "defn" "same"
                           "(defn same [] 42)"))]
    (is (not (:is-error result)))
    (is (str/includes? (read-test-file path) "(defn same [] 42)"))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; UTF-8 content preserved
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-utf8-preserved
  (let [path (write-test-file! "utf8"
                               "(defn greeting [] \"Привет мир\")\n")
        result (edit-tool/execute
                (edit-opts path "defn" "greeting"
                           "(defn greeting [] \"你好世界\")"))]
    (is (not (:is-error result)))
    (is (str/includes? (read-test-file path) "你好世界"))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; String and regex literals in content
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-string-and-regex-content
  (let [path (write-test-file! "string-regex"
                               "(defn pattern [] nil)\n")
        result (edit-tool/execute
                (edit-opts path "defn" "pattern"
                           "(defn pattern []\n  (re-pattern \"\\\\d+\"))"))]
    (is (not (:is-error result)))
    (is (str/includes? (read-test-file path) "re-pattern"))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Replace with a comment (deletion)
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-replace-with-comment
  (let [path (write-test-file! "replace-comment"
                               "(defn obsolete [] nil)\n(defn keep [] 1)\n")
        result (edit-tool/execute
                (edit-opts path "defn" "obsolete"
                           ";; obsolete function removed"))]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      (is (str/includes? content "obsolete function removed"))
      (is (str/includes? content "(defn keep [] 1)")))))

(deftest ^:bb-only test-fragment-content-rejected
  ;; A fragment like "(defn- filter-kind" (missing the arg vector) is
  ;; unbalanced and rejected outright — it used to be auto-repaired into a
  ;; bodyless "(defn- filter-kind)" and silently written to the file.
  (let [path (write-test-file! "fragment-reject"
                               "(defn- filter-kind\n  [f]\n  :ok)\n")
        result (edit-tool/execute
                (edit-opts path "defn-" "filter-kind"
                           "(defn- filter-kind"))]
    (is (:is-error result))
    (is (str/includes? (:content result) "unbalanced"))
    ;; the file must be untouched
    (is (str/includes? (read-test-file path) "filter-kind\n  [f]"))))

(deftest ^:bb-only test-wrong-form-type-rejected
  ;; Content that parses but is not the requested form type is rejected.
  (let [path (write-test-file! "wrong-type-reject"
                               "(defn target [] nil)\n")
        result (edit-tool/execute
                (edit-opts path "defn" "target"
                           "(+ x 1)"))]
    (is (:is-error result))
    (is (str/includes? (:content result) "does not start with"))
    (is (str/includes? (read-test-file path) "(defn target [] nil)"))))

(deftest ^:bb-only test-incomplete-def-rejected
  ;; A complete-but-incomplete "def" form like "(def foo)" (no value) is
  ;; rejected by structural validation.
  (let [path (write-test-file! "incomplete-def"
                               "(def foo 1)\n")
        result (edit-tool/execute
                (edit-opts path "def" "foo"
                           "(def foo)"))]
    (is (:is-error result))
    (is (str/includes? (:content result) "expected (def name value)"))
    (is (str/includes? (read-test-file path) "(def foo 1)"))))

(deftest ^:bb-only test-unbalanced-content-rejected
  ;; Unbalanced content is rejected outright — no auto-repair. The
  ;; rejection names the actual error: kind, location, opened-at.
  (let [path (write-test-file! "unbalanced-reject"
                               "(defn foo [] nil)\n")
        result (edit-tool/execute
                (edit-opts path "defn" "foo"
                           "(defn foo [x] (* x 2)"))]
    (is (:is-error result))
    (is (str/includes? (:content result) "unbalanced"))
    (is (str/includes? (:content result) "Unbalanced delimiters in content"))
    (is (str/includes? (:content result) "at line 1"))
    (is (str/includes? (:content result) "expected ')' to close '('"))
    ;; the file must be untouched
    (is (str/includes? (read-test-file path) "(defn foo [] nil)"))))

(deftest ^:bb-only test-syntax-error-content-rejected-explicitly
  ;; Balanced-but-unparsable content used to slip past the unbalance check
  ;; and fail later with a confusing pipeline error; it is now rejected up
  ;; front with the reader's actual message and position.
  (let [path (write-test-file! "syntax-reject"
                               "(defn foo [] nil)\n")
        result (edit-tool/execute
                (edit-opts path "defn" "foo"
                           "(def x 1) #"))]
    (is (:is-error result))
    (is (str/includes? (:content result) "invalid syntax"))
    (is (str/includes? (:content result) "Syntax error in content"))
    (is (str/includes? (:content result) "at line 1"))
    ;; the file must be untouched
    (is (str/includes? (read-test-file path) "(defn foo [] nil)"))))

;; ═══════════════════════════════════════════════════════════════════════════════
;; Insert after defmethod with qualified name
;; ═══════════════════════════════════════════════════════════════════════════════

(deftest ^:bb-only test-empty-ns-rejected
  ;; "(ns)" (no namespace name) is structurally broken — must be rejected,
  ;; not silently written over the file's real ns declaration.
  (let [path (write-test-file! "empty-ns"
                               "(ns foo.bar (:require [clojure.string :as str]))\n")
        result (edit-tool/execute
                (edit-opts path "ns" "foo.bar"
                           "(ns)"))]
    (is (:is-error result))
    (is (str/includes? (:content result) "namespace name"))
    ;; the file must be untouched
    (is (str/includes? (read-test-file path) "foo.bar"))))

(deftest ^:bb-only test-insert-after-defmethod-qualified
  (let [path (write-test-file! "insert-after-dm"
                               "(defmethod shape/area :square\n  [{:keys [w]}] (* w w))\n")
        result (edit-tool/execute
                (edit-opts path "defmethod" "shape/area :square"
                           "(defmethod shape/area :circle\n  [{:keys [r]}] (* 3.14 r r))"
                           "insert_after"))]
    (is (not (:is-error result)))
    (let [content (read-test-file path)]
      (is (str/includes? content "shape/area :circle"))
      (is (< (.indexOf content ":square")
             (.indexOf content ":circle"))))))

;; ─── Quiet titles ───────────────────────────────────────────────────────────

(deftest ^:bb-only test-title
  (testing "full args"
    (is (= "clojure_edit replace defn foo in /a/b.clj"
           (edit-tool/title {:file_path "/a/b.clj" :form_type "defn"
                             :form_identifier "foo" :operation "replace"}))))
  (testing "string keys and home folding"
    (let [home (System/getProperty "user.home" "")]
      (is (= (str "clojure_edit replace defn foo in ~" "/b.clj")
             (edit-tool/title {"file_path" (str home "/b.clj") "form_type" "defn"
                               "form_identifier" "foo" "operation" "replace"})))))
  (testing "defaults"
    (is (= "clojure_edit replace in /a/b.clj"
           (edit-tool/title {:file_path "/a/b.clj"}))))
  (testing "missing path degrades to nil"
    (is (nil? (edit-tool/title {})))
    (is (nil? (edit-tool/title nil)))))

(deftest ^:bb-only test-relative-file-path-resolves-against-the-call-cwd
  (let [dir (str (fs/absolutize (str test-dir "/ctx-cwd")))]
    (fs/create-dirs dir)
    (spit (str dir "/form.clj") "(defn f [] 1)\n")
    (let [result (edit-tool/execute
                  (edit-opts "form.clj" "defn" "f" "(defn f [] 2)")
                  nil nil {:cwd dir})]
      (is (not (:is-error result)) (:content result))
      (is (str/includes? (read-test-file (str dir "/form.clj")) "2")))))

(deftest ^:bb-only test-unreadable-file-is-an-error-result
  (let [dir (str (fs/absolutize (str test-dir "/unreadable.clj")))]
    (fs/create-dirs dir)
    (let [result (edit-tool/execute (edit-opts dir "defn" "f" "(defn f [] 1)"))]
      (is (:is-error result))
      (is (str/includes? (:content result) "Error editing")))))
