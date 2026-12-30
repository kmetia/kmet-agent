(ns kmet.app.commands.common
  "Shared helpers for hub command namespaces: hub-operation facade
   access, interaction flow wrappers, one-shot asks and error reporting."
  (:require [kmet.app.commands :as commands]
            [kmet.app.debug :as debug]))

(defn hub-session [ctx]
  (when-let [f (get-in ctx [:hub :session])] (f)))

(defn hub-config [ctx]
  (or (when-let [f (get-in ctx [:hub :config])] (f)) {}))

(defn hub-call [ctx op & args]
  (let [f (get-in ctx [:hub :call])]
    (when f (apply f op args))))

(defn hub-move [ctx op & args]
  (apply (get-in ctx [:hub :move!]) op args))

(defn hub-save [ctx path value]
  ((get-in ctx [:hub :save-setting!]) path value))

(defn short-id [id]
  (subs (str id) 0 (min 8 (count (str id)))))

(defn model-full-id [model]
  (str (name (:provider model)) "/" (:id model)))

(defn- flow-runner [ctx label run]
  (fn [flow]
    (try
      (run flow)
      (catch Throwable t
        (debug/log (str "command /" label " flow failed: ") t)
        (commands/call-ui (:ui ctx) :warning
                          (str label ": "
                               (or (ex-message t) (str t))))
        nil))))

(defn start-flow!
  "Start RUN as a hub interaction flow; report when the front end has no flow
   support. Returns nil. OPTS are the flow options (e.g. `:kind`)."
  ([ctx label run] (start-flow! ctx label nil run))
  ([ctx label opts run]
   (if-let [start! (get-in ctx [:interaction :start!])]
     (do
       (if opts
         (start! opts (flow-runner ctx label run))
         (start! (flow-runner ctx label run)))
       nil)
     (do
       (commands/call-ui (:ui ctx) :warning
                         (str "/" label
                              " is unavailable: this front end has no interaction flow support."))
       nil))))

(defn safe!
  "Run F, reporting a thrown error through the command UI as LABEL's failure."
  [ctx label f]
  (try
    (f)
    (catch Throwable t
      (debug/log (str "command " label " failed: ") t)
      (commands/call-ui (:ui ctx) :warning
                        (str label ": " (or (ex-message t) (str t))))
      nil)))

(defn answer-value
  "The value of an answered, non-cancelled flow step result, or nil."
  [result]
  (when (and (= :answered (:reason result))
             (not (true? (:cancelled (:answer result)))))
    (:value result)))

(defn ask-value [flow request]
  (answer-value ((:ask! flow) request)))

(defn ask-select
  "Ask FLOW for one item. Returns the selected value, or nil on cancel."
  [flow {:keys [title message items default view cancel-value]}]
  (ask-value flow (cond-> {:kind :select :title title :items items}
                    message (assoc :message message)
                    (some? default) (assoc :default default)
                    (some? view) (assoc :view view)
                    (some? cancel-value) (assoc :cancel-value cancel-value))))

(defn ask-form
  "Ask FLOW for a form answer. Returns {:values ... :action ...}, or nil."
  [flow request]
  (let [result ((:ask! flow) (assoc request :kind :form))]
    (when (and (= :answered (:reason result))
               (not (true? (:cancelled (:answer result)))))
      {:values (:value result)
       :action (get-in result [:answer :action])})))
