(ns kmet.app.test-eval-interface
  "The eval interface: `:doc`/`:arglists` extraction from a defining form,
   the service's describe reader for library and source entries, and the
   model-facing help contract."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :as t]
            [kmet.app.eval.definitions :as defs]
            [kmet.app.eval.files :as eval-files]
            [kmet.app.test-eval-support :as support]
            [kmet.app.tools.registry :as tools]))

(defn- records [code]
  (:defs (defs/parse code "user")))

(defn- record-for [code name]
  (first (filter #(= name (:name %)) (records code))))

(defn- interface-of [code name]
  (select-keys (record-for code name) [:doc :arglists]))

(defn- eval-text [env code]
  (:content (support/eval! env code)))

(defn- register! [env id sources-fn]
  (tools/register-eval-source! (:tools env) id sources-fn
                               {:owner [:test :eval-interface id]}))

(t/deftest test-definition-prose
  (t/is (= "why\nhow"
           (defs/definition-prose
             "(defn f \"Doc.\"\n  ;; why\n  ;; how\n  [x] x)")))
  (t/is (= "why"
           (defs/definition-prose
             "(defn f \"Line one.\nLine two.\"\n  ;; why\n  [x] x)"))
        "a multi-line docstring does not shift the scan")
  (t/is (nil? (defs/definition-prose
                "(defn f \"Doc.\"\n\n  ;; why\n  [x] x)"))
        "a blank line ends the prose")
  (t/is (nil? (defs/definition-prose "(defn f [x] x)")))
  (t/is (nil? (defs/definition-prose "(def f \"Doc.\" 1)"))))

(t/deftest test-docstring-attr-map-and-symbol-metadata
  (t/is (= {:doc nil :arglists '([x])}
           (interface-of "(defn f [x] x)" "user/f")))
  (t/is (= {:doc "Doc." :arglists '([x])}
           (interface-of "(defn f \"Doc.\" [x] x)" "user/f")))
  (t/is (= {:doc "Attr." :arglists '([x])}
           (interface-of "(defn f {:doc \"Attr.\"} [x] x)" "user/f")))
  (t/is (= {:doc "Sym." :arglists '([x])}
           (interface-of "(defn ^{:doc \"Sym.\"} f [x] x)" "user/f")))
  (t/is (= {:doc "Doc." :arglists '([x])}
           (interface-of "(defn f \"Doc.\" {:added \"1.0\"} [x] x)" "user/f")))
  (t/is (= {:doc "Sym." :arglists '([x])}
           (interface-of "(defn ^{:doc \"Sym.\"} f {:doc 42} [x] x)" "user/f"))
        "a non-string attr-map :doc does not hide the name metadata"))

(t/deftest test-multi-arity-and-trailing-attr-map
  (t/is (= {:doc nil :arglists '([x] [x y])}
           (interface-of "(defn f ([x] x) ([x y] y))" "user/f")))
  (t/is (= {:doc "Trail." :arglists '([x] [x y])}
           (interface-of "(defn f ([x] x) ([x y] y) {:doc \"Trail.\"})" "user/f")))
  (t/is (= {:doc "Macro." :arglists '([x])}
           (interface-of "(defmacro m \"Macro.\" [x] x)" "user/m")))
  (t/is (= {:doc "Private." :arglists '([x])}
           (interface-of "(defn- f \"Private.\" [x] x)" "user/f"))))

(t/deftest test-def-docstring-needs-an-init
  (t/is (= {:doc nil :arglists nil}
           (interface-of "(def x \"value\")" "user/x")))
  (t/is (= {:doc "Doc." :arglists nil}
           (interface-of "(def x \"Doc.\" 1)" "user/x")))
  (t/is (= {:doc "Meta." :arglists nil}
           (interface-of "(def ^{:doc \"Meta.\"} x 1)" "user/x")))
  (t/is (nil? (:doc (record-for "(def config {:doc \"not a docstring\"})"
                                "user/config")))))

(t/deftest test-defmulti-option-map-is-not-an-attr-map
  (t/is (nil? (:doc (record-for "(defmulti d (fn [x] x) :default {:doc \"not a doc\"})"
                                "user/d")))
        "a defmulti option value is not a trailing attr-map"))

(t/deftest test-defmethod-tail-and-declare-names
  (let [method (record-for "(defmethod area :rect [m] :rect)" "user/area :rect")]
    (t/is (= :defmethod (:kind method)))
    (t/is (= '([m]) (:arglists method)))
    (t/is (nil? (:doc method))))
  (let [declared (records "(declare ^{:doc \"First.\"} a b)")]
    (t/is (= "First." (:doc (first (filter #(= "user/a" (:name %)) declared)))))
    (t/is (nil? (:doc (first (filter #(= "user/b" (:name %)) declared)))))))

(t/deftest test-service-describe-returns-the-interface-and-source
  (let [env (support/eval-ctx)
        path (support/library-file env :cwd "user" "report.clj")
        source "(defn report \"Render a report.\" [x] (str x))"
        _ (support/eval! env source)
        described (support/describe-entry env "user/report")]
    (t/is (= {:name "user/report"
              :kind :defn
              :doc "Render a report."
              :arglists '([x])
              :file path
              :scope :cwd
              :source source}
             described))
    (t/is (= described (support/describe-entry env "report"))
          "an unqualified name resolves in the call's final namespace")
    (t/is (str/includes? (eval-text env "(help 'report)") "Render a report."))))

(t/deftest test-help-on-an-unknown-name-is-short
  (let [env (support/eval-ctx)]
    (doseq [code ["(eval/help 'user/nope)" "(eval/help :nope)" "(eval/help \"nope\")"]]
      (let [result (support/eval! env code)]
        (t/is (not (:is-error result)) (:content result))
        (t/is (str/includes? (:content result) "No help for"))
        (t/is (str/includes? (:content result) "Use (help)"))
        (t/is (not (str/includes? (:content result) "Built-in verbs:"))
              "a miss never appends the full index")))
    (let [named (support/eval! env "(help \"read\")")]
      (t/is (not (:is-error named)) (:content named))
      (t/is (str/includes? (:content named) "read verb"))
      (t/is (str/includes? (:content named) "Read PATH as text")))))

(t/deftest test-help-suggests-the-nearest-name-or-source
  (let [env (support/eval-ctx)
        named (support/eval! env "(eval/help \"reed\")")]
    (t/is (not (:is-error named)) (:content named))
    (t/is (str/includes? (:content named) "No help for \"reed\". Did you mean read?")))
  (let [env (support/eval-ctx)]
    (register! env :license (fn [_] {:doc "License helpers"}))
    (support/eval! env "(core/emit :built)")
    (t/is (str/includes? (eval-text env "(eval/help :licens)")
                         "No help for :licens. Did you mean :license?"))))

(t/deftest test-help-exact-canonical-and-display-names
  (let [env (support/eval-ctx)]
    (t/is (= (eval-text env "(help \"core/read\")")
             (eval-text env "(help \"read\")")))
    (t/is (= (eval-text env "(help \"eval/help\")")
             (eval-text env "(help \"help\")")))
    (support/eval! env "(defn help [] :user-help)")
    (t/is (str/includes? (eval-text env "(eval/help \"help\")") "help defn"))
    (t/is (str/includes? (eval-text env "(eval/help 'eval/help)")
                         "help verb ([] [what] [what key]) (built-in)")
          "eval/help survives a user definition shadowing bare help")))

(t/deftest test-help-search-finds-summaries-docstrings-and-arglists
  (let [env (support/eval-ctx)]
    (t/is (str/includes? (eval-text env "(help \"offset\")") "read"))
    (t/is (str/includes? (eval-text env "(help \"replace\")") "edit"))
    (let [text (eval-text env "(help \"offset\")")]
      (t/is (<= (count (filter #(str/starts-with? % "- ")
                               (str/split-lines text)))
                5)
            "the query prints at most five hits"))
    (register! env :needle
               (fn [_]
                 {:doc "Needle helpers"
                  :ns {'ext.needle
                       {'probe (with-meta (fn [] :probe)
                                 {:doc "Probe."
                                  :arglists '([x])
                                  :source "(str \"needle-source\")"})}}}))
    (t/is (not (str/includes? (eval-text env "(help \"needle-source\")") "probe"))
          "help never searches raw source text")
    (support/eval! env "(defn read [] :shadow)")
    (t/is (str/includes? (eval-text env "(help \"offset\")") "read")
          "a shadowed built-in still matches a query only it answers")))

(t/deftest test-help-named-fields
  (let [env (support/eval-ctx)
        path (support/library-file env :cwd "user" "foo.clj")
        _ (support/eval! env "(defn foo \"Foo.\" [x] x)")]
    (t/is (= path (eval-text env "(help 'foo :file)")))
    (t/is (str/includes? (eval-text env "(help 'foo :source)") "(defn foo"))
    (t/is (= "read has no file: it is a built-in verb."
             (eval-text env "(help 'read :file)")))
    (t/is (= "Use (help 'name :file) or (help 'name :source)."
             (eval-text env "(help 'foo :doc)")))
    (register! env :license
               (fn [_] {:ns {'ext.license {'add! (fn [_] :added)}}}))
    (t/is (= "license/add! has no file: it is a source verb."
             (eval-text env "(help 'license/add! :file)")))
    (with-redefs [eval-files/write-definition!
                  (fn [& _] (throw (ex-info "disk full" {:type :test})))]
      (support/eval! env "(defn lost \"Lost.\" [] 1)"))
    (t/is (= "lost has no file: its live definition is not written."
             (eval-text env "(help 'lost :file)")))))

(t/deftest test-help-surface-absorbs-the-core-prose
  (let [env (support/eval-ctx)
        text (eval-text env "(help :surface)")]
    (t/is (str/includes? text "Ownership: define in user"))
    (t/is (str/includes? text "bash runs a command"))
    (t/is (str/includes? text "(p/sh"))
    (t/is (str/includes? text "Read a long file in ranges"))
    (t/is (str/includes? text "(ns-interns 'ns)"))
    (t/is (not (str/includes? text "ns-publics")))
    (t/is (not (str/includes? text "(describe 'name)")))
    (t/is (not (str/includes? text "(index \"text\")")))
    (when (try (require 'cheshire.core) true (catch Throwable _ false))
      (t/is (str/includes? text "cheshire")
            "the surface names a host-bundled library the sandbox copied"))
    (t/is (= "false" (eval-text env "(some? (resolve 'surface))")))))

(t/deftest test-help-carries-the-persistence-and-result-contracts
  (let [env (support/eval-ctx)]
    (doseq [[name fragments]
            [['save ["redefinition" "live-only" "status map"]]
             ['forget ["failed" "sibling" "status map"]]
             ['result ["ring" "not stored" "truncated"]]
             ['emit ["stdout" "bounded"]]]]
      (let [text (eval-text env (str "(help '" name ")"))]
        (doseq [fragment fragments]
          (t/is (str/includes? text fragment)
                (str name " help names " fragment)))))))

(t/deftest test-help-shows-definition-prose
  (let [env (support/eval-ctx)]
    (support/eval! env "(defn documented \"Doc.\"\n  ;; Why it exists.\n  ;; How to use it.\n  [x] x)")
    (let [help (eval-text env "(eval/help 'documented)")]
      (t/is (str/includes? help
                           "prose:\n    Why it exists.\n    How to use it."))
      (t/is (not (str/includes? help "(defn documented"))
            "help still points at the source instead of dumping it"))))

(t/deftest test-help-omits-the-definition-file
  (let [env (support/eval-ctx)]
    (support/eval! env "(def plain 1)")
    (let [help (eval-text env "(help 'plain)")]
      (t/is (str/includes? help "plain def (cwd)"))
      (t/is (str/includes? help "doc: (no docstring)"))
      (t/is (not (str/includes? help "plain.clj"))))))

(t/deftest test-source-verbs-carry-their-interface
  (let [env (support/eval-ctx)]
    (register! env :license
               (fn [_]
                 {:doc "License helpers"
                  :ns {'ext.license {'add! (with-meta
                                             (fn [_] :added)
                                             {:doc "Add a header."
                                              :arglists '([path])
                                              :source "(fn [path] ...)"})
                                     'doc-only (with-meta
                                                 (fn [] :doc-only)
                                                 {:doc "Doc only."})
                                     'bare (fn [] :bare)}}
                  :macros {'ext.license {'twice (with-meta
                                                  (fn [_ _ form] (list 'do form form))
                                                  {:doc "Twice."
                                                   :arglists '([form])})}}}))
    (let [described (support/describe-entry env "ext.license/add!")]
      (t/is (= "ext.license/add!" (:name described)))
      (t/is (= :verb (:kind described)))
      (t/is (= '([path]) (:arglists described)))
      (t/is (= "(fn [path] ...)" (:source described)))
      (t/is (= "Add a header." (:doc described)))
      (t/is (nil? (:file described)) "a source verb has no file")
      (t/is (nil? (:scope described)) "a source verb has no scope"))
    (t/is (= "[\"Add a header.\" ([path])]"
             (eval-text env "(core/emit [(-> (meta #'ext.license/add!) :doc) (-> (meta #'ext.license/add!) :arglists)])")))
    (t/is (= :macro (support/describe-entry env "ext.license/twice" :kind)))
    (let [help (eval-text env "(eval/help)")]
      (t/is (str/includes? help "- :license (4 verbs) — (help :license)"))
      (t/is (not (str/includes? help "license/add!"))
            "the index leaves source verbs to the source catalog"))
    (let [help (eval-text env "(eval/help :license)")]
      (t/is (str/includes? help "Eval source license:"))
      (t/is (str/includes? help "License helpers"))
      (t/is (str/includes? help "license/add! ([path]) — Add a header.")))
    (let [help (eval-text env "(eval/help 'license/add!)")]
      (t/is (str/includes? help "license/add! verb ([path]) (source)"))
      (t/is (str/includes? help "doc: Add a header."))
      (t/is (str/includes? help "inspect: (help 'license/add! :source)"))
      (t/is (not (str/includes? help "(fn [path] ...)"))
            "help points at :source instead of dumping it"))
    (let [sources (support/sources env)]
      (t/is (= :license (:id (first sources))))
      (t/is (some #(= "ext.license/add!" (:name %)) (:verbs (first sources)))))))

(t/deftest test-a-namespaced-source-keyword-expands
  (let [env (support/eval-ctx)]
    (register! env :foo/bar
               (fn [_] {:doc "Foo helpers"
                        :ns {'ext.foo.bar {'ping (fn [] :pong)}}}))
    (t/is (str/includes? (eval-text env "(help :foo.bar)")
                         "Eval source foo.bar:"))
    (t/is (= (eval-text env "(help :foo.bar)")
             (eval-text env "(help :foo/bar)")))))

(t/deftest test-an-undocumented-definition-stays-live-only
  (let [env (support/eval-ctx)
        path (support/library-file env :cwd "user" "undocumented.clj")
        result (support/eval! env "(defn undocumented [] 1)")]
    (t/is (not (:is-error result)) (:content result))
    (t/is (str/includes? (:content result)
                         "[eval: defined user/undocumented (cwd; live-only:"))
    (t/is (str/includes? (:content result) "no docstring"))
    (t/is (not (fs/exists? path)))
    (t/is (= "1" (:content (support/eval! env "(undocumented)")))
          "the definition stays live in the session")
    (let [help (eval-text env "(help 'undocumented)")]
      (t/is (str/includes? help "undocumented defn ([]) (cwd)"))
      (t/is (str/includes? help "doc: (no docstring)")))
    (t/is (= "undocumented has no file: its live definition is not written."
             (eval-text env "(help 'undocumented :file)")))
    (let [documented (support/eval! env "(defn documented \"Doc.\" [] 1)")]
      (t/is (not (str/includes? (:content documented) "live only")))
      (t/is (fs/exists? (support/library-file env :cwd "user" "documented.clj"))))))

(t/deftest test-an-undocumented-redefinition-keeps-its-saved-file
  (let [env (support/eval-ctx)
        path (support/library-file env :cwd "user" "kept.clj")
        _ (support/eval! env "(defn kept \"Old.\" [] :old)")
        result (support/eval! env "(defn kept [] :new)")]
    (t/is (not (:is-error result)) (:content result))
    (t/is (str/includes? (:content result) "live-only"))
    (t/is (str/includes? (:content result) "the saved file is unchanged"))
    (t/is (= ":new" (:content (support/eval! env "(kept)")))
          "the redefinition is live")
    (t/is (fs/exists? path))
    (t/is (str/includes? (slurp path) ":old"))
    (t/is (str/includes? (slurp path) "Old."))
    (t/is (not (str/includes? (slurp path) ":new")))
    (t/is (nil? (support/describe-entry env "user/kept" :doc))
          "the live undocumented record has no docstring")
    (t/is (= "Old."
             (:doc (first (filter #(= "user/kept" (:name %))
                                  (support/eval-library env)))))
          "the saved record keeps its docstring")
    (let [restarted (support/restart-service env)]
      (t/is (= ":old"
               (support/script-content
                (support/eval-in! restarted (:session env) (:cwd env) "(kept)")))
            "a restart loads the saved documented version"))
    (let [saved (support/eval! env "(save 'kept \"New.\")")]
      (t/is (not (:is-error saved)) (:content saved))
      (t/is (str/includes? (:content saved) "[eval: defined user/kept"))
      (t/is (str/includes? (slurp path) ":new"))
      (t/is (str/includes? (slurp path) "New.")))
    (let [redefined (support/eval! env "(defn kept \"Newer.\" [] :newest)")]
      (t/is (not (str/includes? (:content redefined) "live only")))
      (t/is (str/includes? (slurp path) ":newest"))
      (t/is (str/includes? (slurp path) "Newer.")))))

(t/deftest test-a-defmethod-is-saved-with-its-documented-multimethod
  (let [env (support/eval-ctx)]
    (support/eval! env "(defmulti area :shape)")
    (support/eval! env "(defmethod area :rect [m] :rect)")
    (t/is (not (fs/exists? (support/library-file env :cwd "user" "area.clj")))
          "an undocumented multimethod stays live-only")
    (t/is (nil? (some #(= "user/area :rect" (:name %)) (support/eval-library env)))
          "its method stays live-only too")
    (let [result (support/eval! env "(defmulti shape \"Shape area.\" :shape)")
          method (support/eval! env "(defmethod shape :rect [m] :rect)")
          entry (first (filter #(= "user/shape :rect" (:name %))
                               (support/eval-library env)))]
      (t/is (not (:is-error result)) (:content result))
      (t/is (not (:is-error method)) (:content method))
      (t/is (str/includes? (:content result) "user/shape (cwd)]"))
      (t/is (str/includes? (:content method) "user/shape :rect (cwd)]"))
      (t/is (fs/exists? (:file entry)))
      (t/is (= "Shape area." (:doc (first (filter #(= "user/shape" (:name %))
                                                  (support/eval-library env)))))))))

(t/deftest test-a-blank-docstring-is-not-documentation
  (let [env (support/eval-ctx)
        path (support/library-file env :cwd "user" "blank.clj")
        result (support/eval! env "(defn blank \"  \" [] 1)")]
    (t/is (str/includes? (:content result) "live-only"))
    (t/is (not (fs/exists? path)))))

(t/deftest test-describe-reports-load-interface-and-help
  (let [env (support/eval-ctx)]
    (support/eval! env "(defn documented \"Doc line.\nMore.\" [x] x)")
    (support/eval! env "(defn undocumented [x] x)")
    (let [described (support/describe-entry env "user/documented")
          help (eval-text env "(help 'documented)")]
      (t/is (= "Doc line.\nMore." (:doc described)))
      (t/is (= '([x]) (:arglists described)))
      (t/is (str/includes? help "doc:\n    Doc line.\n    More.")
            "help shows the whole docstring"))
    (t/is (nil? (support/describe-entry env "user/undocumented" :doc)))))

(t/deftest test-describe-never-reads-a-changed-file
  (let [env (support/eval-ctx)
        path (support/library-file env :cwd "user" "f.clj")
        _ (support/eval! env "(defn f \"Original.\" [] 1)")]
    (spit path "(ns user)\n(defn f \"Changed on disk.\" [] 2)\n")
    (t/is (= "Original." (support/describe-entry env "user/f" :doc)))
    (t/is (not (str/includes? (support/describe-entry env "user/f" :source)
                              "Changed on disk.")))))

(t/deftest test-describe-follows-a-redefinition
  (let [env (support/eval-ctx)]
    (support/eval! env "(defn r \"First.\" [] 1)")
    (support/eval! env "(defn r \"Second.\" [] 2)")
    (t/is (= "Second." (support/describe-entry env "user/r" :doc)))
    (t/is (str/includes? (support/describe-entry env "user/r" :source)
                         "Second."))))

(t/deftest test-describe-defmethod-and-declare
  (let [env (support/eval-ctx)]
    (support/eval! env "(defmulti area :shape) (defmethod area :rect [m] :rect)")
    (t/is (= '([m]) (support/describe-entry env "user/area :rect" :arglists)))
    (t/is (= "(defmethod area :rect [m] :rect)"
             (support/describe-entry env "user/area :rect" :source)))
    (support/eval! env "(declare early late)")
    (t/is (= :declare (support/describe-entry env "user/early" :kind)))
    (t/is (= "(declare early late)"
             (support/describe-entry env "user/late" :source)))))

(t/deftest test-a-failed-redefinition-describes-the-live-record
  (let [env (support/eval-ctx)
        path (support/library-file env :cwd "user" "stable.clj")
        _ (support/eval! env "(defn stable \"Old.\" [] 1)")]
    (with-redefs [eval-files/write-definition!
                  (fn [& _] (throw (ex-info "disk full" {:type :test})))]
      (support/eval! env "(defn stable \"New.\" [] 2)"))
    (t/is (= "New." (support/describe-entry env "user/stable" :doc)))
    (t/is (nil? (support/describe-entry env "user/stable" :file)))
    (support/eval! env "(defn stable \"Kept.\" [] 3)")
    (t/is (= path (support/describe-entry env "user/stable" :file)))
    (t/is (= "Kept." (support/describe-entry env "user/stable" :doc)))))

(t/deftest test-an-errored-call-s-record-is-described-until-dropped
  (let [env (support/eval-ctx)
        result (support/eval! env
                              "(defn boom \"Boom doc.\" [] 1) (throw (ex-info \"boom\" {}))")]
    (t/is (:is-error result))
    (t/is (nil? (support/describe-entry env "user/boom" :file)))
    (t/is (= "Boom doc." (support/describe-entry env "user/boom" :doc)))
    (support/eval! env nil :drop ["user/boom"])
    (t/is (str/includes? (eval-text env "(help 'user/boom)")
                         "No help for user/boom."))))

(t/deftest test-removed-model-verbs-break-saved-definitions
  (let [env (support/eval-ctx)
        path (support/library-file env :cwd "user" "legacy.clj")]
    (fs/create-dirs (fs/parent path))
    (spit path "(ns user)\n(defn legacy \"Legacy.\" [] (library))\n")
    (let [result (support/eval! env "(+ 1 2)")]
      (t/is (str/includes? (:content result) "[eval: load failed"))
      (t/is (str/includes? (:content result)
                           "Unable to resolve symbol: library"))
      (t/is (str/includes? (pr-str (get-in result [:details :failures]))
                           "legacy.clj")))))

(t/deftest test-builtin-help-is-generated-from-factory-metadata
  (let [env (support/eval-ctx)]
    (t/is (str/includes? (eval-text env "(eval/help 'eval/help)")
                         "help verb ([] [what] [what key]) (built-in)"))
    (t/is (str/includes? (eval-text env "(eval/help 'eval/result)")
                         "result verb ([] [id] [id {:keys [offset limit]}]"))
    (t/is (not (str/includes? (eval-text env "(help)") "  library ([])")))))

(t/deftest test-the-clj-source-carries-its-contracts
  (let [env (support/eval-ctx)
        _ (support/register-clj-source! env)]
    (t/is (str/includes? (eval-text env "(eval/help 'clj/nrepl-eval)")
                         "nrepl-eval verb ([{:keys [code port host ns timeout]}]) (source)"))
    (t/is (str/includes? (eval-text env "(eval/help 'clj/replace-sexp)")
                         "match_form"))
    (t/is (str/includes? (eval-text env "(help :clj)") "edit-form"))))

(t/deftest test-bare-help-alias-and-shadowing
  (let [env (support/eval-ctx)]
    (t/is (= (eval-text env "(help)") (eval-text env "(eval/help)")))
    (t/is (= (eval-text env "(help :surface)")
             (eval-text env "(eval/help :surface)")))
    (t/is (= "false" (eval-text env "(some? (resolve 'describe))")))
    (support/eval! env "(defn aliased \"Aliased doc.\" [x] x)")
    (t/is (str/includes? (eval-text env "(help 'aliased)") "Aliased doc."))
    (support/eval! env "(ns demo)")
    (t/is (str/includes? (eval-text env "(help)") "Built-in verbs:"))
    (t/is (str/includes? (eval-text env "(eval/help 'user/aliased)") "defn ([x])"))))

(t/deftest test-source-verbs-carry-parameters-and-keywords
  (let [env (support/eval-ctx)]
    (register! env :mcp
               (fn [_]
                 {:doc "MCP tools"
                  :ns {'ext.mcp {'run_tool (with-meta
                                             (fn [_] :ok)
                                             {:doc "Run a remote tool."
                                              :arglists '([args])
                                              :parameters {:type "object"
                                                           :properties {"query" {:type "string"
                                                                                 :description "Search term"}
                                                                        "limit" {:type "integer"
                                                                                 :default 5}}
                                                           :required ["query"]}
                                              :keywords ["remote" "capture"]})}}}))
    (let [described (support/describe-entry env "ext.mcp/run_tool")]
      (t/is (= "Search term" (get-in described [:parameters :properties "query" :description])))
      (t/is (= ["remote" "capture"] (:keywords described))))
    (let [help (eval-text env "(eval/help 'mcp/run_tool)")]
      (t/is (str/includes? help "mcp/run_tool verb ([args]) (source)"))
      (t/is (str/includes? help "parameters:"))
      (t/is (str/includes? help "query (string, required) — Search term"))
      (t/is (str/includes? help "limit (integer, optional, default: 5)")))
    (t/is (str/includes? (eval-text env "(help \"term\")") "mcp/run_tool")
          "help search reads parameter names and descriptions")
    (t/is (str/includes? (eval-text env "(help \"capture\")") "mcp/run_tool")
          "help search reads source keywords")))

(t/deftest test-string-keyed-source-parameters-render
  (let [env (support/eval-ctx)]
    (register! env :mcp
               (fn [_]
                 {:ns {'ext.mcp {'query_tool
                                 (with-meta
                                   (fn [_] :ok)
                                   {:doc "Query a remote tool."
                                    :arglists '([args])
                                    :parameters {"type" "object"
                                                 "properties" {"query" {"type" "string"
                                                                        "description" "Search term"}}
                                                 "required" ["query"]}})}}}))
    (let [help (eval-text env "(help 'mcp/query_tool)")]
      (t/is (str/includes? help "query (string, required) — Search term")))))
