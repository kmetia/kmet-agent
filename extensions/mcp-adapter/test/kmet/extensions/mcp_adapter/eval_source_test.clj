(ns kmet.extensions.mcp-adapter.eval-source-test
  "The eval source mirrors the codemode MCP catalog as verbs: every cached
   tool is callable by its assigned name, lazy-connect semantics match, and
   the lifecycle lives outside the eval surface."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [kmet.app.eval.sources :as eval-sources]
            [kmet.extensions.mcp-adapter.eval-source :as eval-source]
            [kmet.extensions.mcp-adapter.test-util :as tu]
            [kmet.extensions.mcp-adapter.tool-proxy :as proxy]))

(def ^:private config
  {:settings {:tool-prefix :server}
   :mcp-servers {"fs" {:command "bb" :direct-tools ["read_file"]}
                 "web" {:command "bb"}}})

(def ^:private cached
  {"fs" {:tools [{:name "read_file" :description "Read a file"
                  :inputSchema {:type "object"
                                :properties {"path" {:type "string"}}}}
                 {:name "hidden" :description "Not direct"}]}
   "web" {:tools [{:name "web_only" :description "Web only"}]}})

(defn- state [& [cfg]]
  (atom (tu/cached-state (or cfg config) cached (:settings (or cfg config)))))

(deftest all-cached-tools-appear-as-verbs
  (tu/with-agent-dir
    (fn [_]
      (let [st (state)
            source (eval-source/source st (atom false))
            ns-map (get-in source [:ns 'ext.mcp])
            normalized (eval-sources/normalize-source :mcp source)
            names (set (map :name (:verbs normalized)))]
        (testing "only the call gateway helper is present"
          (is (contains? ns-map 'call))
          (is (contains? names "ext.mcp/call"))
          (doseq [verb ['search 'describe]]
            (is (not (contains? ns-map verb)))
            (is (not (contains? names (str "ext.mcp/" verb))))))
        (testing "lifecycle control is not part of the eval surface"
          (doseq [verb ['status 'connect 'disconnect]]
            (is (not (contains? ns-map verb)))
            (is (not (contains? names (str "ext.mcp/" verb))))))
        (testing "every cached MCP tool becomes a verb, direct or not"
          (doseq [verb ['fs_read_file 'fs_hidden 'web_web_only]]
            (is (contains? ns-map verb))
            (is (contains? names (str "ext.mcp/" verb)))))
        (testing "the registration metadata names the same verbs"
          (is (= names (set (eval-source/verb-names st)))))))))

(deftest cached-tool-verbs-use-the-codemode-record-path
  (tu/with-agent-dir
    (fn [_]
      (let [signal (atom false)
            st (state)
            source (eval-source/source st signal)
            verb (get-in source [:ns 'ext.mcp 'fs_read_file])
            seen (atom nil)]
        (with-redefs [proxy/call-mcp-tool
                      (fn [_state server tool args opts]
                        (reset! seen {:server server :tool tool
                                      :args args :opts opts})
                        {:content "read" :is-error false})]
          (is (= {:content "read" :is-error false} (verb {:path "x"})))
          (is (= "fs" (:server @seen)))
          (is (= "read_file" (:tool @seen)))
          (is (= {:path "x"} (:args @seen)))
          (is (= signal (get-in @seen [:opts :signal])))
          (is (= {:type "object" :properties {"path" {:type "string"}}}
                 (get-in @seen [:opts :input-schema])))
          (is (nil? (get-in @seen [:opts :on-update]))))))))

(deftest call-delegates-to-the-proxy-and-forwards-the-signal
  (tu/with-agent-dir
    (fn [_]
      (let [signal (atom false)
            st (state)
            source (eval-source/source st signal)
            call (get-in source [:ns 'ext.mcp 'call])
            seen (atom nil)]
        (with-redefs [proxy/execute
                      (fn [state-atom params on-update opts]
                        (reset! seen {:state state-atom :params params
                                      :on-update on-update :opts opts})
                        {:content "ok" :is-error false})]
          (testing "a plain call passes the tool, args and signal"
            (is (= {:content "ok" :is-error false}
                   (call "web_search" {:query "x"})))
            (is (= {:tool "web_search" :args {:query "x"}} (:params @seen)))
            (is (= signal (get-in @seen [:opts :signal])))
            (is (= :eval (get-in @seen [:opts :surface]))))
          (testing "the server option disambiguates"
            (call "web_search" {:query "x"} {:server "web"})
            (is (= "web" (get-in @seen [:params :server]))))
          (testing "a single map form is unambiguous"
            (is (= {:content "ok" :is-error false}
                   (call {:tool "web_search" :args {:query "m"}
                          :server "web"})))
            (is (= "web" (get-in @seen [:params :server])))
            (is (= {:query "m"} (get-in @seen [:params :args]))))
          (testing "a missing tool is an error, not proxy status/list fallback"
            (with-redefs [proxy/execute (fn [& _] (throw (ex-info "unexpected" {})))]
              (let [r (call {})]
                (is (:is-error r))
                (is (re-find #"Missing required parameter: tool" (:content r)))))))))))

(deftest call-validation-uses-eval-syntax
  (tu/with-agent-dir
    (fn [_]
      (let [call (get-in (eval-source/source (state) (atom false))
                         [:ns 'ext.mcp 'call])
            r (call "web_search" {:query "x"} {:server 1})]
        (is (:is-error r))
        (is (str/includes? (:content r) "(mcp/call) — invalid {:server 1}"))
        (is (not (str/includes? (:content r) "mcp({")))))))

(deftest tool-verbs-carry-generic-discovery-metadata
  (tu/with-agent-dir
    (fn [_]
      (let [cfg {:settings {:tool-prefix :server}
                 :mcp-servers {"fs" {:command "bb"
                                     :search-keywords {"fs_*" ["capture"]}}}}
            st (atom (tu/cached-state
                      cfg
                      {"fs" {:tools [{:name "read_file"
                                      :description "Read a file"
                                      :inputSchema {:type "object"
                                                    :properties {"path" {:type "string"
                                                                         :description "File path"}}
                                                    :required ["path"]}}]}}
                      (:settings cfg)))
            normalized (eval-sources/normalize-source :mcp (eval-source/source st (atom false)))
            value (get-in normalized [:values "ext.mcp/fs_read_file"])]
        (is (= {:type "object"
                :properties {"path" {:type "string" :description "File path"}}
                :required ["path"]}
               (:parameters value)))
        (is (= ["fs" "capture"] (:keywords value)))))))

(deftest a-name-that-is-not-a-readable-symbol-is-skipped
  (tu/with-agent-dir
    (fn [_]
      (let [cfg {:settings {:tool-prefix :none
                            :direct-tools true}
                 :mcp-servers {"digits" {:command "bb"}}}
            st (atom (tu/cached-state cfg
                                      {"digits" {:tools [{:name "9lives"
                                                          :description "Numeric"}]}}
                                      (:settings cfg)))
            source (eval-source/source st (atom false))
            ns-map (get-in source [:ns 'ext.mcp])]
        (is (not (contains? ns-map (symbol "9lives"))))
        (is (contains? ns-map 'call))
        (is (some? (get ns-map 'call)))))))
