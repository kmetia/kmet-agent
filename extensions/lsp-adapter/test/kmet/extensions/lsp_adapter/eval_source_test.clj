(ns kmet.extensions.lsp-adapter.eval-source-test
  "Eval-source tests: request plus operation verbs, cwd/signal forwarding,
   result pass-through, usage errors, and side-effect-free construction."
  (:require [clojure.test :refer [deftest is testing]]
            [kmet.extensions.lsp-adapter.eval-source :as eval-source]
            [kmet.extensions.lsp-adapter.runtime :as runtime]
            [kmet.extensions.lsp-adapter.test-util :as tu]
            [kmet.extensions.lsp-adapter.tools :as tools]))

(def ^:private verb-names
  ["request" "definition" "references" "hover" "document-symbol"
   "workspace-symbol" "implementation" "prepare-call-hierarchy"
   "incoming-calls" "outgoing-calls" "diagnostics"])

(def ^:private operation-verbs
  {"definition" "definition"
   "references" "references"
   "hover" "hover"
   "document-symbol" "documentSymbol"
   "workspace-symbol" "workspaceSymbol"
   "implementation" "implementation"
   "prepare-call-hierarchy" "prepareCallHierarchy"
   "incoming-calls" "incomingCalls"
   "outgoing-calls" "outgoingCalls"
   "diagnostics" "diagnostics"})

(defn- verbs [source]
  (get-in source [:ns 'ext.lsp]))

(deftest source-exposes-request-and-operation-verbs-test
  (let [source (eval-source/source nil (tu/temp-dir! "eval") nil)
        vs (verbs source)]
    (is (= (set verb-names) (set (map name (keys vs)))))
    (doseq [name verb-names]
      (testing name
        (let [v (get vs (symbol name))]
          (is (fn? v))
          (is (string? (:doc (meta v))))
          (is (= '([] [args]) (:arglists (meta v)))))))))

(deftest verbs-forward-state-cwd-signal-and-operation-test
  (let [calls (atom [])
        result {:content "ok" :details {:x 1}}
        st {:state :fake}
        cwd (tu/temp-dir! "eval")
        signal (atom false)]
    (with-redefs [tools/execute
                  (fn [state sig args c]
                    (swap! calls conj {:state state :signal sig
                                       :args args :cwd c})
                    result)]
      (let [source (eval-source/source st cwd signal)
            vs (verbs source)]
        (doseq [[name operation] operation-verbs]
          (testing name
            (is (identical? result
                            ((get vs (symbol name)) {:filePath "x.clj"})))
            (is (= {:state st :signal signal :cwd cwd
                    :args {:filePath "x.clj" :operation operation}}
                   (peek @calls)))))
        (testing "zero-arity operation call"
          ((get vs 'hover))
          (is (= {:state st :signal signal :cwd cwd
                  :args {:operation "hover"}}
                 (peek @calls))))
        (testing "request passes args through unchanged"
          (is (identical? result
                          ((get vs 'request)
                           {:operation "hover" :filePath "x.clj"})))
          (is (= {:state st :signal signal :cwd cwd
                  :args {:operation "hover" :filePath "x.clj"}}
                 (peek @calls))))))))

(deftest usage-errors-still-throw-test
  (let [source (eval-source/source (tu/new-state {:servers {}}) nil nil)
        vs (verbs source)
        request-error (try ((get vs 'request) {})
                           nil
                           (catch Exception e e))
        verb-error (try ((get vs 'definition) {})
                        nil
                        (catch Exception e e))]
    (is (re-find #"operation is required" (ex-message request-error)))
    (is (re-find #"filePath is required" (ex-message verb-error)))))

(deftest source-construction-does-not-spawn-test
  (with-redefs [runtime/for-file
                (fn [& _] (throw (ex-info "should not spawn" {})))
                runtime/ensure-conn!
                (fn [& _] (throw (ex-info "should not spawn" {})))]
    (let [source (eval-source/source (tu/new-state {:servers {}})
                                     (tu/temp-dir! "eval")
                                     (atom false))]
      (is (= (set verb-names)
             (set (map name (keys (verbs source)))))))))
