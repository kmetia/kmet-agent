(ns kmet.tasks.test-changed
  "Tests for the changed-file/require-graph helper behind `bb *-changed`."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [kmet.tasks.changed :as changed]))

(deftest path->ns-mapping
  (testing "src files map to namespaces (underscores become dashes)"
    (is (= 'kmet.app.core (changed/path->ns "modules/app/src/kmet/app/core.clj")))
    (is (= 'kmet.ui.tui.model-selector (changed/path->ns "modules/app/src/kmet/ui/tui/model_selector.clj")))
    (is (= 'kmet.ai.api.openai-completions (changed/path->ns "modules/ai/src/kmet/ai/api/openai_completions.clj")))
    (is (= 'kmet.app.libs.text (changed/path->ns "modules/app/src/kmet/app/libs/text.clj"))))
  (testing "test files map to test namespaces"
    (is (= 'kmet.app.loop.test-turn (changed/path->ns "modules/app/test/kmet/app/loop/test_turn.clj")))
    (is (= 'kmet.app.libs.test-text (changed/path->ns "modules/app/test/kmet/app/libs/test_text.clj"))))
  (testing "task files map through their own root (tasks/, not src/)"
    (is (= 'kmet.tasks.build (changed/path->ns "tasks/kmet/tasks/build.cljc")))
    (is (= 'kmet.tasks.generate-models
           (changed/path->ns "tasks/kmet/tasks/generate_models.clj")))
    (is (= 'kmet.tasks.test-lint (changed/path->ns "test/kmet/tasks/test_lint.clj"))))
  (testing "extension files map to their canonical namespaces"
    (is (= 'kmet.extensions.grep-tool (changed/path->ns "extensions/grep-tool.clj")))
    (is (= 'kmet.extensions.clojure.core
           (changed/path->ns "extensions/clojure/src/kmet/extensions/clojure/core.clj")))
    (is (= 'kmet.app.libs.test-clj-edit
           (changed/path->ns "modules/app/test/kmet/app/libs/test_clj_edit.clj"))))
  (testing "Windows fs/glob separators normalize — the graph keys are /-spelled"
    (is (= 'kmet.ui.tui.model-selector
           (changed/path->ns "modules\\app\\src\\kmet\\ui\\tui\\model_selector.clj")))
    (is (= 'kmet.tasks.test-lint
           (changed/path->ns "test\\kmet\\tasks\\test_lint.clj")))))

(deftest ns-requires-extraction
  (testing "vector entries"
    (is (= '#{kmet.app.loop kmet.ai.models kmet.app.config}
           (changed/ns-requires
            '(ns kmet.app.modes.print
               "doc"
               (:require [kmet.app.loop :as agent]
                         [kmet.ai.models :as models]
                         [kmet.app.config :as cfg]))))))
  (testing "prefix-list entries expand to full namespaces"
    (is (= '#{kmet.host.a kmet.host.b.c kmet.host.d}
           (changed/ns-requires
            '(ns foo (:require (kmet.host [a :as x] [b.c :as y] d)))))))
  (testing "non-kmet requires are ignored, non-ns forms yield nil"
    (is (= '#{} (changed/ns-requires '(ns foo (:require [clojure.string :as str])))))
    (is (nil? (changed/ns-requires '(defn foo [] 1))))))

(deftest affected-test-namespaces
  (testing "a source change reaches direct and transitive test dependents across layers"
    (let [nss (set (changed/affected-test-nss-by '[kmet.ai.models]))]
      (is (contains? nss 'kmet.ai.test-models))
      (is (contains? nss 'kmet.ai.test-provider-composer))
      (is (contains? nss 'kmet.app.test-model-resolver))))
  (testing "a changed source keeps its paired test without a require edge"
    (is (contains? (set (changed/affected-test-nss-by '[kmet.app.modes.print]))
                   'kmet.app.modes.test-print)))
  (testing "an affected source keeps its paired test without a require edge"
    (is (contains? (set (changed/affected-test-nss-by '[kmet.ai.models]))
                   'kmet.app.test-compaction)))
  (testing "changing a test namespace includes itself"
    (let [nss (set (changed/affected-test-nss-by '[kmet.tasks.test-clean]))]
      (is (contains? nss 'kmet.tasks.test-clean))))
  (testing "a -test suffix counts too (kmet.tasks.build-test mirrors its src ns)"
    (let [nss (set (changed/affected-test-nss-by '[kmet.tasks.build]))]
      (is (contains? nss 'kmet.tasks.build-test)))
    (let [nss (set (changed/affected-test-nss-by '[kmet.tasks.build-jolt]))]
      (is (contains? nss 'kmet.tasks.build-jolt-test))))
  (testing "tasks/ is a scanned root, so a shared change reaches dependent task tests"
    (let [nss (set (changed/affected-test-nss-by '[kmet.app.libs.archive]))]
      (is (contains? nss 'kmet.app.libs.test-archive))
      (is (contains? nss 'kmet.tasks.build-test))
      (is (contains? nss 'kmet.tasks.build-jolt-test))))
  (testing "a dev-loop task change reaches its own test"
    (is (contains? (set (changed/affected-test-nss-by '[kmet.tasks.clean]))
                   'kmet.tasks.test-clean)))
  (testing "unrelated namespaces stay out"
    (let [nss (set (changed/affected-test-nss-by '[kmet.ai.models]))]
      (is (not (contains? nss 'kmet.app.libs.test-archive)))))
  (testing "extension source and test namespaces pair directly"
    (let [nss (set (changed/affected-test-nss-by '[kmet.extensions.clojure.eval-tool]))]
      (is (contains? nss 'kmet.extensions.clojure.eval-tool-test))))
  (testing "extension test namespaces participate in root selection"
    (let [nss (set (changed/affected-test-nss-by '[kmet.extension]))]
      (is (seq (filter #(str/starts-with? (str %) "kmet.extensions.") nss)))
      (is (contains? nss 'kmet.app.extensions.test-api)))))

(deftest affected-lint-file-closure
  (testing "a changed file, its dependents, and their transitive dependencies are linted together
            (clj-kondo resolves qualified vars across the files of one invocation only)"
    (let [files (set (changed/affected-lint-files-by ["modules/host/src/kmet/host/process.clj"]))]
      (is (contains? files "modules/host/src/kmet/host/process.clj")
          "the changed file is linted")
      (is (contains? files "modules/app/src/kmet/app/extensions/core.cljc")
          "a dependent is linted (its call sites see a changed signature)")
      (is (contains? files "modules/app/src/kmet/app/extensions/context.cljc")
          "a dependency of the dependent is linted (its vars must resolve)")))
  (testing "unrelated namespaces stay out"
    (let [files (set (changed/affected-lint-files-by ["modules/host/src/kmet/host/process.clj"]))]
      (is (not (contains? files "extensions/review/src/kmet/extensions/review/prompts.clj"))))))

(deftest project-files-skips-ignored-trees
  (let [files (changed/project-files ["extensions"] ["clj" "cljc" "jolt"])]
    (is (contains? (set files) "extensions/clojure/src/kmet/extensions/clojure/core.clj")
        "tracked source files are listed")
    (is (not-any? #(str/includes? % "/target/") files)
        "gitignored build output (extensions/clojure/target/) is not traversed")))

(deftest fallback-files-prunes-build-dirs
  (let [dir (fs/create-temp-dir {:dir "target" :prefix "fallback-walk-"})
        src (str (fs/file dir "src"))]
    (try
      (fs/create-dirs src)
      (fs/create-dirs (str (fs/file dir "target" "deep")))
      (spit (str (fs/file src "a.clj")) "(ns a)\n")
      (spit (str (fs/file dir "target" "deep" "b.clj")) "(ns b)\n")
      (let [files (@#'changed/fallback-files (str dir))]
        (is (some #(str/ends-with? % "src/a.clj") files)
            "source files below the root are walked")
        (is (not-any? #(str/includes? % "/target/") files)
            "build directories are pruned, not descended into"))
      (finally
        (fs/delete-tree dir)))))
