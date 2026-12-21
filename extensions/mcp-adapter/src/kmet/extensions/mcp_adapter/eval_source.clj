(ns kmet.extensions.mcp-adapter.eval-source
  "The adapter's eval source: one `mcp/<name>` verb per cached MCP tool,
   built from the same catalog records as the codemode tool source (lazy
   connect, backoff, output guard and cancellation match), plus direct
   resource verbs when enabled. The dynamic `call` helper remains for
   call-by-name and disambiguation; tool discovery is the generic eval help
   (`(help :mcp)`, `(help \"query\")`, `(help 'mcp/name)`). Every call
   carries the eval call's cancel signal."
  (:require [kmet.extension :as ext]
            [kmet.extensions.mcp-adapter.tool-proxy :as proxy]
            [kmet.extensions.mcp-adapter.tool-surface :as surface]))

(def ^:private gateway-names
  "Names reserved by the gateway; a cached tool with one of these names is
   not exposed as a verb (call still reaches it)."
  #{"call"})

(def ^:private source-description
  (str "MCP tools as verbs from the cached catalog: one mcp/<name> per "
       "cached tool, lazy-connecting on call. (help :mcp) lists them, "
       "(help \"query\") searches them, and (help 'mcp/name) shows parameters; "
       "(mcp/call \"tool\" args) invokes by name."))

(def ^:private call-description
  (str "Call an MCP tool by name (raw or prefixed), or pass one map "
       "{:tool :args :server}. OPTS: {:server \"name\"} to "
       "disambiguate or lazy-connect an uncached tool. Returns the kmet "
       "result map."))

(defn- verb-symbol
  "NAME as a readable Clojure symbol, or nil when it is not one (a bare
   numeric-leading tool name under :tool-prefix :none)."
  [name]
  (when (re-matches #"[A-Za-z_][A-Za-z0-9_]*" (str name))
    (symbol name)))

(defn- verb
  "Attach eval-verb metadata DOC/ARGLISTS and optional EXTRA (:parameters,
   :keywords) to F."
  ([doc arglists f] (verb doc arglists f nil))
  ([doc arglists f extra]
   (with-meta f (merge {:doc doc :arglists arglists} extra))))

(defn- verb-meta
  "The optional eval-source metadata map for PARAMETERS and KEYWORDS."
  [parameters keywords]
  (cond-> {}
    (some? parameters) (assoc :parameters parameters)
    (seq keywords) (assoc :keywords (vec keywords))))

(defn- call
  [state signal tool args opts]
  (if (some? tool)
    (proxy/execute state
                   (cond-> {:tool tool :args args}
                     (:server opts) (assoc :server (:server opts)))
                   nil
                   {:signal signal :surface :eval})
    {:content "Missing required parameter: tool" :is-error true}))

(defn- call-verb
  "The exposed mcp/call fn returning the kmet result map."
  [state signal]
  (fn
    ([tool]
     (if (map? tool)
       (call state signal (:tool tool) (:args tool) (select-keys tool [:server]))
       (call state signal tool nil nil)))
    ([tool args] (call state signal tool args nil))
    ([tool args opts] (call state signal tool args opts))))

(defn- tool-verb
  "One cached MCP tool record as a synchronous eval verb; shares the
   codemode tool-source record path for lazy connect, backoff, output
   guard and cancellation. Carries the tool's input schema and search
   keywords (including its server) as eval-source metadata."
  [signal {:keys [description execute parameters keywords server]}]
  (verb (or description "(no description)") '([] [args])
        (fn
          ([] (execute {} nil signal nil))
          ([args] (execute args nil signal nil)))
        (verb-meta parameters (remove nil? (cons server keywords)))))

(defn- resource-verb
  "One direct resource read tool as a synchronous eval verb."
  [state signal spec]
  (verb (or (:description spec) (str "Call MCP tool " (:original spec) "."))
        '([] [args])
        (fn
          ([] (surface/execute-spec state spec nil {:signal signal}))
          ([args] (surface/execute-spec state spec args {:signal signal})))
        (verb-meta (:input-schema spec) (when (:server spec) [(:server spec)]))))

(defn- resource-spec?
  [spec]
  (or (:resource-uri spec) (:resource-template spec)))

(defn- exposed-symbol
  "The readable non-gateway symbol NAME is exposed under, or nil."
  [name]
  (let [name (str name)
        sym (verb-symbol name)]
    (when (and sym (not (contains? gateway-names name)))
      sym)))

(defn- verb-map
  "Convert [NAME VALUE] entries into readable non-gateway verb symbols via
   WRAP."
  [wrap entries]
  (into {}
        (keep (fn [[name value]]
                (when-let [sym (exposed-symbol name)]
                  [sym (wrap value)])))
        entries))

(defn- tool-entries
  "The cached MCP tool entries for STATE's enabled, configured servers."
  [state]
  (proxy/script-tool-records @state))

(defn- resource-entries
  "The direct resource entries for STATE."
  [state]
  (for [spec (surface/direct-tools-specs state)
        :when (resource-spec? spec)]
    [(:prefixed spec) spec]))

(defn- tool-verbs
  [state signal]
  (verb-map #(tool-verb signal %) (tool-entries state)))

(defn- resource-verbs
  [state signal]
  (verb-map #(resource-verb state signal %) (resource-entries state)))

(defn verb-names
  "The canonical verb names the :mcp source exposes for STATE: the call
   helper plus each readable cached tool and direct resource. Reads the
   cached catalog only and never connects."
  [state]
  (let [names (->> (concat (map first (tool-entries state))
                           (map first (resource-entries state)))
                   (keep exposed-symbol)
                   distinct
                   sort)]
    (into ["ext.mcp/call"]
          (map #(str "ext.mcp/" %))
          names)))

(defn source
  "The eval source value for STATE and the eval call's SIGNAL: one
   `mcp/<name>` verb per cached MCP tool (the same records the codemode
   tool source exposes), direct resource verbs, plus the call helper."
  [state signal]
  {:doc source-description
   :ns {'ext.mcp (assoc (merge (tool-verbs state signal)
                               (resource-verbs state signal))
                        'call (verb call-description
                                    '([tool] [tool args] [tool args opts])
                                    (call-verb state signal)))}})

(defn sync!
  "Register or drop the eval source from the adapter STATE: present unless
   settings :eval-source is false. Re-registering replaces the source; the
   source reads the catalog per eval call, so no catalog sync is needed."
  [api state]
  (if (not= false (:eval-source (:settings (:config @state))))
    (ext/register-eval-source! api :mcp
                               (fn [ctx]
                                 (source state (:signal ctx)))
                               {:description source-description
                                :verb-names (fn [] (verb-names state))})
    (ext/unregister-eval-source! api :mcp)))
