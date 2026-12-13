(ns kmet.extensions.vcc.core-test
  "The bundled VCC extension loads through the real host: it publishes the
   compactor service app-wide, registers session_recall and its eval source, and
   promotes the deferred tool after a compaction."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :as t]
            [kmet.app.events :as events]
            [kmet.app.extensions.core :as extensions]
            [kmet.app.registry :as registry]
            [kmet.app.session.core :as session]
            [kmet.app.tools.registry :as tools]
            [kmet.srce.core :as srce]
            [kmet.test-tmp :as test-tmp]
            [kmet.test-utils :as tu]))

(t/use-fixtures :each tu/with-extension-host)

(defn- load-vcc!
  [config]
  (let [path (if (fs/exists? "src/extension.edn") "src" "extensions/vcc/src")
        result (extensions/load-extension! path config)]
    (t/is (nil? (:error result)) (str "load failed: " (:error result)))
    result))

(t/deftest the-extension-provides-its-compactor-tool-and-eval-source
  (extensions/clear-extensions!)
  (try
    (load-vcc! {:continue-after-threshold-compact false
                :skip-for-providers ["xai"]})
    (let [api (extensions/extension-api "vcc")
          root (:app-root api)
          strategy (srce/get root :compactor/vcc)]
      (t/is (map? strategy) "the compactor service is app-wide")
      (t/is (false? ((:continue-after-threshold-compact? strategy) nil)))
      (t/is (false? ((:available? strategy) {:provider (atom :xai)})))
      (t/is (true? ((:available? strategy) {:provider (atom :opencode-go)})))
      (let [recall (tools/get-tool (registry/current) "session_recall")]
        (t/is (some? recall) "the deferred tool is registered")
        (t/is (= :deferred (:exposure recall))))
      (let [source (first (filter #(= :vcc (:id %))
                                  (tools/get-eval-sources (registry/current))))]
        (t/is (some? source) "the :vcc eval source is registered")
        (t/is (str/includes? (:description source) "vcc/session-recall"))
        (t/is (some? (get-in ((:sources-fn source) {:session nil})
                             [:ns 'ext.vcc 'session-recall]))))
      (extensions/unload-all-extensions!)
      (t/is (nil? (srce/get root :compactor/vcc))
            "unload removes the app-wide service")
      (t/is (nil? (tools/get-tool (registry/current) "session_recall")))
      (t/is (not-any? #(= :vcc (:id %))
                      (tools/get-eval-sources (registry/current)))))
    (finally (extensions/clear-extensions!))))

(t/deftest compaction-promotes-session-recall-through-the-event
  (extensions/clear-extensions!)
  (let [dir (test-tmp/temp-dir! "vcc-core-")
        sess (session/create-session dir)]
    (try
      (load-vcc! {})
      (extensions/set-session! sess)
      (events/emit! (:app-root (extensions/extension-api "vcc"))
                    {:type :session-compact :reason :threshold})
      (t/is (= ["session_recall"]
               (vec (distinct (mapcat #(get-in % [:data :names])
                                      (session/get-custom-entries sess :tool-load))))))
      (finally
        (extensions/set-session! nil)
        (extensions/clear-extensions!)
        (fs/delete-tree dir)))))
