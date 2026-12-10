(ns kmet.extensions.tree-sitter.eval-source-test
  "Eval-source tests: all five tool executes as verbs, cwd-relative
   argument resolution, result pass-through, and side-effect-free
   construction."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [kmet.extension :as ext]
            [kmet.extensions.tree-sitter.core :as core]
            [kmet.extensions.tree-sitter.dispatch :as dispatch]
            [kmet.extensions.tree-sitter.grammars :as grammars]
            [kmet.extensions.tree-sitter.paths :as paths]
            [kmet.extensions.tree-sitter.test-util :as tu]
            [kmet.extensions.tree-sitter.tools :as tools]))

(def ^:private verb-names
  ["list_symbols" "find_definition" "get_symbol_body" "find_callers"
   "find_callees"])

(defn- fake-def
  [name calls result]
  {:name name
   :description (str "Fake " name ".")
   :execute (fn [args]
              (swap! calls assoc name args)
              result)})

(defn- fake-defs
  [calls results]
  (mapv #(fake-def % calls (get results %)) verb-names))

(defn- source-with
  "Build a source whose tool definitions are FAKE-DEFS."
  [cwd calls results]
  (with-redefs [tools/tool-defs (fn [] (fake-defs calls results))]
    (tools/eval-source {:cwd cwd})))

(defn- verb [source name]
  (get-in source [:ns 'ext.tree-sitter (symbol name)]))

(deftest ^:bb-only source-exposes-all-five-verbs-test
  (let [source (tools/eval-source {:cwd (tu/temp-dir! "ts-eval")})]
    (doseq [name verb-names]
      (is (str/includes? (:doc source) name)))
    (doseq [name verb-names]
      (testing name
        (let [v (verb source name)]
          (is (fn? v))
          (is (string? (:doc (meta v))))
          (is (= '([] [args]) (:arglists (meta v)))))))))

(deftest ^:bb-only init-registers-the-eval-source-test
  (let [{:keys [api state]} (ext/create-nullable-api)]
    (with-redefs [dispatch/set-api! (fn [_] nil)
                  paths/set-default-root! (fn [_] nil)]
      (core/init api))
    (let [source-fn (get-in @state [:eval-sources :tree-sitter])
          source (source-fn {:cwd (tu/temp-dir! "ts-eval")})]
      (is (fn? source-fn))
      (is (= (set verb-names)
             (set (map name (keys (get-in source [:ns 'ext.tree-sitter])))))))))

(deftest ^:bb-only verbs-resolve-cwd-and-call-the-tool-execute-test
  (let [cwd (tu/temp-dir! "ts-eval")
        calls (atom {})
        results (zipmap verb-names
                        (map (fn [name]
                               {:content (str "ran " name)
                                :details {:tool name}
                                :is-error false})
                             verb-names))
        source (source-with cwd calls results)]
    (testing "relative :path resolves and :root defaults to cwd"
      (is (= (get results "list_symbols")
             ((verb source "list_symbols") {:path "lib.clj"})))
      (is (= {:path (str (fs/path cwd "lib.clj")) :root cwd}
             (get @calls "list_symbols"))))
    (testing "relative :root resolves against cwd"
      ((verb source "find_definition") {:symbol "helper" :root "src"})
      (is (= {:symbol "helper" :root (str (fs/path cwd "src"))}
             (get @calls "find_definition"))))
    (testing "absolute :path passes through"
      (let [absolute (str (fs/path cwd "abs.clj"))]
        ((verb source "get_symbol_body") {:path absolute :symbol "helper"})
        (is (= {:path absolute :symbol "helper" :root cwd}
               (get @calls "get_symbol_body")))))
    (testing "zero-arity call defaults :root to cwd"
      ((verb source "find_callers"))
      (is (= {:root cwd} (get @calls "find_callers"))))))

(deftest ^:bb-only tool-result-maps-pass-through-unchanged-test
  (let [cwd (tu/temp-dir! "ts-eval")
        calls (atom {})
        ok {:content "ok" :details {:kind :ok} :is-error false}
        err {:content "bad" :details {:kind :bad} :is-error true}
        source (source-with cwd calls {"list_symbols" ok
                                       "find_callees" err})]
    (is (identical? ok ((verb source "list_symbols") {:path "x.clj"})))
    (is (identical? err ((verb source "find_callees")
                         {:path "x.clj" :symbol "f"})))))

(deftest ^:bb-only source-construction-does-not-provision-grammars-test
  (with-redefs [grammars/ensure-grammar!
                (fn [& _] (throw (ex-info "should not download" {})))]
    (let [source (tools/eval-source {:cwd (tu/temp-dir! "ts-eval")})]
      (is (= (set verb-names)
             (set (map name (keys (get-in source [:ns 'ext.tree-sitter])))))))))
