(ns kmet.extensions.mcp-adapter.eval-source
  "The adapter's eval source: one `mcp/<name>` verb per cached MCP tool,
   built from the same catalog records as the codemode tool source (lazy
   connect, backoff, output guard and cancellation match), plus direct
   resource verbs when enabled. The dynamic gateway helpers (`search`,
   `describe`, `call`) remain for call-by-name and schema discovery. Every
   call carries the eval call's cancel signal."
  (:require [kmet.extension :as ext]
            [kmet.extensions.mcp-adapter.tool-proxy :as proxy]
            [kmet.extensions.mcp-adapter.tool-surface :as surface]))

(def ^:private gateway-names
  "Names reserved by the gateway; a cached tool with one of these names is
   not exposed as a verb (call still reaches it)."
  #{"call" "search" "describe"})

(def ^:private source-description
  (str "MCP tools as verbs from the cached catalog: one mcp/<name> per "
       "cached tool, lazy-connecting on call. (mcp/search \"query\") "
       "ranks tools; (mcp/describe \"tool\") shows parameters; "
       "(mcp/call \"tool\" args) invokes by name."))

(defn- verb-symbol
  "NAME as a readable Clojure symbol, or nil when it is not one (a bare
   numeric-leading tool name under :tool-prefix :none)."
  [name]
  (when (re-matches #"[A-Za-z_][A-Za-z0-9_]*" (str name))
    (symbol name)))

(defn- verb
  "Attach eval-verb metadata DOC/ARGLISTS to FN."
  [doc arglists f]
  (with-meta f {:doc doc :arglists arglists}))

(defn- gateway-result
  "Run a gateway mode through the proxy and return its text."
  ([state params] (gateway-result state params nil))
  ([state params opts]
   (let [result (proxy/execute state params nil opts)]
     (if (:is-error result)
       (throw (ex-info (str (:content result))
                       {:type :mcp/call-failed :result result}))
       (:content result)))))

(defn- call
  [state signal tool args opts]
  (if (some? tool)
    (proxy/execute state
                   (cond-> {:tool tool :args args}
                     (:server opts) (assoc :server (:server opts)))
                   nil
                   {:signal signal :surface :eval})
    {:content "Missing required parameter: tool" :is-error true}))

(defn- search
  [state query opts]
  (gateway-result state
                  (cond-> {:search query}
                    (:server opts) (assoc :server (:server opts))
                    (some? (:regex opts)) (assoc :regex (:regex opts))
                    (some? (:include-schemas opts)) (assoc :includeSchemas
                                                           (:include-schemas opts))
                    (some? (:limit opts)) (assoc :limit (:limit opts))
                    (some? (:offset opts)) (assoc :offset (:offset opts)))
                  {:surface :eval}))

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
   guard and cancellation."
  [signal {:keys [description execute]}]
  (verb (or description "(no description)") '([] [args])
        (fn
          ([] (execute {} nil signal nil))
          ([args] (execute args nil signal nil)))))

(defn- resource-verb
  "One direct resource read tool as a synchronous eval verb."
  [state signal spec]
  (verb (or (:description spec) (str "Call MCP tool " (:original spec) "."))
        '([] [args])
        (fn
          ([] (surface/execute-spec state spec nil {:signal signal}))
          ([args] (surface/execute-spec state spec args {:signal signal})))))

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
  "The canonical verb names the :mcp source exposes for STATE: the gateway
   helpers plus each readable cached tool and direct resource. Reads the
   cached catalog only and never connects."
  [state]
  (let [names (->> (concat (map first (tool-entries state))
                           (map first (resource-entries state)))
                   (keep exposed-symbol)
                   distinct
                   sort)]
    (into ["ext.mcp/call" "ext.mcp/describe" "ext.mcp/search"]
          (map #(str "ext.mcp/" %))
          names)))

(defn- gateway-verbs
  [state signal]
  {'call (verb "Call an MCP tool by name (raw or prefixed), or pass one map {:tool :args :server}. OPTS: {:server \"name\"} to disambiguate or lazy-connect an uncached tool. Returns the kmet result map."
               '([tool] [tool args] [tool args opts])
               (call-verb state signal))
   'search (verb "Ranked MCP tool search; each hit prints its mcp/call example. OPTS: :server :regex :include-schemas :limit :offset. Returns text."
                 '([query] [query opts])
                 (fn
                   ([query] (search state query nil))
                   ([query opts] (search state query opts))))
   'describe (verb "Show one MCP tool's parameters and call example by name."
                   '([tool])
                   (fn [tool]
                     (gateway-result state {:describe tool} {:surface :eval})))})

(defn source
  "The eval source value for STATE and the eval call's SIGNAL: one
   `mcp/<name>` verb per cached MCP tool (the same records the codemode
   tool source exposes), direct resource verbs, plus gateway helpers."
  [state signal]
  {:doc source-description
   :ns {'ext.mcp (merge (gateway-verbs state signal)
                        (tool-verbs state signal)
                        (resource-verbs state signal))}})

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
