(ns kmet.extensions.atif.trajectory
  "Pure conversion of kmet loop events into an ATIF trajectory document.

   The extension's event handler keeps one state map per process and feeds it
   the public loop events (:message-start, :message-end, :tool-execution-end);
   this namespace only derives the next state and renders the ATIF JSON-ready
   map. Steps are stored without step_id and numbered when the document is
   built, so a step's observation can be updated by its tool call id."
  (:require [clojure.string :as str]
            [kmet.net.json :as json]))

(def schema-version "ATIF-v1.6")

(defn init
  "Fresh trajectory state for one kmet process."
  [{:keys [agent-name agent-version]}]
  {:agent-name (or agent-name "kmet")
   :agent-version (or agent-version "dev")
   :model-name nil
   :steps []
   :tool-steps {}})

(defn- as-keyword [x]
  (cond
    (keyword? x) x
    (string? x) (keyword x)
    :else nil))

(defn- text-content
  "Plain text of a message content value (string or block vector)."
  [content]
  (cond
    (string? content) content
    (sequential? content) (str/join (keep (fn [block]
                                            (when (= :text (as-keyword (:type block)))
                                              (str (:text block))))
                                          content))
    :else ""))

(defn- image-part
  "ATIF image content part for a kmet image block; nil when it has no data."
  [{:keys [mime-type data]}]
  (when (and (string? data) (not (str/blank? data)))
    (let [mime (or mime-type "image/png")
          mime (if (#{"image/jpeg" "image/png" "image/gif" "image/webp"} mime)
                 mime
                 "image/png")]
      {:type "image"
       :source {:media_type mime
                :path (str "data:" mime ";base64," data)}})))

(defn- content-part [block]
  (case (as-keyword (:type block))
    :text {:type "text" :text (str (:text block))}
    :image (image-part block)
    nil))

(defn- user-message [content]
  (if (string? content)
    content
    (let [parts (->> content (keep content-part) vec)]
      (cond
        (empty? parts) ""
        (and (= 1 (count parts)) (= "text" (:type (first parts)))) (:text (first parts))
        :else parts))))

(defn- reasoning-content [m]
  (let [from-blocks (->> (:content m)
                         (filter #(= :thinking (as-keyword (:type %))))
                         (map :thinking)
                         (remove str/blank?)
                         (str/join "\n"))
        thinking (when (string? (:thinking m)) (:thinking m))]
    (->> [thinking from-blocks]
         (remove str/blank?)
         (str/join "\n"))))

(defn- parse-arguments [args]
  (cond
    (map? args) args
    (string? args) (try
                     (let [parsed (json/parse-string args true)]
                       (if (map? parsed) parsed {}))
                     (catch Exception _ {}))
    :else {}))

(defn- tool-call-entry [idx call]
  (let [id (or (:id call) (:tool-call-id call))
        name (or (:name call) (:tool-name call) "unknown")
        args (or (:arguments call) (:input call))]
    {:tool_call_id (if (and (string? id) (not (str/blank? id)))
                     id
                     (str "call-" idx))
     :function_name (if (string? name) name (str name))
     :arguments (parse-arguments args)}))

(defn- message-tool-calls [m]
  (let [top (:tool-calls m)
        blocks (->> (:content m)
                    (filter #(contains? #{:tool_call :tool_use} (as-keyword (:type %)))))]
    (->> (concat top blocks)
         (keep-indexed (fn [idx call] (when (map? call) (tool-call-entry idx call))))
         vec)))

(defn- usage-metrics [usage]
  (when (map? usage)
    (let [prompt (or (:prompt_tokens usage) (:input_tokens usage))
          completion (or (:completion_tokens usage) (:output_tokens usage))
          cached (or (get-in usage [:prompt_tokens_details :cached_tokens])
                     (get-in usage [:input_tokens_details :cached_tokens])
                     (:cache-read usage)
                     (:cache_read_input_tokens usage))
          cost (let [c (:cost usage)] (if (map? c) (:total c) c))]
      (cond-> {}
        (number? prompt) (assoc :prompt_tokens (long prompt))
        (number? completion) (assoc :completion_tokens (long completion))
        (number? cached) (assoc :cached_tokens (long cached))
        (number? cost) (assoc :cost_usd (double cost))))))

(defn- timestamp-of [m]
  (let [t (:timestamp m)]
    (when (and (string? t) (not (str/blank? t))) t)))

(defn- ctx-model [ctx]
  (let [m (:model ctx)]
    (cond
      (string? m) m
      (map? m) (let [id (:id m)] (when id (if (keyword? id) (name id) (str id))))
      :else nil)))

(defn- ctx-effort [ctx]
  (let [e (:thinking-level ctx)]
    (cond
      (keyword? e) (name e)
      (string? e) e
      :else nil)))

(defn- user-event [state event]
  (let [m (:message event)]
    (if (= :user (as-keyword (:role m)))
      (let [step (cond-> {:source "user"
                          :message (user-message (:content m))}
                   (timestamp-of m) (assoc :timestamp (timestamp-of m)))]
        (update state :steps conj step))
      state)))

(defn- assistant-step [state m ctx]
  (let [text (text-content (:content m))
        error-text (when (string? (:error-message m)) (:error-message m))
        message (if (str/blank? text) (or error-text "") text)
        reasoning (reasoning-content m)
        tool-calls (message-tool-calls m)
        usage (usage-metrics (:usage m))
        model (or (:model m) (ctx-model ctx))
        effort (ctx-effort ctx)
        has-content? (or (not (str/blank? message))
                         (not (str/blank? reasoning))
                         (seq tool-calls))]
    (if-not has-content?
      state
      (let [step (cond-> {:source "agent"
                          :message message
                          :llm_call_count 1}
                   (timestamp-of m) (assoc :timestamp (timestamp-of m))
                   (not (str/blank? reasoning)) (assoc :reasoning_content reasoning)
                   (seq tool-calls) (assoc :tool_calls tool-calls)
                   (and (string? model) (not (str/blank? model))) (assoc :model_name model)
                   (and (string? effort) (not (str/blank? effort))) (assoc :reasoning_effort effort)
                   (seq usage) (assoc :metrics usage))
            idx (count (:steps state))
            tool-map (into {} (map (fn [call] [(:tool_call_id call) idx]) tool-calls))]
        (cond-> (-> state
                    (update :steps conj step)
                    (update :tool-steps merge tool-map))
          (and (string? model) (not (str/blank? model))) (assoc :model-name model))))))

(defn- result-content [result]
  (let [content (if (map? result) (:content result) result)]
    (cond
      (string? content) content
      (sequential? content) (text-content content)
      (nil? content) ""
      :else (pr-str content))))

(defn- tool-end-event [state event]
  (let [call-id (:tool-call-id event)]
    (if-let [idx (get (:tool-steps state) call-id)]
      (let [content (result-content (:result event))
            result (cond-> {:source_call_id call-id
                            :content content}
                     (:is-error event) (assoc :extra {:is_error true}))]
        (update-in state [:steps idx :observation :results] (fnil conj []) result))
      state)))

(defn apply-event
  "Next state after one bus EVENT; unknown events and deltas leave it alone."
  [state event ctx]
  (case (:type event)
    :message-start (user-event state event)
    :message-end (assistant-step state (:message event) ctx)
    :tool-execution-end (tool-end-event state event)
    state))

(defn- sum-metric [steps k]
  (reduce + 0 (keep #(get-in % [:metrics k]) steps)))

(defn- final-metrics [steps]
  {:total_prompt_tokens (long (sum-metric steps :prompt_tokens))
   :total_completion_tokens (long (sum-metric steps :completion_tokens))
   :total_cached_tokens (long (sum-metric steps :cached_tokens))
   :total_cost_usd (double (sum-metric steps :cost_usd))
   :total_steps (count steps)})

(defn document
  "The ATIF document for STATE, or nil before the first event."
  [{:keys [agent-name agent-version model-name steps]}]
  (when (seq steps)
    {:schema_version schema-version
     :agent (cond-> {:name agent-name :version agent-version}
              model-name (assoc :model_name model-name))
     :steps (vec (map-indexed (fn [idx step] (assoc step :step_id (inc idx))) steps))
     :final_metrics (final-metrics steps)
     :extra {:partial false}}))
