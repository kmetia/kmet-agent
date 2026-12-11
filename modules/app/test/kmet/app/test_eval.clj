(ns kmet.app.test-eval
  "The `:eval` service and tool: one persistent environment per session,
   definitions written to the cwd or global library and reloaded, isolation
   between agents, the per-call namespace starting in user, and disposal."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :as t]
            [kmet.app.eval.definitions :as eval-defs]
            [kmet.app.loop.tool-exec :as tool-exec]
            [kmet.app.session.core :as session]
            [kmet.app.test-eval-support :as support]
            [kmet.app.eval.tool :as eval-tool]
            [kmet.app.tools.registry :as tools]
            [kmet.app.tools.script :as script]
            [kmet.host.concurrent :as concurrent]
            [kmet.test-tmp :as test-tmp]
            [kmet.test-utils :as tu]))

(t/deftest test-a-definition-survives-a-later-call
  (let [env (support/eval-ctx)
        result (support/eval! env "(def kept \"Kept.\" 42) kept")]
    (t/is (str/starts-with? (:content result) "42"))
    (t/is (str/includes? (:content result) "[eval: defined user/kept"))
    (t/is (nil? (:truncation result)) "an untruncated result carries no warning")
    (t/is (= "43" (:content (support/eval! env "(+ kept 1)"))))))

(t/deftest test-a-session-only-definition-is-kept
  (let [env (support/eval-ctx)
        live (support/eval! env "(defn loose [] :ok)")]
    (t/is (str/includes? (:content live) "live-only"))
    (t/is (str/includes? (:content live) "(save 'user/loose"))
    (let [kept (support/eval! env "(save 'loose \"Loose doc.\")")]
      (t/is (not (:is-error kept)) (:content kept))
      (t/is (str/includes? (:content kept) "[eval: defined user/loose"))
      (t/is (= 1 (count (re-seq #"\[eval: defined user/loose" (:content kept))))))
    (t/is (fs/exists? (support/library-file env :cwd "user" "loose.clj")))
    (t/is (str/includes?
           (slurp (support/library-file env :cwd "user" "loose.clj"))
           "Loose doc."))
    (t/is (str/includes? (:content (support/eval! env "(help 'loose)"))
                         "Loose doc."))
    (t/is (= ":ok" (:content (support/eval! env "(loose)"))))
    (t/is (some #(= "user/loose" (:name %)) (support/eval-library env)))))

(t/deftest test-the-clj-verbs-are-source-only
  (let [env (support/eval-ctx)]
    (t/is (= "false"
             (:content (support/eval! env "(some? (resolve 'clj/edit-form))"))))))

(t/deftest test-edit-verbs-return-a-status
  (let [env (support/eval-ctx)
        _ (support/register-clj-source! env)
        path (str (fs/path (:cwd env) "status.clj"))]
    (t/is (str/includes? (:content (support/eval! env "(core/write \"status.txt\" \"alpha\")"))
                         "wrote 5 bytes to status.txt"))
    (t/is (str/includes? (:content (support/eval! env "(core/edit \"status.txt\" \"alpha\" \"beta\")"))
                         "replaced 1 block in status.txt"))
    (t/is (:is-error (support/eval! env "(core/edit \"status.txt\" \"missing\" \"x\")")))
    (fs/create-dirs (str (fs/path (:cwd env) "status-dir")))
    (t/is (:is-error (support/eval! env "(core/write \"status-dir\" \"x\")")))
    (t/is (= "true"
             (:content (support/eval! env "(core/emit (string? (core/write \"status2.txt\" \"x\")))"))))
    (spit path "(ns status)\n\n(defn f [] 1)\n")
    (t/is (= "true"
             (:content (support/eval! env "(core/emit (some? (clj/edit-form {:path \"status.clj\" :form_type \"defn\" :form_identifier \"f\" :operation \"replace\" :content \"(defn f [] 2)\"})))"))))
    (t/is (= "true"
             (:content (support/eval! env "(core/emit (:is-error (clj/edit-form {:path \"status.clj\" :form_type \"defn\" :form_identifier \"missing\" :operation \"replace\" :content \"(defn missing [] 1)\"})))"))))
    (support/eval! env "(defn loose [] :ok)")
    (t/is (str/includes?
           (:content (support/eval! env "(core/emit (let [s (save 'loose \"Doc.\")] [(:name s) (:scope s) (:action s)]))"))
           "[\"user/loose\" :cwd :save]"))
    (support/eval! env "(defn moving \"Moving.\" [] 1)")
    (t/is (str/includes?
           (:content (support/eval! env "(core/emit (let [s (eval/move 'moving :global)] [(:name s) (:scope s) (:action s)]))"))
           "[\"user/moving\" :global :move]"))
    (t/is (= ":forget"
             (first (str/split-lines
                     (:content (support/eval! env "(core/emit (:action (eval/forget 'loose)))"))))))))

(t/deftest test-the-eval-vocabulary-is-unqualified
  (let [env (support/eval-ctx)]
    (support/eval! env "(defn loose [] :ok)")
    (t/is (str/includes? (:content (support/eval! env "(save 'loose \"Doc.\")"))
                         "[eval: defined user/loose"))
    (t/is (str/includes? (:content (support/eval! env "(help)")) "save"))
    (t/is (= "true" (:content (support/eval! env "(some? (resolve 'save))"))))
    (t/is (= "true" (:content (support/eval! env "(some? (resolve 'help))"))))
    (doseq [name ["library" "sources" "index" "describe"]]
      (t/is (= "false" (:content (support/eval! env (str "(some? (resolve '" name "))"))))
            (str name " is no longer a model-facing verb")))
    (t/is (= "false" (:content (support/eval! env "(some? (resolve 'replace-sexp))")))
          "clj verbs stay namespaced")))

(t/deftest test-a-defmethod-follows-its-saved-multimethod
  (let [env (support/eval-ctx)]
    (support/eval! env "(defmulti pick identity)")
    (support/eval! env "(defmethod pick :x [_] :x)")
    (let [kept-multi (support/eval! env "(save 'user/pick \"Pick.\")")
          kept-method (support/eval! env "(save \"user/pick :x\")")]
      (t/is (not (:is-error kept-multi)) (:content kept-multi))
      (t/is (not (:is-error kept-method)) (:content kept-method))
      (t/is (str/includes? (:content kept-method)
                           "[eval: defined user/pick :x")))
    (t/is (= ":x" (:content (support/eval! env "(pick :x)"))))
    (t/is (str/includes?
           (:content (support/eval! env "(help \"user/pick :x\")"))
           "defmethod ([_])"))))

(t/deftest test-save-refusals-name-the-problem
  (let [env (support/eval-ctx)]
    (support/eval! env "(defn loose [] :ok)")
    (t/is (str/includes? (:content (support/eval! env "(save 'loose)"))
                         "save needs a docstring for user/loose"))
    (t/is (str/includes? (:content (support/eval! env "(save 'nope \"Doc.\")"))
                         "no session-only definition named user/nope"))
    (support/eval! env "(save 'loose \"Doc.\")")
    (t/is (str/includes? (:content (support/eval! env "(save 'loose \"Doc.\")"))
                         "user/loose is already saved; redefine it with a docstring to update the file"))
    (support/eval! env "(defmulti pick identity) (defmethod pick :x [_] :x)")
    (t/is (str/includes? (:content (support/eval! env "(save \"user/pick :x\")"))
                         "is a defmethod; keep its multimethod first"))
    (support/eval! env "(save 'user/pick \"Pick.\") (save \"user/pick :x\")")
    (t/is (str/includes? (:content (support/eval! env "(save \"user/pick :x\")"))
                         "redefine the method to update its file"))
    (support/eval! env "(ns ext.license) (defn custom \"Doc.\" [] :ok)")
    (t/is (str/includes? (:content (support/eval! env "(save 'ext.license/custom \"Doc.\")"))
                         "is an extension definition; extensions stay live-only"))))

(t/deftest test-an-error-names-the-failing-form
  (let [env (support/eval-ctx)
        result (support/eval! env "(+ 1 2) (inc \"a\")")]
    (t/is (:is-error result))
    (t/is (str/includes? (:content result) "1 => 3"))
    (t/is (str/includes? (:content result) "ERROR in form 2 of 2"))
    (t/is (str/includes? (:content result) "form 1 evaluated and stands"))
    (t/is (str/includes? (:content result) "ClassCastException"))))

(t/deftest test-a-truncated-result-can-be-read
  (let [env (support/eval-ctx)
        result (support/eval! env "(apply str (repeat 20000 \"x\"))")]
    (t/is (str/includes? (:content result) "output truncated"))
    (t/is (str/includes? (:content result) "(result 1 :offset 0)"))
    (t/is (str/includes?
           (:content (support/eval! env "(eval/result 1 :offset 0 :limit 20)"))
           "content"))
    (let [listed (:content (support/eval! env "(eval/result)"))]
      (t/is (str/includes? listed ":id 1"))
      (t/is (str/includes? listed ":lines 1")
            "the one-line result is counted as one line")
      (t/is (not (str/includes? listed ":id 2"))
            "result reads do not enter the ring"))
    (t/is (str/includes? (:content (support/eval! env "(eval/result :last)"))
                         "content"))))

(t/deftest test-help-index-is-flat-and-live
  (let [env (support/eval-ctx)
        text (:content (support/eval! env "(help)"))]
    (t/is (str/includes? text "read ([path] [path {:keys [offset"))
    (t/is (str/includes? text
                         " — Read a file, a line range, or its last lines."))
    (t/is (not (str/includes? text "Read PATH as text; OPTS"))
          "an explicit :summary replaces the long docstring's first sentence")
    (t/is (str/includes? text "write ([path content])"))
    (t/is (str/includes? text "edit ([path old-text"))
    (t/is (not (str/includes? text "Topics:")))
    (t/is (str/includes? text "(help :surface)"))
    (t/is (str/includes? text "Library: 0 saved (0 loaded), 0 session-only"))
    (t/is (= text (:content (support/eval! env "(help)")))
          "the index is deterministic")))

(t/deftest test-help-explains-results
  (let [env (support/eval-ctx)
        text (:content (support/eval! env "(help 'result)"))]
    (t/is (str/includes? text "result verb"))
    (t/is (str/includes? text ":last"))
    (t/is (str/includes? text "not stored"))))

(t/deftest test-two-services-are-two-agents
  (let [a (support/eval-ctx)
        b (support/eval-ctx)]
    (t/is (str/starts-with? (:content (support/eval! a "(def only-a \"Only A.\" 1) only-a"))
                            "1"))
    (t/is (str/includes? (:content (support/eval! a "only-a")) "1"))
    (t/is (= "1" (:content (support/eval! a "only-a"))))
    (t/is (= "false"
             (:content (support/eval! b "(core/emit (some? (resolve 'only-a)))")))
          "a definition from another agent's environment is invisible")))

(t/deftest test-a-new-session-loads-the-shared-library
  (let [env (support/eval-ctx)
        other (session/create-session (test-tmp/temp-dir! "eval-other-")
                                      {:cwd (:cwd env)})]
    (t/is (str/starts-with? (:content (support/eval! env "(def session-only \"Session.\" 1) session-only"))
                            "1"))
    (t/is (= "2"
             (support/script-content
              ((:eval! (:service env))
               {:code "(+ session-only 1)"
                :session other
                :cwd (:cwd env)
                :limits (script/resolve-limits nil)})))
          "a new session builds its environment from the library roots")))

(t/deftest test-a-definition-is-not-visible-to-codemode
  (let [env (support/eval-ctx)]
    (support/eval! env "(def library-only \"Library only.\" 1)")
    (let [r (support/call-tool env "codemode" {:code "(core/emit (some? (resolve 'library-only)))"})]
      (t/is (not (:is-error r)) (:content r))
      (t/is (= "false" (:content r))
            "codemode keeps its fresh-context contract"))))

(t/deftest test-eval-strings-side-channel
  (let [env (support/eval-ctx)
        path "strings-test.py"
        content "pattern = r\"\\s+\"\n"]
    (let [result (support/eval! env (str "(write " (pr-str path) " ($ \"file\"))")
                                {:strings {"file" content}})]
      (t/is (not (:is-error result)) (:content result))
      (t/is (= content (slurp (str (fs/path (:cwd env) path))))))
    (let [result (support/eval! env "($ \"missing\")"
                                {:strings {"present" "x"}})]
      (t/is (:is-error result))
      (t/is (str/includes? (:content result) "no strings entry named")))
    (let [result (support/eval! env "($ \"x\")")]
      (t/is (:is-error result))
      (t/is (str/includes? (:content result) "carried no strings")))))

(t/deftest test-the-eval-tool-passes-strings
  (let [env (support/eval-ctx)
        path "tool-strings.py"
        content "pattern = r\"\\s+\"\n"]
    ;; The second map is what JSON decoding produces: keyword object keys.
    (doseq [strings [{"file" content}
                     {:file content}]]
      (let [result (support/call-tool env "eval"
                                      {:code (str "(write " (pr-str path) " ($ \"file\"))")
                                       :strings strings})]
        (t/is (not (:is-error result)) (:content result))
        (t/is (= content (slurp (str (fs/path (:cwd env) path)))))))))

(t/deftest test-the-eval-tool-declares-strings
  (let [params (:parameters eval-tool/definition)]
    (t/is (contains? (get-in params [:properties]) "strings"))
    (t/is (= {:type "string"}
             (get-in params [:properties "strings" :additionalProperties])))))

(t/deftest test-the-eval-prompt-covers-batching-and-work
  (t/is (str/includes? (:description eval-tool/definition)
                       "Persistent Babashka/Clojure SCI REPL"))
  (t/is (str/includes? (:description eval-tool/definition) "definitions persist"))
  (t/is (str/includes? (:description eval-tool/definition) "(emit v)"))
  (t/is (str/includes? (:description eval-tool/definition) "(grep"))
  (t/is (str/includes? (:description eval-tool/definition) "(fetch"))
  (t/is (str/includes? (:description eval-tool/definition) "(help)"))
  (t/is (str/includes? (:description eval-tool/definition) "(help 'name)"))
  (t/is (str/includes? (:description eval-tool/definition) "(help \"query\")"))
  (t/is (str/includes? (:description eval-tool/definition) "(help :surface)"))
  (t/is (str/includes? (:description eval-tool/definition) "(help :source-id)"))
  (t/is (str/includes? (:description eval-tool/definition) "expands a mounted source catalog"))
  (t/is (str/includes? (:description eval-tool/definition) "strings"))
  (t/is (str/includes? (:description eval-tool/definition) "($ \"name\")"))
  (t/is (str/includes? (:prompt-snippet eval-tool/definition)
                       "Batch reads and (bash \"cmd\" {:timeout N})"))
  (t/is (str/includes? (:prompt-snippet eval-tool/definition)
                       "definitions persist"))
  (t/is (str/includes? (:prompt-snippet eval-tool/definition) "(help :source-id)"))
  (t/is (str/includes? (:prompt-snippet eval-tool/definition) "source catalog"))
  (let [guidelines (str/join "\n" (:prompt-guidelines eval-tool/definition))]
    (t/is (str/includes? guidelines "Use eval for Clojure"))
    (t/is (str/includes? guidelines "definitions persist"))
    (t/is (str/includes? guidelines "Discover verbs with (help)"))
    (t/is (str/includes? guidelines "(help \"query\")"))
    (t/is (str/includes? guidelines "(help :surface)"))
    (t/is (str/includes? guidelines "(help :source-id)"))
    (t/is (str/includes? guidelines "the index names each mounted source once"))
    (t/is (str/includes? guidelines "expand its catalog with (help :source-id)"))
    (t/is (str/includes? guidelines "(help :mcp)"))
    (t/is (str/includes? guidelines "(bash \"cmd1 && cmd2\""))
    (t/is (str/includes? guidelines "(p/sh \"cmd\" \"arg\""))
    (t/is (str/includes? guidelines "Batch one phase per call"))
    (t/is (str/includes? guidelines "not one call per file"))
    (t/is (str/includes? (:description eval-tool/definition) "(bash \"cmd\" {:timeout N})"))
    (t/is (str/includes? guidelines "(emit-image path)"))))

(t/deftest test-eval-always-starts-in-user
  (let [env (support/eval-ctx)]
    (t/is (str/starts-with? (:content (support/eval! env "(ns demo) (def x \"X.\" 41) x"))
                            "41")
          "a namespace change holds inside the call")
    (t/is (str/includes? (:content (support/eval! env "x"))
                         "Unable to resolve symbol: x")
          "the next call starts in user")
    (support/eval! env "(def x \"X.\" 41)")
    (t/is (= "42" (:content (support/eval! env "(+ x 1)")))
          "user definitions persist")))

(t/deftest test-the-tool-uses-the-agents-service
  (let [env (support/eval-ctx)]
    (t/is (str/starts-with? (:content (support/call-tool env "eval"
                                                         {:code "(def via-tool \"Via tool.\" 9) via-tool"}))
                            "9"))
    (t/is (= "10" (:content (support/call-tool env "eval" {:code "(+ via-tool 1)"}))))))

(t/deftest test-a-multi-form-call-reports-each-form-value
  (let [env (support/eval-ctx)]
    (t/is (= "1 => 3\n7"
             (:content (support/eval! env "(+ 1 2)\n(+ 3 4)"))))
    (t/is (= "3" (:content (support/eval! env "(+ 1 2)")))
          "a single form keeps the final-value rule")
    (let [r (support/eval! env "(+ 1 2)\n(apply str (repeat 1000 \"x\"))")]
      (t/is (not (:is-error r)) (:content r))
      (t/is (str/includes? (:content r) "1 => 3"))
      (t/is (str/includes? (:content r) (apply str (repeat 1000 "x")))
            "a multi-form result keeps the last value in full"))
    (t/is (= ":a\n3" (:content (support/eval! env "(emit :a)\n(+ 1 2)")))
          "emitted text stays with its form")
    (t/is (= ":a\n:b" (:content (support/eval! env "(do (emit :a) :b)")))
          "emitted text precedes a single form's value")
    (t/is (= ":a\n:b\n:c" (:content (support/eval! env "(do (emit :a) (emit :b) :c)")))
          "multiple emits stay before the form's value")
    (t/is (= ":a\n:b" (:content (support/eval! env "(emit :a :b)")))
          "emit accepts several values")
    (t/is (= ":a\n2 => 3\n:b\n7"
             (:content (support/eval! env "(emit :a)\n(+ 1 2)\n(emit :b)\n(+ 3 4)")))
          "each form's emitted text stays with its value")
    (let [r (support/eval! env "(emit :a)\n(throw (ex-info \"boom\" {}))")]
      (t/is (:is-error r))
      (t/is (str/includes? (:content r) ":a"))
      (t/is (str/includes? (:content r) "ERROR")))
    (let [r (support/eval! env "(defn f \"F.\" [] 1)\n(+ 1 2)")]
      (t/is (not (:is-error r)))
      (t/is (str/starts-with? (:content r) "3"))
      (t/is (str/includes? (:content r) "[eval: defined user/f")))
    (let [r (support/eval! env "(+ 1 2)\n(throw (ex-info \"boom\" {}))\n(+ 3 4)")]
      (t/is (:is-error r))
      (t/is (str/includes? (:content r) "1 => 3"))
      (t/is (str/includes? (:content r) "ERROR in form 2 of 3")))))

(t/deftest test-an-eval-batch-runs-sequentially-when-it-defines
  ;; Regression: a later call can read a definition an earlier call made —
  ;; persisted or live-only — so a batch containing a definition must take the
  ;; sequential path. A definition-free call keeps the default parallel path.
  (t/is (nil? (:execution-mode eval-tool/definition))
        "eval keeps the loop's default execution mode")
  (t/is (= :eval (:serial-group eval-tool/definition))
        "eval calls queue in source order inside a parallel batch")
  (t/is (tool-exec/has-sequential-tool-call?
         [{:name "eval" :arguments {"code" "(defn f \"F.\" [] 1)"}}]
         {"eval" eval-tool/definition})
        "a documented verb definition makes the whole batch sequential")
  (t/is (tool-exec/has-sequential-tool-call?
         [{:name "eval" :arguments {"code" "(def live-only 1)"}}]
         {"eval" eval-tool/definition})
        "a live-only definition makes the whole batch sequential too")
  (t/is (tool-exec/has-sequential-tool-call?
         [{:name "eval" :arguments {"code" "(defn f [] 1)"}}]
         {"eval" eval-tool/definition})
        "an undocumented defn is live-only and still sequential")
  (t/is (not (tool-exec/has-sequential-tool-call?
              [{:name "eval" :arguments {"code" "(+ 1 2)"}}]
              {"eval" eval-tool/definition}))
        "a definition-free eval call stays parallel")
  (t/is (not (tool-exec/has-sequential-tool-call?
              [{:name "eval" :arguments {"code" "[def x 1]"}}]
              {"eval" eval-tool/definition}))
        "a top-level vector is data, not a definition")
  (t/is (not (tool-exec/has-sequential-tool-call?
              [{:name "eval" :arguments {"code" "[defn f \"F.\" [] 1]"}}]
              {"eval" eval-tool/definition}))
        "a vector spelling a documented definition is still data")
  (t/is (not (tool-exec/has-sequential-tool-call?
              [{:name "eval" :arguments {"code" "(defn broken"}}]
              {"eval" eval-tool/definition}))
        "unreadable code stays parallel and fails when the tool runs")
  (t/is (not (tool-exec/has-sequential-tool-call?
              [{:name "eval" :arguments {"code" "(def x 1)"}}]
              {}))
        "an undeclared call cannot change the batch mode"))

(t/deftest test-a-top-level-vector-is-not-a-definition
  (t/is (not (eval-defs/defines? "[def x 1]")))
  (t/is (not (eval-defs/defines? "[defn f \"F.\" [] 1]")))
  (t/is (empty? (:defs (eval-defs/parse "[def x 1]" "user"))))
  (t/is (= "user" (:ns (eval-defs/parse "[ns demo] (def x 1)" "user")))
        "a vector is not an ns form")
  (t/is (= "user"
           (:ns (first (:defs (eval-defs/parse "[ns demo] (def x 1)" "user")))))
        "a real definition after vector data keeps the caller's namespace")
  (t/is (nil? (:ns-form (eval-defs/split-ns "[ns demo] (def x 1)")))
        "a vector is not an ns form")
  (t/is (= "(ns demo)" (:ns-form (eval-defs/split-ns "(ns demo) (def x 1)")))))

(t/deftest test-the-tool-prompt-covers-core-work-and-batching
  (let [{:keys [description prompt-snippet prompt-guidelines]} eval-tool/definition
        text (str description "\n" prompt-snippet "\n"
                  (str/join "\n" prompt-guidelines))]
    (t/is (str/includes? text "SCI"))
    (t/is (str/includes? text "Clojure"))
    (t/is (str/includes? text "Babashka"))
    (t/is (str/includes? text "(read \"p\" {:offset 1 :limit N :footer false :tail N})"))
    (t/is (str/includes? text "(write \"p\" text)"))
    (t/is (str/includes? text "(edit \"p\" old new)"))
    (t/is (str/includes? text "(edit \"p\" pairs)"))
    (t/is (str/includes? text "(bash \"cmd\" {:timeout N})"))
    (t/is (str/includes? text "(bash \"cmd\" {:timeout N})"))
    (t/is (str/includes? text "(glob \"p\")"))
    (t/is (str/includes? text "lists files and dirs (dirs end with /)"))
    (t/is (str/includes? text "(grep \"p\")"))
    (t/is (str/includes? text "(fetch \"url\" {:as :json})"))
    (t/is (str/includes? text "(emit v)"))
    (t/is (str/includes? text "(help)"))
    (t/is (str/includes? text "Discover verbs with (help)"))
    (t/is (str/includes? text "(help 'name)"))
    (t/is (str/includes? text "(help \"query\")"))
    (t/is (str/includes? text "(help :surface)"))
    (t/is (str/includes? text "(help :source-id)"))
    (t/is (str/includes? text "Persistent Babashka/Clojure SCI REPL"))
    (t/is (str/includes? text "definitions persist"))
    (t/is (str/includes? text "saved to the eval library"))
    (t/is (str/includes? text "Batch one phase per call"))
    (t/is (str/includes? text "not one call per file"))
    (t/is (str/includes? text "Values are returned"))
    (t/is (not (str/includes? text "spawn")))
    (t/is (not (str/includes? text "pmap")))
    (t/is (str/includes? text "(1-based)"))
    (t/is (str/includes? text "strings"))
    (t/is (str/includes? text "($ \"name\")"))
    (t/is (str/includes? (str/lower-case text) "tools: none"))
    (t/is (str/includes? (str/lower-case text) "use codemode"))
    (t/is (not (str/includes? text "Jolt")))
    (t/is (not (str/includes? text "JVM")))))

(t/deftest test-core-verbs-are-referred-unqualified
  (let [env (support/eval-ctx)
        cwd (:cwd env)]
    (spit (str (fs/path cwd "note.txt")) "bare")
    (t/is (= ":ok" (:content (support/eval! env "(emit :ok)"))))
    (t/is (= "bare" (:content (support/eval! env "(read \"note.txt\")"))))
    (spit (str (fs/path cwd "lines.txt")) "one\ntwo\nthree\n")
    (t/is (str/includes? (:content (support/eval! env "(read \"lines.txt\" {:offset 2 :limit 1})")) "two"))
    (t/is (= "true"
             (:content (support/eval! env
                                      "(let [r (read \"lines.txt\" {:offset 2 :limit 2 :as :lines})] (and (= 2 (:start r)) (= 3 (:end r)) (false? (:truncated? r)) (= [{:n 2 :text \"two\"} {:n 3 :text \"three\"}] (:lines r))))")))
          "the read verb folds read-lines in as :as :lines")
    (t/is (= "two\nthree" (:content (support/eval! env "(read \"lines.txt\" {:start 2 :end 3})")))
          "an inclusive start/end range is quiet by default")
    (t/is (str/includes? (:content (support/eval! env "(read \"lines.txt\" {:start 2 :end 3 :footer true})"))
                         "more line")
          ":footer true restores the continuation hint")
    (t/is (= "true"
             (:content (support/eval! env
                                      "(let [r (read \"lines.txt\" {:start 2 :end 3 :as :lines})] (and (= 2 (:start r)) (= 3 (:end r)) (= [{:n 2 :text \"two\"} {:n 3 :text \"three\"}] (:lines r)) (false? (:truncated? r))))")))
          "start/end also feeds the numbered map")
    (t/is (:is-error (support/eval! env "(read \"lines.txt\" {:start 2 :end 1})"))
          "an inverted range is an error")
    (support/eval! env "(write \"out.txt\" \"alpha\")")
    (support/eval! env "(edit \"out.txt\" \"alpha\" \"beta\")")
    (t/is (= "beta" (slurp (str (fs/path cwd "out.txt")))))
    (t/is (= "bare-bash"
             (:content (support/eval! env "(:out (p/sh \"printf\" \"bare-bash\" {:out :string}))"))))
    (t/is (= "true" (:content (support/eval! env "(nil? (resolve 'sh))")))
          "sh is not part of the unqualified core surface")
    (t/is (= ":spawned"
             (:content (support/eval! env "@(spawn (fn [] (emit :spawned)))"))))
    (t/is (= "true"
             (:content (support/eval! env
                                      "(and (nil? (resolve 'read-many)) (nil? (resolve 'bash-many)))")))
          "the batch variants are gone from the core surface")))

(t/deftest test-native-batching
  (let [env (support/eval-ctx)
        cwd (:cwd env)]
    (spit (str (fs/path cwd "a.txt")) "alpha")
    (spit (str (fs/path cwd "b.txt")) "beta")
    (let [r (:content (support/eval! env
                                     "(let [a (read \"a.txt\") b (read \"b.txt\")] (emit {:a a :b b}))"))]
      (t/is (str/includes? r ":a \"alpha\"") r)
      (t/is (str/includes? r ":b \"beta\"") r))
    (let [r (:content (support/eval! env "(:out (p/sh \"sh\" \"-c\" \"printf one && printf two\" {:out :string}))"))]
      (t/is (str/includes? r "one") r)
      (t/is (str/includes? r "two") r))))

(t/deftest test-a-nonzero-process-exit-is-a-result
  (let [env (support/eval-ctx)
        result (support/eval! env "(:exit (p/sh \"sh\" \"-c\" \"exit 3\" {:out :string :err :string :continue true}))")]
    (t/is (= "3" (:content result)))))

(t/deftest test-bash-is-enabled-in-eval
  (let [env (support/eval-ctx)]
    (t/is (= "hi" (:content (support/eval! env "(bash \"printf hi\")"))))
    (t/is (= "hi" (:content (support/eval! env "(:out (p/sh \"printf\" \"hi\" {:out :string}))"))))))

(t/deftest test-host-objects-render-as-data
  (let [env (support/eval-ctx)
        cwd (:cwd env)]
    (spit (str (fs/path cwd "three.txt")) "abc")
    (let [r (:content (support/eval! env "(emit (fs/list-dir (cwd)))"))]
      (t/is (not (str/includes? r "#object[")) r)
      (t/is (str/includes? r "three.txt") r))
    (let [r (:content (support/eval! env "(emit (p/sh \"printf\" \"hi\" {:out :string :err :string}))"))]
      (t/is (not (str/includes? r "#object[")) r)
      (t/is (str/includes? r ":exit 0") r)
      (t/is (not (str/includes? r ":proc")) r)
      (t/is (not (str/includes? r ":in")) r))
    (let [r (:content (support/eval! env "(emit (fs/read-all-bytes (str (fs/path (cwd) \"three.txt\"))))"))]
      (t/is (str/includes? r "<3 bytes>") r))))

(t/deftest test-the-tool-schema-has-no-drop-or-scope
  (let [params (:parameters eval-tool/definition)]
    (t/is (= ["code"] (:required params)))
    (t/is (nil? (get-in params [:properties "drop"])))
    (t/is (nil? (get-in params [:properties "scope"])))
    (t/is (not (str/includes? (get-in params [:properties "code" :description])
                              "Omit only when dropping")))))

(t/deftest test-codemode-and-eval-prompts-are-distinct
  (let [env (support/eval-ctx)
        codemode (tools/get-tool (:tools env) "codemode")]
    (t/is (not= (:prompt-snippet codemode) (:prompt-snippet eval-tool/definition)))
    (t/is (not= (:description codemode) (:description eval-tool/definition)))
    (t/is (str/includes? (:description codemode) "Fresh"))
    (t/is (str/includes? (:description codemode) "definitions do not persist"))
    (t/is (str/includes? (:description eval-tool/definition) "Persistent"))
    (t/is (str/includes? (:description eval-tool/definition) "definitions persist"))
    (t/is (not (str/includes? (:description codemode) script/core-summary)))
    (t/is (not (str/includes? (:description eval-tool/definition) script/core-summary)))))

(t/deftest test-the-tool-reports-a-missing-service
  (let [{:keys [tools]} (tu/tool-ctx)
        r (tools/execute-tool tools "eval" {:code "1"} {})]
    (t/is (:is-error r))
    (t/is (str/includes? (:content r) ":eval service"))))

(t/deftest test-the-tool-passes-the-output-budget
  (let [env (support/eval-ctx)
        r (support/call-tool env "eval"
                             {:code "(apply str (repeat 100 \"x\"))"
                              :max-output-bytes 20})]
    (t/is (not (:is-error r)) (:content r))
    (t/is (= :bytes (get-in r [:truncation :truncated-by])))
    (t/is (= 20 (get-in r [:truncation :max-bytes])))
    (t/is (true? (get-in r [:truncation :last-line-partial])))
    (t/is (= 20 (get-in r [:truncation :output-bytes])))
    (t/is (= 100 (get-in r [:truncation :last-line-bytes])))
    (t/is (str/includes? (:content r)
                         "showing last 20B of line 1 (line is 100B)"))))

(t/deftest ^:slow test-the-tool-passes-the-timeout
  (let [env (support/eval-ctx)
        r (support/call-tool env "eval"
                             {:code "(loop [] (recur))" :timeout 0.1})]
    (t/is (:is-error r))
    (t/is (= :timeout (get-in r [:details :error])))
    (t/is (= 0.1 (get-in r [:details :timeout])))))

(t/deftest ^:slow test-cancel-ends-a-host-blocked-call-with-a-deadline
  ;; The eval tool shares the script layer's cancellation wait: Escape during
  ;; host-blocked code ends the call after the grace, not at the model's
  ;; timeout. The codemode test covers the same plumbing on the other tool.
  (let [env (support/eval-ctx)
        signal (atom false)
        started (concurrent/monotonic-ms)
        f (future (support/call-tool env "eval"
                                     {:code "(core/sleep 5000)" :timeout 10}
                                     {:signal signal}))]
    (Thread/sleep 100)
    (reset! signal true)
    (let [r (deref f 7000 ::timeout)]
      (t/is (not= ::timeout r) "the call returns on Escape, not at the deadline")
      (t/is (< (- (concurrent/monotonic-ms) started) 4000)
            "abandoned after the grace, well before the 10s deadline")
      (t/is (= :aborted (get-in r [:details :error]))))))

(t/deftest ^:slow test-a-parallel-call-waits-and-starts-its-clock-after-the-lock
  (let [env (support/eval-ctx)
        {:keys [service session cwd]} env
        marker (str (fs/path cwd "started.txt"))
        first-call (future
                     ((:eval! service)
                      {:code "(spit \"started.txt\" \"1\") (core/sleep 300) :first"
                       :session session :cwd cwd
                       :limits (script/resolve-limits nil)}))
        _ (t/is (loop [n 0]
                  (cond (fs/exists? marker) true
                        (> n 200) false
                        :else (do (Thread/sleep 10) (recur (inc n))))))
        second-call ((:eval! service)
                     {:code ":second" :session session :cwd cwd
                      :timeout 0.1 :limits (script/resolve-limits nil)})]
    (t/is (not (:is-error second-call)) (:content second-call))
    (t/is (= ":second" (:content second-call)))
    (t/is (< (get-in second-call [:details :elapsed-ms]) 200)
          "the clock starts after the lock, not while waiting for it")
    (t/is (= ":first" (:content @first-call)))))

(t/deftest test-dispose-stops-the-service
  (let [env (support/eval-ctx)
        service (:service env)]
    ((:dispose! service))
    (t/is (= [[] [] []]
             [((:library service)) ((:sources service)) ((:failures service))]))
    (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"disposed"
                            (support/eval! env "1")))))

(t/deftest test-session-recall-verb-shapes
  (let [env (support/eval-ctx)
        calls (atom [])
        stub (fn [params]
               (swap! calls conj params)
               "RECALL TEXT")]
    (t/is (= "RECALL TEXT"
             (:content (support/eval! env "(session-recall \"auth token\")"
                                      :session-recall stub))))
    (t/is (= "RECALL TEXT"
             (:content (support/eval! env "(core/session-recall {:query \"x\" :scope \"all\"})"
                                      :session-recall stub))))
    (t/is (= "RECALL TEXT"
             (:content (support/eval! env "(session-recall \"x\" :page 2)"
                                      :session-recall stub))))
    (t/is (= [{:query "auth token"}
              {:query "x" :scope "all"}
              {:query "x" :page 2}]
             @calls))))

(t/deftest test-session-recall-verb-uses-the-live-session
  (let [env (support/eval-ctx)
        sess (:session env)]
    (session/append-entry sess {:role :user
                                :content [{:type :text :text "auth token decision"}]})
    (session/append-entry sess {:role :assistant
                                :content [{:type :text :text "then later work"}]})
    (let [result (support/call-tool
                  env "eval" {:code "(session-recall {:range \"[0, 0]\"})"}
                  {:ctx {:srce-ctx (:ctx env)
                         :cwd (:cwd env)
                         :session-record sess}})]
      (t/is (not (:is-error result)) (:content result))
      (t/is (str/includes? (:content result) "auth token decision")))))
