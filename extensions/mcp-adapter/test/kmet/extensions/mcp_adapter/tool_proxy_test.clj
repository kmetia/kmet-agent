(ns kmet.extensions.mcp-adapter.tool-proxy-test
  "The proxy tool's invocation surface (§9.1-9.2): param coercion and
   validation, the sandbox tool records, and dispatch over a state atom
   with no live connections."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [kmet.host.concurrent]
            [kmet.mcp.client :as mcp-client]
            [kmet.mcp.transport :as transport]
            [kmet.extensions.mcp-adapter.test-util :as tu]
            [kmet.extensions.mcp-adapter.tool-proxy :as proxy]))

;; ─── Param coercion ───────────────────────────────────────────────────────

(deftest flag-coercion
  (is (true? (proxy/flag true)))
  (is (false? (proxy/flag false)))
  (is (true? (proxy/flag "true")))
  (is (false? (proxy/flag "false")))
  (testing "anything else passes through (truthy for the dispatch)"
    (is (= "yes" (proxy/flag "yes")))
    (is (= 1 (proxy/flag 1)))))

(defn- state-atom
  "A state atom whose lazy connect fails (no spawn): the server exists but
   never connects."
  [config cached]
  (atom (assoc (if cached
                 (tu/cached-state config cached (:settings config))
                 (tu/relay-state config))
               :ensure-connected-fn (fn [_] (throw (ex-info "no connect" {})))
               :disconnect-fn (fn [_] nil))))

(def ^:private config
  {:settings {:tool-prefix :server}
   :mcp-servers {"fs" {:command "bb"}
                 "web" {:command "bb"}}})

(def ^:private cached
  {"fs" {:tools [{:name "read_file" :description "Read a file"
                  :inputSchema {:type "object"
                                :properties {"path" {:type "string"}}}}
                 {:name "amb" :description "Also on web"}]
         :resource-templates [{:name "project" :uriTemplate "file:///{p}"}]}
   "web" {:tools [{:name "amb" :description "Also on fs"}]}})

;; ─── Param validation ─────────────────────────────────────────────────────

(deftest validate-params
  (tu/with-agent-dir
    (fn [_]
      (let [st (state-atom config cached)
            run #(proxy/execute st %)]
        (testing "a non-string tool is rejected with the expected type"
          (let [r (run {:tool {"name" "echo"}})]
            (is (true? (:is-error r)))
            (is (str/includes? (:content r) "expected a string"))))
        (testing "removed proxy modes are rejected with discovery guidance"
          (let [r (run {:search "echo"})]
            (is (true? (:is-error r)))
            (is (str/includes? (:content r) "mcp({ search: ... }) is no longer supported"))
            (is (str/includes? (:content r) "mcp({ server"))))
        (testing "unknown params are rejected without dispatch"
          (let [r (run {:tool "read_file" :foo "x"})]
            (is (true? (:is-error r)))
            (is (str/includes? (:content r) "unknown parameter; expected"))
            (is (not (str/includes? (:content r) "not connected")))))
        (testing "removed and unknown params are rejected even when nil"
          (is (true? (:is-error (run {:search nil}))))
          (is (true? (:is-error (run {:foo nil}))))
          (is (true? (:is-error (run {"search" "echo"}))))
          (is (true? (:is-error (run {:includeSchemas true})))))
        (testing "the eval surface rejects removed modes in eval syntax"
          (let [r (proxy/execute st {:search "x"} nil {:surface :eval})]
            (is (true? (:is-error r)))
            (is (str/includes? (:content r) "(mcp/call) — search is no longer supported"))
            (is (str/includes? (:content r) "help :mcp"))))
        (testing "the eval surface rejects proxy-only keys as unknown"
          (let [r (proxy/execute st {:connect "fs"} nil {:surface :eval})]
            (is (true? (:is-error r)))
            (is (str/includes? (:content r) "unknown parameter"))))
        (testing "the eval surface renders an invalid param in eval syntax"
          (is (str/includes?
               (:content (proxy/execute st {:server 1} nil {:surface :eval}))
               "(mcp/call) — invalid {:server 1}")))
        (testing "valid params pass validation into the dispatch"
          (is (false? (:is-error (run {})))))))))

;; ─── Dispatch with no live connection ─────────────────────────────────────

(deftest dispatch-read-only-modes
  (tu/with-agent-dir
    (fn [_]
      (let [st (state-atom config cached)]
        (testing "no params prints the status"
          (is (str/starts-with? (:content (proxy/execute st {})) "fs (")))
        (testing "list reads the cache"
          (is (str/includes? (:content (proxy/execute st {:list "fs"}))
                             "fs_read_file")))
        (testing "server: lists that server"
          (is (str/includes? (:content (proxy/execute st {:server "web"}))
                             "web_amb")))
        (testing "the eval surface names generic help discovery"
          (is (= {:content "Tool \"nope\" not found. Use (help :mcp) to find tools."
                  :is-error true}
                 (proxy/execute st {:tool "nope"} nil {:surface :eval}))))
        (testing "a missing eval server points at cached tools, not a server list"
          (let [r (proxy/execute st {:tool "read_file" :server "missing"} nil
                                 {:surface :eval})]
            (is (str/includes? (:content r) "Use (help :mcp) to see cached MCP tools."))
            (is (not (str/includes? (:content r) "available servers")))))
        (testing "disconnect answers without a connection"
          (is (= {:content "Disconnected \"fs\"." :is-error false}
                 (proxy/execute st {:disconnect "fs"}))))))))

(deftest dispatch-tool-resolution
  (tu/with-agent-dir
    (fn [_]
      (let [st (state-atom config cached)]
        (testing "an unknown tool names tool_search"
          (is (= {:content "Tool \"nope\" not found. Use tool_search to find tools."
                  :is-error true}
                 (proxy/execute st {:tool "nope"}))))
        (testing "a name on two servers must be disambiguated"
          (let [r (proxy/execute st {:tool "amb"})]
            (is (true? (:is-error r)))
            (is (str/includes? (:content r) "matches multiple servers"))))
        (testing "a resolved tool with a dead connection reports the connect error"
          (let [r (proxy/execute st {:tool "read_file"})]
            (is (true? (:is-error r)))
            (is (str/includes? (:content r) "not connected"))))
        (testing "connect reports a failed connect"
          (let [r (proxy/execute st {:connect "fs"})]
            (is (true? (:is-error r)))
            (is (str/includes? (:content r) "Failed to connect to \"fs\""))))))))

(deftest dispatch-honors-the-failure-backoff
  (tu/with-agent-dir
    (fn [_]
      (let [attempts (atom 0)
            state (tu/cached-state config cached (:settings config))
            st (atom (assoc state
                            :ensure-connected-fn (fn [_] (swap! attempts inc) nil)
                            :disconnect-fn (fn [_] nil)))]
        (reset! (get-in @st [:servers "fs" :failed-at])
                (- (kmet.host.concurrent/monotonic-ms) 5000))
        (let [r (proxy/execute st {:tool "read_file"})]
          (testing "a lazy use inside the backoff window fails without a retry"
            (is (true? (:is-error r)))
            (is (zero? @attempts))))
        (testing "outside the window the connect is attempted again"
          (reset! (get-in @st [:servers "fs" :failed-at])
                  (- (kmet.host.concurrent/monotonic-ms) 90000))
          (proxy/execute st {:tool "read_file"})
          (is (= 1 @attempts)))))))

;; ─── Sandbox tool records ─────────────────────────────────────────────────

(deftest script-tool-records
  (tu/with-agent-dir
    (fn [_]
      (let [st (state-atom config cached)
            records (proxy/script-tool-records @st)]
        (testing "every cached tool becomes one record under its display name"
          (is (= #{"fs_read_file" "fs_amb" "web_amb"} (set (keys records)))))
        (testing "a record carries the proxy-facing tool shape"
          (let [record (get records "fs_read_file")]
            (is (= "MCP: read_file" (:label record)))
            (is (= "Read a file" (:description record)))
            (is (= "string" (get-in record [:parameters :properties "path" :type])))
            (is (= "fs" (:server record)))
            (is (nil? (:keywords record)))
            (is (true? (:streams? record)))
            (is (fn? (:execute record)))))
        (testing "under :none a name claimed by two servers is dropped, not guessed"
          (let [none-config (assoc config :settings {:tool-prefix :none})
                none-state (state-atom none-config cached)
                none-records (proxy/script-tool-records @none-state)]
            (is (not (contains? none-records "amb")))
            (is (contains? none-records "read_file"))))
        (testing "a disabled server contributes no records"
          (let [disabled (state-atom
                          (assoc config :mcp-servers
                                 {"fs" {:command "bb" :disabled true}})
                          cached)]
            (is (empty? (proxy/script-tool-records @disabled)))))))))

(deftest dispatch-forwards-the-cancel-signal
  (tu/with-agent-dir
    (fn [_]
      (let [signal (atom false)
            st (state-atom config cached)
            seen (atom nil)]
        (with-redefs [proxy/call-mcp-tool
                      (fn [_state _server _tool _args opts]
                        (reset! seen opts)
                        {:content "ok" :is-error false})]
          (is (= {:content "ok" :is-error false}
                 (proxy/execute st {:tool "read_file"} nil {:signal signal})))
          (is (= signal (:signal @seen))))))))

(deftest call-mcp-tool-reports-cancellation
  (tu/with-agent-dir
    (fn [_]
      (let [state (assoc (tu/cached-state config cached (:settings config))
                         :ensure-connected-fn (fn [_] {:transport :streamable-http})
                         :read-state-fn (fn [] nil))]
        (with-redefs [mcp-client/request!
                      (fn [& _] (throw (transport/cancelled-error "tools/call")))]
          (is (= {:content "MCP call cancelled." :is-error true}
                 (proxy/call-mcp-tool state "fs" "read_file" {}))))))))

(deftest a-cancelled-call-returns-before-connecting
  (tu/with-agent-dir
    (fn [_]
      (let [attempts (atom 0)
            state (assoc (tu/cached-state config cached (:settings config))
                         :ensure-connected-fn (fn [_] (swap! attempts inc) nil))]
        (testing "tool call"
          (is (= {:content "MCP call cancelled." :is-error true}
                 (proxy/call-mcp-tool state "fs" "read_file" {}
                                      {:signal (atom true)}))))
        (testing "resource read"
          (is (= {:content "MCP resource read cancelled." :is-error true}
                 (proxy/read-mcp-resource state "fs" "file:///x"
                                          {:signal (atom true)}))))
        (testing "connect"
          (is (= {:content "MCP connect cancelled." :is-error true}
                 (proxy/execute (atom state) {:connect "fs"} nil
                                {:signal (atom true)}))))
        (is (zero? @attempts))))))
