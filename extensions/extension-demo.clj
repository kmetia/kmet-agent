(ns kmet.extensions.extension-demo
  "Conformance demo for kmet.extension: a command, a tool, a service and a
   declarative child row use only the extension facade. It is not loaded by
   default; compose :ext/extension-demo to try it."
  (:require [kmet.extension :as ext]))

(def child
  {:name :extension-demo/child
   :apply (fn [_ctx _config] nil)})

(def plugin
  {:name :ext/extension-demo
   :rows [{:id :extension-demo/child
           :plugin #'child}]
   :apply
   (fn [_ctx api]
     (ext/register-command!
      api
      {:name "extension-demo"
       :description "Conformance command registered through kmet.extension."
       :handler (fn [_ctx args]
                  (str "extension-demo: " (if (seq args) args "ready")))})
     (ext/register-tool!
      api
      {:name "extension-demo"
       :label "Extension demo"
       :description "Return the text it was given."
       :parameters {:type "object"
                    :properties {"text" {:type "string"
                                         :description "Text to echo"}}
                    :required ["text"]}
       :execute (fn [args _on-update _signal _ctx]
                  {:content (str "extension-demo: " (:text args))
                   :is-error false})})
     (ext/provide! api :extension-demo/service {:ok true}
                   {:in (ext/app-root api)})
     nil)})
