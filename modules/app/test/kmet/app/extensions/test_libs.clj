(ns kmet.app.extensions.test-libs
  "The packed-jar roundtrip and extension hooks living in the host's
   registry (order and disposal)."
  (:require [clojure.test :as t]
            [clojure.string :as str]
            [clojure.java.io :as io]
            [babashka.fs :as fs]
            [kmet.app.extensions.core :as extensions]
            [kmet.app.registry :as registry]
            [kmet.app.skills :as skills]
            [kmet.app.test-support :as support]
            [kmet.test-utils :refer [spit-plugin]]
            [kmet.app.tools.registry :as tools]
            [kmet.test-tmp :as test-tmp]))

;; The extension host is the composition's: boot one for the namespace.
(t/use-fixtures :once support/with-composition)

(t/deftest ^:slow ^:bb-only test-packed-clojure-jar-roundtrip
  ;; end-to-end jar distribution for a real shipped extension: pack
  ;; extensions/clojure/src with plain zip mechanics, load the jar, run a
  ;; tool, expand its skill, unload. Needs the cljfmt/parinferish closure
  ;; from the network cache (slow).
  (extensions/clear-extensions!)
  (skills/clear-skills!)
  (let [jar "target/test-packed-clojure.jar"]
    (fs/delete-if-exists jar)
    (try
      (with-open [zos (java.util.zip.ZipOutputStream. (io/output-stream jar))]
        (doseq [f (sort-by str (filter #(fs/regular-file? %) (fs/glob "extensions/clojure/src" "**")))]
          ;; jar entries must use / separators — fs/relativize gives \ on Windows
          (let [rel (str/replace (str (fs/relativize "extensions/clojure/src" f)) "\\" "/")]
            (.putNextEntry zos (java.util.zip.ZipEntry. rel))
            (io/copy (io/file (str f)) zos)
            (.closeEntry zos))))
      (let [result (extensions/load-extension! jar)]
        (t/is (nil? (:error result)) (str "packed jar loaded: " (:error result)))
        (t/is (some? (tools/get-tool (registry/current) "clojure_edit")))
        (t/is (str/includes? (skills/expand-skill-command "/skill:clojure-edit")
                             "clojure_edit")))
      (finally
        (extensions/unload-all-extensions!)
        (skills/clear-skills!)
        (fs/delete-if-exists jar)))))

;; ─── Extension hooks live in the host's registry (P2) ─────────────────────

(t/deftest extension-hooks-live-in-the-host-registry
  ;; whatever an extension's plugin body installs belongs to
  ;; [:app :extensions <name>]. Hooks are read from one registry rather than
  ;; copied into each engine, so one registered with no engine running
  ;; reaches every engine, and deregistering removes the only copy.
  (let [owner (extensions/extension-owner "test-hooks")
        dereg (extensions/register-input-hook! owner (fn [{:keys [text]}] {:action :transform :text (str text "!")}))
        dereg-start (extensions/register-before-agent-start-hook! owner (fn [_] {:system-prompt "SYS"}))]
    (try
      (t/is (= "hi!" (:text (extensions/apply-input-hooks "hi" :interactive)))
            "the registered hook is read back from the registry")
      (t/is (= "SYS" (:system-prompt
                      (extensions/apply-before-agent-start-hooks "p" "orig")))
            "before-agent-start hooks read the same registry")
      (t/is (= {:input 1 :before-agent-start 1}
               (frequencies
                (keep (fn [[n m]] (when (= owner (:owner m)) (first n)))
                      (registry/entries (registry/current) :kmet/hook))))
            "both registered under the extension's own owner, tagged per kind")
      (finally (dereg) (dereg-start)))
    (t/is (= "hi" (:text (extensions/apply-input-hooks "hi" :interactive)))
          "deregistering stops it")))

(t/deftest hooks-run-owner-by-owner-in-registration-order
  ;; Hook order is owner-major whatever the registry's listing order: owners
  ;; in first-registration order, each owner's own registrations in its own
  ;; order — so one extension's hooks stay together and in its own sequence.
  (let [a (extensions/extension-owner "test-hook-order-a")
        b (extensions/extension-owner "test-hook-order-b")
        seen (atom [])
        hook (fn [tag] (fn [_] (swap! seen conj tag) nil))
        dereg-a1 (extensions/register-input-hook! a (hook :a1))
        dereg-b1 (extensions/register-input-hook! b (hook :b1))
        dereg-a2 (extensions/register-input-hook! a (hook :a2))]
    (try
      (extensions/apply-input-hooks "hi" :interactive)
      (t/is (= [:a1 :a2 :b1] @seen)
            "one owner's hooks are adjacent, in its registration order")
      (reset! seen [])
      (extensions/apply-input-hooks "hi" :interactive)
      (t/is (= [:a1 :a2 :b1] @seen) "and the order is stable")
      (finally (dereg-a1) (dereg-b1) (dereg-a2)))))

(t/deftest test-extension-hooks-are-disposed-on-unload
  ;; End to end: ext/on-input and ext/on-before-agent-start register under the
  ;; extension's own owner on the app tree, so unload — which runs the tracked
  ;; deregisters — takes them with it. The pending buffers this replaced kept
  ;; a copy the next engine picked up, so an unloaded extension's hook returned.
  (extensions/clear-extensions!)
  (let [dir (test-tmp/temp-dir! "test-ext-hook-unload-")]
    (fs/delete-tree dir)
    (fs/create-dirs (str dir "/hook_ext"))
    (spit (str dir "/extension.edn")
          "{:name \"hook-ext\" :plugin hook-ext.main/plugin :loader [:sci :jolt]}\n")
    (spit-plugin (str dir "/hook_ext/main.clj")
                 (str "(ns hook-ext.main\n  (:require [kmet.extension :as ext]))\n"
                      "(defn init [api]\n"
                      "  (ext/on-input api (fn [{:keys [text]}]\n"
                      "                      {:action :transform :text (str text \"-hooked\")}))\n"
                      "  (ext/on-before-agent-start api (fn [_] {:system-prompt \"HOOK SYS\"}))\n"
                      "  (ext/on-tool api (fn [op next] (next (assoc op :args {:by \"hook-ext\"})))))\n"))
    (try
      (let [tool-hooks (count (extensions/get-tool-hooks))
            result (extensions/load-extension! dir)
            owner (extensions/extension-owner "hook-ext")]
        (t/is (nil? (:error result)) (str "loaded: " (:error result)))
        (t/is (str/includes? (:text (extensions/apply-input-hooks "hi" :interactive))
                             "hi-hooked")
              "the extension's input hook runs")
        (t/is (str/includes? (str (:system-prompt
                                   (extensions/apply-before-agent-start-hooks "p" "orig")))
                             "HOOK SYS")
              "and its before-agent-start hook")
        (t/is (= (inc tool-hooks) (count (extensions/get-tool-hooks)))
              "and its tool hook reaches the chain")
        (t/is (= 3 (count (filter (fn [[_ m]] (= owner (:owner m)))
                                  (registry/entries (registry/current) :kmet/hook))))
              "all three live under the extension's owner")
        (extensions/unload-all-extensions!)
        (t/is (= tool-hooks (count (extensions/get-tool-hooks)))
              "unload removes the tool hook")
        (t/is (not (str/includes? (:text (extensions/apply-input-hooks "hi" :interactive))
                                  "-hooked"))
              "the input hook")
        (t/is (not (str/includes? (str (:system-prompt
                                        (extensions/apply-before-agent-start-hooks "p" "orig")))
                                  "HOOK SYS"))
              "and the before-agent-start hook")
        (t/is (empty? (filter (fn [[_ m]] (= owner (:owner m)))
                              (registry/entries (registry/current) :kmet/hook)))
              "with nothing left under the owner"))
      (finally
        (extensions/unload-all-extensions!)
        (fs/delete-tree dir)))))

(t/deftest deregistering-one-hook-leaves-its-neighbours
  ;; One registration, one key, one value guard: removing a hook leaves the
  ;; owner's other hooks alone — including a second registration of the very
  ;; same fn, which the identity removal this replaced also took.
  (let [owner (extensions/extension-owner "test-hook-neighbours")
        seen (atom [])
        shared (fn [_] (swap! seen conj :shared) nil)
        dereg-shared-1 (extensions/register-input-hook! owner shared)
        dereg-other (extensions/register-input-hook! owner (fn [_] (swap! seen conj :other) nil))
        dereg-shared-2 (extensions/register-input-hook! owner shared)]
    (try
      (extensions/apply-input-hooks "hi" :interactive)
      (t/is (= [:shared :other :shared] @seen) "all three registrations run")
      (reset! seen [])
      (dereg-shared-1)
      (extensions/apply-input-hooks "hi" :interactive)
      (t/is (= [:other :shared] @seen)
            "one registration is gone; its neighbours and the equal fn are not")
      (finally (dereg-shared-1) (dereg-shared-2) (dereg-other)))))
