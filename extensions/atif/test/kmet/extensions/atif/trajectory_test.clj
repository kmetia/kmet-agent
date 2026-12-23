(ns kmet.extensions.atif.trajectory-test
  (:require [clojure.test :as t]
            [kmet.extensions.atif.trajectory :as trajectory]
            [kmet.net.json :as json]))

(def ^:private ctx
  {:model {:id "zai-org/GLM-5.3-Flash"}
   :thinking-level :low})

(defn- feed [events]
  (reduce (fn [state event] (trajectory/apply-event state event ctx))
          (trajectory/init {:agent-name "kmet" :agent-version "0.6.4"})
          events))

(def ^:private tool-turn
  [{:type :message-start
    :message {:role :user :content [{:type :text :text "do it"}] :timestamp "2026-12-23T16:58:03.961Z"}}
   {:type :message-end
    :message {:role :assistant
              :content []
              :thinking "thinking..."
              :tool-calls [{:id "call_1" :name "bash" :arguments {:command "echo hi"}}]
              :usage {:prompt_tokens 10 :completion_tokens 5 :total_tokens 15
                      :cost {:input 0.0 :output 0.0 :cache-read 0.0 :cache-write 0.0 :total 0.0}}
              :model "zai-org/GLM-5.3-Flash"
              :timestamp "2026-12-23T16:58:04.019Z"}}
   {:type :tool-execution-end
    :tool-call-id "call_1"
    :tool-name "bash"
    :args {:command "echo hi"}
    :result {:content "hi\n" :is-error false}
    :is-error false}
   {:type :message-end
    :message {:role :assistant
              :content [{:type :text :text "done"}]
              :usage {:prompt_tokens 20 :completion_tokens 3 :total_tokens 23
                      :cost {:total 0.25}}
              :model "zai-org/GLM-5.3-Flash"
              :timestamp "2026-12-23T16:58:04.200Z"}}])

(t/deftest turns-messages-and-tool-results-into-atif-steps
  (let [doc (trajectory/document (feed tool-turn))
        [user step1 step2] (:steps doc)]
    (t/is (= "ATIF-v1.6" (:schema_version doc)))
    (t/is (= {:name "kmet" :version "0.6.4" :model_name "zai-org/GLM-5.3-Flash"}
             (:agent doc)))
    (t/is (= {:partial false} (:extra doc)))
    (t/is (= [1 2 3] (mapv :step_id (:steps doc))))
    (t/is (= ["user" "agent" "agent"] (mapv :source (:steps doc))))
    (t/is (= "do it" (:message user)))
    (t/is (= "" (:message step1)))
    (t/is (= "thinking..." (:reasoning_content step1)))
    (t/is (= "low" (:reasoning_effort step1)))
    (t/is (= "zai-org/GLM-5.3-Flash" (:model_name step1)))
    (t/is (= 1 (:llm_call_count step1)))
    (t/is (= [{:tool_call_id "call_1"
               :function_name "bash"
               :arguments {:command "echo hi"}}]
             (:tool_calls step1)))
    (t/is (= {:prompt_tokens 10 :completion_tokens 5 :cost_usd 0.0}
             (:metrics step1)))
    (t/is (= {:results [{:source_call_id "call_1" :content "hi\n"}]}
             (:observation step1)))
    (t/is (= "done" (:message step2)))
    (t/is (= {:total_prompt_tokens 30
              :total_completion_tokens 8
              :total_cached_tokens 0
              :total_cost_usd 0.25
              :total_steps 3}
             (:final_metrics doc)))
    (let [round-trip (json/parse-string (json/generate-string doc) true)]
      (t/is (= 3 (count (:steps round-trip))))
      (t/is (= "ATIF-v1.6" (:schema_version round-trip))))))

(t/deftest failed-and-empty-assistant-messages-stay-valid
  (let [failed (feed [{:type :message-start
                       :message {:role :user :content [{:type :text :text "q"}]}}
                      {:type :message-end
                       :message {:role :assistant :content []
                                 :stop-reason :error
                                 :error-message "provider error"}}])
        empty (feed [{:type :message-start
                      :message {:role :user :content [{:type :text :text "q"}]}}
                     {:type :message-end
                      :message {:role :assistant :content []}}])]
    (t/is (= "provider error" (:message (second (:steps (trajectory/document failed))))))
    (t/is (= 1 (count (:steps (trajectory/document empty)))) "an empty assistant message adds no invalid step")))

(t/deftest tool-arguments-and-errors-are-normalized
  (let [state (feed [{:type :message-end
                      :message {:role :assistant
                                :content [{:type :tool_call
                                           :id "c1"
                                           :name "eval"
                                           :arguments "{\"code\":\"1\"}"}]
                                :model "m"}}
                     {:type :tool-execution-end
                      :tool-call-id "c1"
                      :result {:content "boom" :is-error true}
                      :is-error true}])
        step (first (:steps (trajectory/document state)))]
    (t/is (= [{:tool_call_id "c1" :function_name "eval" :arguments {:code "1"}}]
             (:tool_calls step)))
    (t/is (= {:source_call_id "c1" :content "boom" :extra {:is_error true}}
             (first (get-in step [:observation :results]))))))
