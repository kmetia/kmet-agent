(ns kmet.tasks.build-test
  ;; Most tests here exercise the bb-only dist pipeline (kmet.tasks.build:
  ;; uberjar over babashka.classpath — the bb branch of the `dist` task), and
  ;; their vars carry ^:bb-only: kmet.tasks.runner runs them under bb and skips
  ;; them on the jolt host, whose packager is kmet.tasks.build-jolt (see
  ;; kmet.tasks.build-jolt-test). The pack-extension tests are not marked —
  ;; pack-extension! verifies and zips through kmet.app.libs.archive, which both
  ;; hosts provide.
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [kmet.app.version :as version-lib]
            [kmet.tasks.build :as build]
            [kmet.test-utils :refer [slash with-captured-out]]
            [kmet.test-tmp :as test-tmp]))

(deftest ^:bb-only platform-for-names-os-and-arch
  (is (= "linux-aarch64" (build/platform-for "linux" "aarch64")))
  (is (= "linux-aarch64" (build/platform-for "Linux" "arm64")))
  (is (= "linux-amd64" (build/platform-for "Linux" "amd64")))
  (is (= "macos-aarch64" (build/platform-for "Mac OS X" "aarch64")))
  (is (= "macos-amd64" (build/platform-for "Darwin" "x86_64")))
  (is (= "windows-amd64" (build/platform-for "Windows 11" "amd64")))
  (testing "unsupported combos have no platform"
    (is (nil? (build/platform-for "SunOS" "sparc")))
    (is (nil? (build/platform-for "Linux" "riscv64")))))

(deftest ^:bb-only normalize-target-reads-platforms-and-assets
  ;; targets are dist platforms; the babashka release asset behind a platform
  ;; (the names differ for linux) is accepted too
  (is (= "linux-aarch64" (build/normalize-target "linux-aarch64")))
  (is (= "linux-aarch64" (build/normalize-target "linux-aarch64-static")))
  (is (= "linux-amd64" (build/normalize-target "linux-amd64")))
  (is (= "linux-amd64" (build/normalize-target "linux-amd64-static")))
  (is (= "windows-amd64" (build/normalize-target "windows-amd64")))
  (is (nil? (build/normalize-target "atari-2600"))))

(deftest ^:bb-only every-published-target-is-a-platform
  ;; the table is keyed by dist platform, not by release asset slug — the
  ;; artifact name is kmet-<ver>-bb<bb-ver>-<platform>
  (let [targets @#'build/target-table]
    (doseq [platform (sort (keys targets))]
      (is (= platform (build/normalize-target platform)))
      (is (string? (:asset (get targets platform)))))))

(deftest ^:bb-only parse-args-collects-targets-and-flags
  (is (= {:targets [] :all? false :force? false :no-smoke? true
          :allow-drift? false :out nil :help? false}
         (build/parse-args [])))
  (is (= {:targets ["linux-aarch64"] :all? true :force? true :no-smoke? true
          :allow-drift? false :out nil :help? false}
         (build/parse-args ["linux-aarch64" "--all" "--force"])))
  (is (= {:targets ["macos-aarch64" "windows-amd64"]
          :all? false :force? false :no-smoke? true :allow-drift? false
          :out nil :help? true}
         (build/parse-args ["macos-aarch64" "--help" "windows-amd64"])))
  (testing "a babashka release asset slug is accepted as its platform"
    (is (= {:targets ["linux-amd64"] :all? false :force? false :no-smoke? true
            :allow-drift? false :out nil :help? false}
           (build/parse-args ["linux-amd64-static"]))))
  (testing "the smoke test is opt-in"
    (is (false? (:no-smoke? (build/parse-args ["--smoke"]))))
    (is (true? (:no-smoke? (build/parse-args ["--no-smoke"])))))
  (testing "--allow-drift skips the dependency-pin check"
    (is (true? (:allow-drift? (build/parse-args ["--allow-drift"])))))
  (testing "--out names the directory the executable is additionally copied to"
    (is (= "bin" (:out (build/parse-args ["--out" "bin"]))))
    (is (= "bin" (:out (build/parse-args ["-o" "bin"]))))
    (is (thrown-with-msg? Exception #"needs a directory"
                          (build/parse-args ["--out"])))))

(deftest ^:bb-only parse-args-rejects-bad-input
  (is (thrown-with-msg? Exception #"unknown target"
                        (build/parse-args ["plan9"])))
  (is (thrown-with-msg? Exception #"unknown option"
                        (build/parse-args ["--wat"]))))

(deftest ^:bb-only dependency-pins-report-every-drift
  (let [deps {:deps {'ok {:git/sha "111"}
                     'moved {:git/sha "222"}
                     'dirty {:git/sha "333"}
                     'missing {:git/sha "444"}
                     'unverifiable {:git/sha "555"}}
              :aliases {:jvm {:extra-deps {'aliased {:git/sha "666"}}}
                        :dev {:override-deps {'ok {:local/root "../ok"}}}}}
        bb {:deps {'ok {:local/root "../ok"}
                   'moved {:local/root "../moved"}
                   'dirty {:local/root "../dirty"}
                   'missing {:local/root "../missing"}
                   'unverifiable {:local/root "../unverifiable"}
                   'aliased {:local/root "../aliased"}
                   'unpinned {:local/root "../unpinned"}
                   'mvn {:mvn/version "1"}}}
        pins (#'build/dependency-pins deps bb)
        problems (#'build/pin-problems
                  pins
                  {'ok {:sha "111"}
                   'moved {:sha "999"}
                   'dirty {:sha "333" :dirty? true}
                   'missing {:missing? true}
                   'unverifiable {:unverifiable? true}
                   'aliased {:sha "666"}})]
    (is (= #{'ok 'moved 'dirty 'missing 'unverifiable 'aliased}
           (set (map :lib pins))))
    (is (= {'moved [:sha-mismatch]
            'dirty [:dirty]
            'missing [:missing]
            'unverifiable [:unverifiable]}
           (into {} (map (juxt :lib :issues)) problems)))))

(deftest ^:bb-only check-dependency-pins-fails-on-drift-and-allows-it
  (let [deps {:deps {'kmet/loader {:git/url "https://example/loader"
                                   :git/sha "pinned"}}}
        bb {:deps {'kmet/loader {:local/root "../loader"}}}
        problems (atom nil)]
    (with-redefs [build/checkout-state (fn [_] {:sha "checkout"})]
      (is (thrown-with-msg? Exception #"external dependency drift"
                            (build/check-dependency-pins! false deps bb)))
      (let [out (with-out-str
                  (reset! problems (build/check-dependency-pins! true deps bb)))]
        (is (= 1 (count @problems)))
        (is (re-find #"warning: external dependency drift" out))))))

(deftest ^:bb-only pack-artifact-zips-one-folder-with-executable-launcher-and-license
  (let [dir (test-tmp/temp-dir! "test-dist-pack-")
        exe (str dir "/kmet")
        launcher (str dir "/kmet.sh")
        zip (str dir "/kmet-1.2.3.zip")]
    (fs/delete-tree dir)
    (fs/create-dirs dir)
    (spit exe "binary\n")
    (spit launcher "#!/bin/sh\n")
    (try
      (is (= zip (str (build/pack-artifact! zip {:exe exe :launcher launcher}))))
      (is (= "kmet-1.2.3" (build/artifact-dir zip)))
      (with-open [zf (java.util.zip.ZipFile. (fs/file zip))]
        (let [names (set (map (fn [e] (.getName e))
                              (enumeration-seq (.entries zf))))]
          (is (= #{"kmet-1.2.3/kmet" "kmet-1.2.3/kmet.sh" "kmet-1.2.3/LICENSE"}
                 names))
          (is (= "binary\n"
                 (slurp (.getInputStream zf (.getEntry zf "kmet-1.2.3/kmet")))))
          (is (= (slurp "LICENSE")
                 (slurp (.getInputStream zf (.getEntry zf "kmet-1.2.3/LICENSE")))))))
      (finally
        (fs/delete-tree dir)))))

(deftest ^:bb-only pack-artifact-packs-an-explicit-file-set
  ;; the JVM jar's layout — one folder holding the jar, its launchers and the
  ;; LICENSE — goes through the same packer as the single-executable artifacts
  (let [dir (test-tmp/temp-dir! "test-dist-pack-files-")
        jar (str dir "/kmetc.jar")
        sh (str dir "/kmetc")
        bat (str dir "/kmetc.bat")
        zip (str dir "/kmetc-1.2.3-jvm.zip")]
    (fs/delete-tree dir)
    (fs/create-dirs dir)
    (spit jar "jar\n")
    (spit sh "#!/bin/sh\n")
    (spit bat "@echo off\r\n")
    (try
      (is (= zip (str (build/pack-artifact!
                       zip {:files [{:name "kmetc.jar" :file jar}
                                    {:name "kmetc" :file sh :executable? true}
                                    {:name "kmetc.bat" :file bat}]}))))
      (is (= "kmetc-1.2.3-jvm" (build/artifact-dir zip)))
      (with-open [zf (java.util.zip.ZipFile. (fs/file zip))]
        (let [names (set (map (fn [e] (.getName e))
                              (enumeration-seq (.entries zf))))]
          (is (= #{"kmetc-1.2.3-jvm/kmetc.jar" "kmetc-1.2.3-jvm/kmetc"
                   "kmetc-1.2.3-jvm/kmetc.bat" "kmetc-1.2.3-jvm/LICENSE"}
                 names))))
      (finally
        (fs/delete-tree dir)))))

(deftest ^:bb-only install-artifact-copies-the-executable-into-out
  (let [dir (test-tmp/temp-dir! "test-dist-install-")
        src "target/test-dist-install-src"
        exe (str src "/kmet")
        launcher (str src "/kmet.sh")]
    (fs/delete-tree dir)
    (fs/delete-tree src)
    (fs/create-dirs src)
    (spit exe "binary\n")
    (spit launcher "#!/bin/sh\n")
    (try
      (is (= dir (build/install-artifact! dir "linux-amd64" {:exe exe :launcher launcher})))
      (is (= "binary\n" (slurp (str (fs/path dir "kmet")))))
      (is (= "#!/bin/sh\n" (slurp (str (fs/path dir "kmet.sh")))))
      (is (fs/executable? (fs/path dir "kmet")))
      (finally
        (fs/delete-tree dir)
        (fs/delete-tree src)))))

(deftest ^:bb-only version-is-the-artifact-form-of-the-checkout-version
  ;; the rule (and its describe shapes) is kmet.test-version's; the
  ;; packager names artifacts with its v-stripped form
  (with-redefs [version-lib/checkout-version (constantly "v1.2.3-4-gabc1234")]
    (is (= "1.2.3-4-gabc1234" (build/version))))
  (with-redefs [version-lib/checkout-version (constantly "dev-g0a1b2c3")]
    (is (= "dev-g0a1b2c3" (build/version))))
  (with-redefs [version-lib/checkout-version (constantly "dev")]
    (is (= "dev" (build/version)))))

(deftest ^:bb-only artifact-names-carry-no-host-or-version
  (is (= "kmet" (build/artifact-base :bb {})))
  (is (= "kmet-test" (build/artifact-base :bb {:test? true})))
  (testing "the executable takes the .exe suffix only on windows platforms"
    (is (= "kmet" (build/executable-name :bb "linux-aarch64" {})))
    (is (= "kmet.exe" (build/executable-name :bb "windows-amd64" {})))
    (is (= "kmet-test.exe" (build/executable-name :bb "windows-amd64" {:test? true}))))
  (testing "jolt's executable is kmetj, in the same vocabulary"
    (is (= "kmetj" (build/artifact-base :jolt {})))
    (is (= "kmetj-test" (build/artifact-base :jolt {:test? true}))))
  (testing "the JVM artifact is kmetc with jvm in the platform slot"
    (is (= "kmetc" (build/artifact-base :jvm {})))
    (is (= "dist/kmetc-1.2.3-jvm.zip" (build/artifact-zip :jvm "1.2.3" "jvm" nil))))
  (testing "the executable is staged under target/, not dist/"
    (is (= "target/dist/linux-aarch64/kmet"
           (build/staged-executable :bb "linux-aarch64" {})))
    (is (= "target/dist/windows-amd64/kmetj.exe"
           (build/staged-executable :jolt "windows-amd64" {}))))
  (testing "the zip is flat in dist/ and carries version and platform"
    (is (= "dist/kmet-1.2.3-4-gabc1234-linux-aarch64.zip"
           (build/artifact-zip :bb "1.2.3-4-gabc1234" "linux-aarch64" {})))
    (is (= "dist/kmet-test-1.2.3-windows-amd64.zip"
           (build/artifact-zip :bb "1.2.3" "windows-amd64" {:test? true})))
    (is (= "dist/kmetj-1.2.3-macos-aarch64-static.zip"
           (build/artifact-zip :jolt "1.2.3" "macos-aarch64" {:native-link :static})))
    (is (= "dist/kmetj-1.2.3-linux-amd64-dynamic-dev.zip"
           (build/artifact-zip :jolt "1.2.3" "linux-amd64"
                               {:dev? true :native-link :dynamic}))))
  (testing "windows is the shared platform vocabulary"
    (is (true? (build/windows-platform? "windows-amd64")))
    (is (false? (build/windows-platform? "linux-amd64")))))

(deftest ^:bb-only generate-test-main-requires-the-suite-under-jolt
  (let [f (build/generate-test-main!)
        text (slurp (str f))
        nss (var-get (requiring-resolve 'kmet.tasks.runner/all-namespaces))]
    (is (fs/regular-file? f))
    (testing "the static requires are jolt-only: babashka keeps the tolerant dynamic load"
      (is (str/includes? text "#?@(:jolt ["))
      (is (str/includes? text ":default []")))
    (testing "every registered test namespace is statically required"
      (is (every? #(str/includes? text (str %)) nss)))
    (testing "the entry dispatches both suites onto the runner"
      (is (str/includes? text "--test\") (apply runner/-main false"))
      (is (str/includes? text "--test-ext\") (apply runner/-main true")))))

(deftest ^:bb-only test-uberjar-carries-the-suite-and-the-runner-main
  (let [jar (build/test-uberjar*)]
    (is (fs/regular-file? jar))
    (with-open [zf (java.util.zip.ZipFile. (fs/file jar))]
      (let [entries (set (map (fn [e] (.getName ^java.util.zip.ZipEntry e))
                              (enumeration-seq (.entries zf))))
            manifest (with-open [in (.getInputStream zf (.getEntry zf "META-INF/MANIFEST.MF"))]
                       (slurp in))]
        (testing "the jar has the generated entry, the runner and the tests"
          (is (contains? entries "kmet/tasks/test_main.clj"))
          (is (contains? entries "kmet/tasks/runner.clj"))
          (is (contains? entries "kmet/test_self_contained.clj"))
          (is (contains? entries "kmet/app/core.clj")))
        (testing "the entry point is the test runner"
          (is (str/includes? manifest "Main-Class: kmet.tasks.test-main")))))))

;; ─── App artifact ─────────────────────────────────────────────────────────

(deftest ^:bb-only external-source-roots-cover-every-local-dependency
  ;; bb.edn resolves the extracted libraries from sibling checkouts; the
  ;; payload writer copies those directory roots in explicitly, so a library
  ;; missing from external-src-markers would ship a binary that cannot load
  ;; its namespaces (kmet/tui, not just its tests).
  (let [local-roots (->> (edn/read-string (slurp "bb.edn"))
                         :deps
                         (keep (comp :local/root val))
                         (map fs/canonicalize)
                         set)
        packaged (->> (@#'build/external-src-roots)
                      (map fs/canonicalize)
                      set)]
    (doseq [root local-roots]
      (is (some #(fs/starts-with? % root) packaged)
          (str root " is not packaged")))))

(def ^:private app-uberjar
  "The app artifact shared by the uberjar content tests — one build instead
   of one per test."
  (delay (build/uberjar*)))

(deftest ^:bb-only test-classes-are-only-in-a-test-build
  ;; the app artifact is src/ and only src/ — test/ and tasks/ (the runner and
  ;; the generated entry) exist solely in a --test build
  (let [app @app-uberjar]
    (with-open [zf (java.util.zip.ZipFile. (fs/file app))]
      (let [entries (set (map (fn [e] (.getName ^java.util.zip.ZipEntry e))
                              (enumeration-seq (.entries zf))))]
        (is (contains? entries "kmet/app/core.clj"))
        (is (contains? entries "kmet/tui/theme.clj")
            "the extracted TUI project travels in the payload")
        (is (not-any? #(str/starts-with? % "kmet/tasks/") entries))
        (is (not-any? #(or (str/starts-with? % "kmet/host/test_")
                           (str/starts-with? % "kmet/net/test_")) entries))
        (is (not-any? #(str/starts-with? % "kmet/test_") entries))
        (is (not (contains? entries "kmet/tasks/test_main.clj")))))))

(deftest ^:bb-only extract-archive-zip-slip-guard
  ;; The containment check must reject entries that escape the destination
  ;; dir and accept legitimate ones (regression: the guard was inverted —
  ;; fs/starts-with? takes (path prefix) — so the real bb.exe release zip
  ;; was rejected with ::zip-slip while "../evil" style entries were let
  ;; through, writing outside the destination). canonicalize resolves ".."
  ;; lexically so the check is effective.
  (let [tmp (str (fs/create-dirs "target/test-build-extract") "")]
    (try
      (let [make-zip! (fn [entry]
                        (let [zip (str (fs/path tmp "evil.zip"))]
                          (with-open [zos (java.util.zip.ZipOutputStream.
                                           (io/output-stream (fs/file zip)))]
                            (.putNextEntry zos (java.util.zip.ZipEntry. entry))
                            (.write zos (.getBytes "x" "UTF-8"))
                            (.closeEntry zos))
                          zip))
            extract! (fn [entry]
                       (@#'build/extract-archive!
                        {:ext :zip :bin-name "bb.exe"}
                        (make-zip! entry)
                        (fs/path tmp (str "dest-" (count entry)))))]
        (testing "legitimate top-level entries extract"
          (is (fs/exists? (extract! "bb.exe")) "bb.exe lands in dest"))
        (testing "escape attempts are rejected before writing"
          (doseq [entry [(str ".." (char 92) "evil")
                         (str "sub" (char 92) ".." (char 92) ".." (char 92) "evil")]]
            (let [dest (fs/path tmp (str "dest-" (count entry)))]
              (fs/create-dirs dest)
              (is (thrown-with-msg? Exception #"zip entry escapes target dir"
                                    (extract! entry))
                  (str "entry " (pr-str entry) " throws ::zip-slip"))
              (is (empty? (filter #(not (fs/directory? %)) (fs/list-dir dest)))
                  (str "no file written for " (pr-str entry)))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest pack-extension-verifies-and-packs
  (testing "packs the real clojure artifact root"
    (let [out "target/test-pack-clojure.jar"]
      (fs/delete-if-exists out)
      (is (= out (with-captured-out (build/pack-extension! "extensions/clojure/src" out))))
      (is (fs/regular-file? out))
      (fs/delete-if-exists out)))
  (testing "rejects a root without extension.edn"
    (let [dir (test-tmp/temp-dir! "test-pack-no-manifest-")]
      (fs/create-dirs dir)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no extension.edn"
                            (build/pack-extension! dir "target/test-pack-no.jar")))
      (fs/delete-tree dir)))
  (testing "rejects strict-layout violations"
    (let [dir (test-tmp/temp-dir! "test-pack-sloppy-")]
      (fs/create-dirs (str dir "/sloppy"))
      (spit (str dir "/extension.edn") "{:name \"sloppy\" :plugin sloppy.main/plugin :loader [:sci]}")
      (spit (str dir "/sloppy/main.clj") "(ns wrong.place)\n(defn init [api] nil)\n")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"strict layout violation"
                            (build/pack-extension! dir "target/test-pack-sloppy.jar")))
      (fs/delete-tree dir)))
  (testing "rejects a string :plugin manifest"
    (let [dir (test-tmp/temp-dir! "test-pack-strentry-")]
      (fs/create-dirs dir)
      (spit (str dir "/extension.edn")
            "{:name \"strentry\" :plugin \"main.clj\" :loader [:sci]}")
      (spit (str dir "/main.clj") "(ns strentry.main)\n(defn init [api] nil)\n")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #":plugin"
                            (build/pack-extension! dir "target/test-pack-str.jar")))
      (fs/delete-tree dir)))
  (testing "rejects a manifest without :loader and unknown loader kinds"
    (let [dir (test-tmp/temp-dir! "test-pack-loader-")]
      (fs/create-dirs (str dir "/ld"))
      (spit (str dir "/ld/main.clj") "(ns ld.main)\n(defn init [api] nil)\n")
      (spit (str dir "/extension.edn") "{:name \"ld\" :plugin ld.main/plugin}")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #":loader"
                            (build/pack-extension! dir "target/test-pack-loader.jar")))
      (spit (str dir "/extension.edn") "{:name \"ld\" :plugin ld.main/plugin :loader [:jvm]}")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #":loader"
                            (build/pack-extension! dir "target/test-pack-loader.jar")))
      (spit (str dir "/extension.edn") "{:name \"ld\" :plugin ld.main/plugin :loader [:sci :jolt]}")
      (is (= "target/test-pack-loader.jar"
             (with-captured-out
               (build/pack-extension! dir "target/test-pack-loader.jar"))))
      (fs/delete-tree dir)
      (fs/delete-if-exists "target/test-pack-loader.jar"))))

(deftest pack-extension-roundtrip-loads
  (testing "packed jar of the clojure extension loads (fast: reused closure)"
    (let [out "target/test-pack-roundtrip.jar"]
      (fs/delete-if-exists out)
      (with-captured-out (build/pack-extension! "extensions/clojure/src" out))
      (try
        (let [entries (with-open [zf (java.util.zip.ZipFile. (io/file out))]
                        (set (map (fn [e] (.getName ^java.util.zip.ZipEntry e))
                                  (enumeration-seq (.entries zf)))))]
          (is (contains? entries "extension.edn"))
          (is (contains? entries "kmet/extensions/clojure/core.clj"))
          (is (contains? entries "skills/clojure-edit/SKILL.md"))
          (is (not (contains? entries "META-INF/MANIFEST.MF")) "no META-INF"))
        (finally (fs/delete-if-exists out))))))

;; ─── Bundled extensions ────────────────────────────────────────────────────

(deftest ^:bb-only bundle-validator-accepts-the-committed-manifest
  (let [manifest (build/validate-bundled-extensions!)]
    (is (= 11 (count (:artifacts manifest))))
    (is (= ["extension-demo.clj"] (:exclude manifest))
        "the conformance demo is repo-only")))

(deftest ^:bb-only bundle-validator-discovery-is-convention-based
  ;; the completeness scan: top-level .clj files and <name>/src dirs are
  ;; artifacts; READMEs and dirs without src/extension.edn are dev wrappers
  (let [dir (test-tmp/temp-dir! "test-bundle-discovery-")]
    (fs/delete-tree dir)
    (fs/create-dirs (str dir "/one/src"))
    (spit (str dir "/one/src/extension.edn") "{:name \"one\" :plugin one.core/plugin :loader [:sci]}\n")
    (spit (str dir "/single.clj") "(ns single)\n")
    (fs/create-dirs (str dir "/wrapper"))
    (spit (str dir "/wrapper/README.md") "not an artifact\n")
    (try
      (is (= #{"one/src" "single.clj"} (@#'build/discover-bundled-roots dir)))
      (finally (fs/delete-tree dir)))))

(deftest ^:bb-only bundle-validator-rejects
  (testing "a dir artifact whose :loader lacks :sci"
    (let [dir (test-tmp/temp-dir! "test-bundle-nosci-")]
      (fs/delete-tree dir)
      (fs/create-dirs (str dir "/bundle/bad"))
      (spit (str dir "/bundle/extension.edn") "{:name \"bad\" :plugin bad.main/plugin :loader [:jolt]}")
      (spit (str dir "/bundle/bad/main.clj")
            "(ns bad.main)\n(def plugin {:name :ext/bad :apply (fn [_ _] nil)})\n")
      (is (thrown-with-msg? Exception #"must include :sci"
                            (@#'build/validate-bundled-dir! "bad" (str dir "/bundle"))))
      (fs/delete-tree dir)))
  (testing "a dir artifact with a strict-layout violation"
    (let [dir (test-tmp/temp-dir! "test-bundle-sloppy-")]
      (fs/delete-tree dir)
      (fs/create-dirs (str dir "/bundle/sloppy"))
      (spit (str dir "/bundle/extension.edn") "{:name \"sloppy\" :plugin sloppy.main/plugin :loader [:sci]}")
      (spit (str dir "/bundle/sloppy/main.clj")
            "(ns wrong.place)\n(def plugin {:name :ext/sloppy :apply (fn [_ _] nil)})\n")
      (is (thrown-with-msg? Exception #"strict layout violation"
                            (@#'build/validate-bundled-dir! "sloppy" (str dir "/bundle"))))
      (fs/delete-tree dir)))
  (testing "a deps.edn with :local/root or extra keys"
    (let [dir (test-tmp/temp-dir! "test-bundle-deps-")]
      (fs/delete-tree dir)
      (fs/create-dirs (str dir "/bundle/lr"))
      (spit (str dir "/bundle/extension.edn") "{:name \"lr\" :plugin lr.main/plugin :loader [:sci]}")
      (spit (str dir "/bundle/lr/main.clj")
            "(ns lr.main)\n(def plugin {:name :ext/lr :apply (fn [_ _] nil)})\n")
      (spit (str dir "/bundle/deps.edn") "{:deps {foo/bar {:local/root \"../x\"}}}")
      (is (thrown-with-msg? Exception #":local/root"
                            (@#'build/validate-bundled-dir! "lr" (str dir "/bundle"))))
      (spit (str dir "/bundle/deps.edn") "{:deps {} :aliases {}}")
      (is (thrown-with-msg? Exception #"only carry :deps"
                            (@#'build/validate-bundled-dir! "lr" (str dir "/bundle"))))
      (fs/delete-tree dir)))
  (testing "a single-file artifact without an (ns ...) form"
    (let [f "target/test-bundle-badfile.clj"]
      (spit f "(println :x)\n")
      (is (thrown-with-msg? Exception #"does not start with"
                            (@#'build/validate-bundled-file! "badfile" f)))
      (fs/delete-if-exists f)))
  (testing "a single-file artifact without a plugin var"
    ;; a single file has no extension.edn to name the var, so the check is
    ;; that its namespace defines `plugin` itself
    (let [f "target/test-bundle-noplugin.clj"]
      (spit f "(ns noplugin)\n(defn init [api] nil)\n")
      (is (thrown-with-msg? Exception #"does not define a plugin var"
                            (@#'build/validate-bundled-file! "noplugin" f)))
      (fs/delete-if-exists f)))
  (testing "a dir artifact whose manifest names a var the namespace lacks"
    (let [dir (test-tmp/temp-dir! "test-bundle-novar-")]
      (fs/delete-tree dir)
      (fs/create-dirs (str dir "/bundle/novar"))
      (spit (str dir "/bundle/extension.edn")
            "{:name \"novar\" :plugin novar.main/plugin :loader [:sci]}")
      (spit (str dir "/bundle/novar/main.clj") "(ns novar.main)\n")
      (is (thrown-with-msg? Exception #"does not define plugin"
                            (@#'build/validate-bundled-dir! "novar" (str dir "/bundle"))))
      (fs/delete-tree dir))))

(deftest ^:bb-only stage-bundled-extensions-embeds-the-artifact-roots
  (let [root (build/stage-bundled-extensions!)]
    (is (= "target/kmet-bundled" (slash root)))
    (testing "directory artifacts keep the extensions/<name>/src layout"
      (is (fs/regular-file? "target/kmet-bundled/extensions/clojure/src/extension.edn"))
      (is (fs/regular-file? "target/kmet-bundled/extensions/clojure/src/kmet/extensions/clojure/core.clj"))
      (is (fs/regular-file? "target/kmet-bundled/extensions/clojure/src/skills/clojure-edit/SKILL.md")))
    (testing "single-file artifacts ship at extensions/<file>.clj"
      (is (fs/regular-file? "target/kmet-bundled/extensions/grep-tool.clj"))
      (is (fs/regular-file? "target/kmet-bundled/extensions/deepseek-peak.clj")))
    (testing "dev wrappers never ship"
      (is (not (fs/exists? "target/kmet-bundled/extensions/clojure/bb.edn")))
      (is (not (fs/exists? "target/kmet-bundled/extensions/clojure/README.md")))
      (is (not (fs/exists? "target/kmet-bundled/extensions/clojure/test"))))))

(deftest ^:bb-only uberjar-carries-the-bundled-extensions
  (let [jar @app-uberjar]
    (with-open [zf (java.util.zip.ZipFile. (fs/file jar))]
      (let [entries (set (map (fn [e] (.getName ^java.util.zip.ZipEntry e))
                              (enumeration-seq (.entries zf))))]
        (is (contains? entries "extensions/clojure/src/extension.edn"))
        (is (contains? entries "extensions/clojure/src/skills/clojure-edit/SKILL.md"))
        (is (contains? entries "extensions/grep-tool.clj"))
        (is (contains? entries "kmet/bundled-extensions.edn"))))))

(deftest ^:bb-only uberjar-extra-roots-never-shadow
  ;; The extra (bundled) roots are walked after the
  ;; normal roots through one `seen` set, and the dependency jars last of
  ;; all — so a colliding extensions/... entry can never shadow an app file,
  ;; whatever root carries it.
  (let [base "target/test-uberjar-order"
        normal (str base "/normal")
        extra (str base "/extra")
        out (str base ".jar")]
    (fs/delete-tree base)
    (fs/delete-if-exists out)
    (fs/create-dirs (str normal "/extensions"))
    (fs/create-dirs (str extra "/extensions/clojure/src"))
    (spit (str normal "/app.clj") "(ns app)\n")
    (spit (str normal "/extensions/grep-tool.clj") "(ns app.shadowed-grep)\n")
    (spit (str extra "/extensions/grep-tool.clj") "(ns bundled.grep)\n")
    (spit (str extra "/extensions/clojure/src/extension.edn") "{:name \"clojure\"}\n")
    (spit (str extra "/extensions/clojure/src/SKILL.md") "skill\n")
    (try
      (let [jar (@#'build/write-uberjar! out "kmet.app.core" [normal] {:extra-roots [extra]})
            names (with-open [zf (java.util.zip.ZipFile. (fs/file jar))]
                    (set (map (fn [e] (.getName ^java.util.zip.ZipEntry e))
                              (enumeration-seq (.entries zf)))))
            tools (with-open [zf (java.util.zip.ZipFile. (fs/file jar))]
                    (slurp (.getInputStream zf (.getEntry zf "extensions/grep-tool.clj"))))]
        (is (= "(ns app.shadowed-grep)\n" tools) "the normal root wins the collision")
        (is (contains? names "extensions/clojure/src/extension.edn"))
        (is (contains? names "extensions/clojure/src/SKILL.md")
            "extra roots are walked without an extension filter"))
      (finally
        (fs/delete-tree base)
        (fs/delete-if-exists out)))))
