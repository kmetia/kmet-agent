(ns kmet.app.extensions.test-extension-demo
  "The kmet.extension conformance demo loads through the real host and registers
   its command, tool, service and declarative child row."
  (:require [clojure.test :as t]
            [kmet.app.commands :as commands]
            [kmet.app.extensions.core :as extensions]
            [kmet.app.registry :as registry]
            [kmet.app.tools.registry :as tools]
            [kmet.srce.core :as srce]
            [kmet.test-utils :as tu]))

(t/use-fixtures :each tu/with-extension-host)

(t/deftest the-conformance-demo-loads-through-kmet-extension
  (extensions/clear-extensions!)
  (try
    (let [result (extensions/load-extension! "extensions/extension-demo.clj")]
      (t/is (nil? (:error result)) (str "demo failed: " (:error result)))
      (t/is (some #(= "extension-demo.clj" (:name %))
                  (extensions/get-loaded-extensions)))
      (t/is (some? (commands/find-command "extension-demo")))
      (t/is (some? (tools/get-tool (registry/current) "extension-demo")))
      (t/is (= {:ok true}
               (srce/get (:app-root (extensions/extension-api "extension-demo.clj"))
                         :extension-demo/service))
            "provide! lands on the ancestor scope")
      (t/is (= 1 (count @(:rows (extensions/loaded-record "extension-demo.clj"))))
            "the declarative child row mounted"))
    (finally
      (extensions/unload-all-extensions!))))
