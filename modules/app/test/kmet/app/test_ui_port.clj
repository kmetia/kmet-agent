(ns kmet.app.test-ui-port
  "Front-end extension binding + UI provider contract: a session's
   front-end surface carries its kind (ctx.mode / ctx.has-ui) and port,
   the headless port auto-answers, and there is no process-wide install."
  (:require [clojure.test :as t :refer [deftest testing]]
            [kmet.app.extensions.core :as ex]
            [kmet.app.front-end :as front-end]
            [kmet.app.hub :as hub]
            [kmet.app.ui-port :as ui-port]
            [kmet.test-utils :as tu]))

(t/use-fixtures :each
  (fn [f]
    (tu/with-extension-host
      (fn []
        (tu/clear-app-registries!)
        (try (f)
             (finally (tu/clear-app-registries!)))))))

(defn- with-front-end [surface f]
  (binding [ex/*agent-context* {:front-end surface}] (f)))

(deftest test-front-end-surface-provides-kind-and-port
  (testing "the session's front-end surface is the read path"
    (with-front-end {:mode :interactive :has-ui true
                     :ui {:notify (fn [_ _] :notified)}}
      (fn []
        (t/is (= :interactive (ex/extension-mode)))
        (t/is (true? (ex/extension-has-ui?)))
        (t/is (= :notified (ex/ui-call :notify "hi" :info)))
        (t/is (nil? (ex/ui-call :missing)))))))

(deftest test-no-context-is-the-headless-default
  (t/is (= :print (ex/extension-mode)))
  (t/is (false? (ex/extension-has-ui?)))
  (t/is (nil? (ex/ui-call :notify "hi" :info))))

(deftest test-front-end-surface-builds-publishes-and-reads
  (let [surface (front-end/surface {:mode :interactive
                                    :ui {:notify (fn [_ _] :notified)}})
        engine {:front-end (atom nil)}]
    (t/is (= :interactive (:mode surface)))
    (t/is (true? (:has-ui surface)))
    (front-end/publish! engine surface)
    (t/is (identical? surface (front-end/read-surface engine)))
    (binding [ex/*agent-context* {:front-end (front-end/read-surface engine)}]
      (t/is (= :notified (ex/ui-call :notify "hi" :info))))))

(deftest test-runtime-capabilities-come-from-the-context
  (with-front-end {:mode :interactive :has-ui true :ui {}}
    (fn []
      (t/is (nil? (ex/runtime-call :get-active-tools)))))
  (binding [ex/*agent-context* {:runtime {:get-active-tools (fn [] [:read])}}]
    (t/is (= [:read] (ex/runtime-call :get-active-tools))))
  (t/is (nil? (ex/runtime-call :get-active-tools))))

(deftest test-build-extension-context-carries-mode-and-port
  (testing "ctx.mode / ctx.has-ui come from the session surface"
    (binding [ex/*agent-context*
              {:front-end {:mode :interactive :has-ui true
                           :ui {:build-context (fn [] {:cwd "/tmp/x"})}}}]
      (let [ctx (ex/build-extension-context)]
        (t/is (= :interactive (:mode ctx)))
        (t/is (true? (:has-ui ctx)))
        (t/is (= "/tmp/x" (:cwd ctx))))))
  (testing "the surface's kind wins over a :build-context that restates it"
    (binding [ex/*agent-context*
              {:front-end {:mode :gui :has-ui true
                           :ui {:build-context (fn [] {:mode :print :has-ui false})}}}]
      (let [ctx (ex/build-extension-context)]
        (t/is (= :gui (:mode ctx)))
        (t/is (true? (:has-ui ctx)))))))

(deftest test-headless-port-auto-answers
  (testing "the degraded port answers every capability without a front end"
    (with-front-end {:mode :print :has-ui false :ui (ex/headless-ui-port)}
      (fn []
        (t/is (nil? (ex/ui-notify "hi" :info)))
        (t/is (= "" (ex/ui-get-editor-text)))
        (t/is (false? (ex/ui-get-tools-expanded)))
        (t/is (= :collapsed (ex/ui-get-tool-display-mode)))
        (t/is (= {:success false :error "UI not available"} (ex/ui-set-theme "dark")))
        (t/is (fn? (ex/ui-on-terminal-input (fn [_] nil))))
        (t/is (nil? (deref (ex/ui-custom (fn [_ _ _ _] nil) {}) 100 ::timeout)))
        (t/is (nil? (ex/ui-call :request {:kind :select})))
        (t/is (false? (ex/ui-call :request {:kind :confirm})))))))

(deftest test-headless-port-custom-via-extension-api
  (testing "ext/ui-custom through the headless port resolves instead of nil"
    (with-front-end {:mode :print :has-ui false :ui (ex/headless-ui-port)}
      (fn []
        (t/is (nil? (deref (ex/ui-custom (fn [_ _ _ done] (done nil)) {})
                           100 ::timeout)))))))

(deftest test-hub-ui-advertises-every-output-capability
  (let [port (ui-port/record-port {} (fn [_] nil))]
    (t/is (every? #(fn? (get port %)) ui-port/output-capabilities)
          "record-port implements the whole advertised output set")
    (t/is (every? #(contains? hub/provider-capabilities %)
                  ui-port/output-capabilities)
          "hub-ui advertises every output method it emits")
    (t/is (contains? hub/provider-capabilities :dialogs)
          "and its dialog capability")))
