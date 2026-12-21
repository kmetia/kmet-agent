(ns kmet.extensions.mcp-adapter.eval-e2e-test
  "Eval-only MCP end to end: the extension's ext.mcp source drives the fake
   stdio server through the real eval service. Spawns the fixture (^:slow)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [kmet.app.test-eval-support :as support]
            [kmet.app.tools.registry :as registry]
            [kmet.extension :as ext]
            [kmet.extensions.mcp-adapter.config :as config]
            [kmet.extensions.mcp-adapter.core :as mcp]
            [kmet.extensions.mcp-adapter.test-util :as tu]
            [kmet.srce.core :as srce]))

(deftest ^:slow eval-only-mcp
  (tu/with-agent-dir
    (fn [_]
      (tu/write-edn! (config/global-config-path)
                     {:mcp-servers {"fake" {:command "bb"
                                            :args [(tu/fixture "fake-mcp-server.bb")]}}})
      (let [{:keys [api state]} (ext/create-nullable-api)
            env (support/eval-ctx)]
        (try
          (mcp/init api)
          ;; the extension's source closes over its own adapter state; register
          ;; that same fn on the real eval service's tools handle
          (registry/register-eval-source! (:tools env) :mcp
                                          (get-in @state [:eval-sources :mcp])
                                          {:owner [:test :mcp]})
          (let [connect ((get-in @state [:tools "mcp" :execute]) {:connect "fake"})]
            (is (not (:is-error connect)) (:content connect)))
          (testing "call reaches a cached tool"
            (let [r (support/eval! env "(mcp/call \"fake_echo\" {:message \"hi\"})")]
              (is (not (:is-error r)) (:content r))
              (is (str/includes? (:content r) "echo: hi"))))
          (testing "every cached tool is an eval verb, direct or not"
            (let [r (support/eval! env "(mcp/fake_echo {:message \"verb\"})")]
              (is (not (:is-error r)) (:content r))
              (is (str/includes? (:content r) "echo: verb"))))
          (testing "the catalog is discoverable through generic help"
            (let [catalog (:content (support/eval! env "(help :mcp)"))]
              (is (str/includes? catalog "fake_echo")))
            (let [hits (:content (support/eval! env "(help \"echo\")"))]
              (is (str/includes? hits "fake_echo")))
            (let [contract (:content (support/eval! env "(help 'mcp/fake_echo)"))]
              (is (str/includes? contract "parameters:"))
              (is (str/includes? contract "message"))))
          (finally
            (mcp/shutdown api)
            (srce/dispose-subtree! (:ctx env))))))))
