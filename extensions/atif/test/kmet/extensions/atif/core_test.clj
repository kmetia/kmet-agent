(ns kmet.extensions.atif.core-test
  "The bundled ATIF extension loads through the real host and writes one
   valid trajectory document per event that changes it."
  (:require [babashka.fs :as fs]
            [clojure.test :as t]
            [kmet.app.events :as events]
            [kmet.app.extensions.core :as extensions]
            [kmet.net.json :as json]
            [kmet.test-tmp :as test-tmp]
            [kmet.test-utils :as tu]))

(t/use-fixtures :each tu/with-extension-host)

(defn- load-atif! [config]
  (let [path (if (fs/exists? "src/extension.edn") "src" "extensions/atif/src")
        result (extensions/load-extension! path config)]
    (t/is (nil? (:error result)) (str "load failed: " (:error result)))
    result))

(t/deftest writes-trajectory-on-events
  (extensions/clear-extensions!)
  (let [dir (test-tmp/temp-dir! "atif-core-")
        out (str (fs/path dir "trajectory.json"))]
    (try
      (load-atif! {:path out :agent-version "0.6.4"})
      (let [root (:app-root (extensions/extension-api "atif"))]
        (events/emit! root {:type :message-start
                            :message {:role :user :content [{:type :text :text "hi"}]}})
        (t/is (fs/exists? out) "the first user message publishes a valid file")
        (events/emit! root {:type :message-end
                            :message {:role :assistant
                                      :content [{:type :text :text "hello"}]
                                      :model "hlb/model"
                                      :usage {:prompt_tokens 1 :completion_tokens 2
                                              :cost {:total 0.1}}}})
        (events/emit! root {:type :tool-execution-end
                            :tool-call-id "missing"
                            :result {:content "ignored"}})
        (let [doc (json/parse-string (slurp out) true)]
          (t/is (= "ATIF-v1.6" (:schema_version doc)))
          (t/is (= "0.6.4" (get-in doc [:agent :version])))
          (t/is (= [1 2] (mapv :step_id (:steps doc))))
          (t/is (= ["user" "agent"] (mapv :source (:steps doc))))
          (t/is (= "hello" (:message (second (:steps doc)))))
          (t/is (= 0.1 (get-in doc [:final_metrics :total_cost_usd]))))
        (extensions/unload-all-extensions!)
        (events/emit! root {:type :message-start
                            :message {:role :user :content [{:type :text :text "after unload"}]}})
        (t/is (= 2 (count (:steps (json/parse-string (slurp out) true))))
              "unload stops writing"))
      (finally
        (extensions/clear-extensions!)
        (fs/delete-tree dir)))))
