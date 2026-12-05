(ns kmet.tasks.deps-test
  (:require [clojure.test :refer [deftest is]]
            [kmet.tasks.build :as build]
            [kmet.tasks.deps :as deps]))

(def ^:private pins
  [{:lib 'kmet/loader :root "../loader" :sha "111"}
   {:lib 'kmet/ai :root "../ai" :sha "222"}])

(deftest select-pins-by-full-or-short-name
  (is (= pins (#'deps/select-pins pins [])))
  (is (= [(first pins)] (#'deps/select-pins pins ["loader"])))
  (is (= [(second pins)] (#'deps/select-pins pins ["kmet/ai"])))
  (is (= pins (#'deps/select-pins pins ["loader" "loader" "ai"]))
      "duplicate names collapse and order follows the arguments"))

(deftest unknown-dependency-names-the-available-libs
  (try
    (#'deps/select-pins pins ["nope"])
    (is false "an unknown dependency must fail")
    (catch Exception e
      (is (= ::deps/unknown-dependency (:type (ex-data e))))
      (is (= ['kmet/loader 'kmet/ai] (:available (ex-data e))))
      (is (re-find #"available: kmet/loader, kmet/ai" (ex-message e))))))

(deftest check-deps-runs-the-selected-suites
  (let [ran (atom [])
        out (atom "")
        run (fn [{:keys [lib root]}]
              (swap! ran conj lib)
              {:lib lib :root root :exit 0})]
    (with-redefs-fn {#'deps/run-suite! run
                     #'build/pinned-checkouts (fn [] pins)
                     #'build/check-dependency-pins! (fn [_] nil)}
      #(reset! out (with-out-str (deps/check-deps! ["loader"]))))
    (is (= ['kmet/loader] @ran))
    (is (re-find #"All 1 dependency suites passed" @out))))

(deftest check-deps-runs-every-suite-before-failing
  (let [ran (atom [])
        error (atom nil)
        run (fn [{:keys [lib root]}]
              (swap! ran conj lib)
              {:lib lib :root root :exit (if (= lib 'kmet/ai) 1 0)})]
    (with-redefs-fn {#'deps/run-suite! run
                     #'build/pinned-checkouts (fn [] pins)
                     #'build/check-dependency-pins! (fn [_] nil)}
      #(try
         (with-out-str (deps/check-deps! ["loader" "ai"]))
         (catch Exception e (reset! error e))))
    (is (= ['kmet/loader 'kmet/ai] @ran))
    (is (= ::deps/dependency-tests-failed (:type (ex-data @error))))
    (is (= ['kmet/ai] (mapv :lib (:failures (ex-data @error)))))))
