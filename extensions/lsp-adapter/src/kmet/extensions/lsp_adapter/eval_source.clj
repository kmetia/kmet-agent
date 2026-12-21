(ns kmet.extensions.lsp-adapter.eval-source
  "The adapter's eval source: `request` plus one verb per LSP operation.
   Every verb forwards the eval cwd and cancel signal through the lsp tool's
   execute; construction only builds closures."
  (:require [kmet.extensions.lsp-adapter.tools :as tools]))

(def source-description
  "LSP: (lsp/request {:operation ... :path ...}) plus definition,
   references, hover, document-symbol, workspace-symbol, implementation,
   prepare-call-hierarchy, incoming-calls, outgoing-calls and diagnostics.
   Paths resolve against the eval cwd; verbs return the tool result map.")

(def ^:private operation-verbs
  {'definition "definition"
   'references "references"
   'hover "hover"
   'document-symbol "documentSymbol"
   'workspace-symbol "workspaceSymbol"
   'implementation "implementation"
   'prepare-call-hierarchy "prepareCallHierarchy"
   'incoming-calls "incomingCalls"
   'outgoing-calls "outgoingCalls"
   'diagnostics "diagnostics"})

(defn source-verb-names
  "The canonical eval verb names the :lsp source contributes, for the prompt
   manifest."
  []
  (into ["ext.lsp/request"]
        (map #(str "ext.lsp/" (name %)))
        (keys operation-verbs)))

(def ^:private request-doc
  (str "Run one LSP request with an args map "
       "{:operation \"definition\" :path \"...\" :line 1 :character 1}. "
       "Returns the tool result map."))

(defn- verb
  "The eval verb for RUN: OP is the injected :operation (nil for
   request) and DOC the help text."
  [run op doc]
  (with-meta
    (fn
      ([] (run op {}))
      ([args] (run op args)))
    {:doc doc
     :arglists '([] [args])}))

(defn source
  "The eval source value for STATE, CWD and SIGNAL. Every verb calls the
   lsp tool's execute with CWD and SIGNAL; construction only builds
   closures."
  [state cwd signal]
  (let [run (fn [operation args]
              (tools/execute state signal
                             (cond-> (or args {})
                               operation (assoc :operation operation))
                             cwd))]
    {:doc source-description
     :ns {'ext.lsp
          (into {'request (verb run nil request-doc)}
                (map (fn [[sym operation]]
                       [sym (verb run operation
                                  (str "LSP " operation " request; "
                                       "ARGS is the tool args map. "
                                       "Returns the tool result map."))]))
                operation-verbs)}}))
