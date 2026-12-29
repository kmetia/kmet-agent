(ns kmet.ui.tui.interactive.test-state
  "kmet.ui.tui.interactive.state: the client-routed resume hint."
  (:require [clojure.test :as t :refer [deftest is testing]]
            [kmet.app.libs.host :as host]
            [kmet.ui.client :as runtime]
            [kmet.ui.tui.interactive.state :as state]))

(deftest format-resume-command-uses-client-and-local-tty
  (testing "the terminal check is local; the resume text comes from the attached client"
    (let [engine {:tui-client :conn}]
      (with-redefs [host/stdout-tty? (constantly false)
                    runtime/resume-command (fn [_ _]
                                             (throw (ex-info "must not ask" {})))]
        (is (nil? (state/format-resume-command engine))))
      (with-redefs [host/stdout-tty? (constantly true)
                    runtime/resume-command (fn [e tty?]
                                             (is (= engine e))
                                             (is (true? tty?))
                                             "kmet --session s1")]
        (is (= "kmet --session s1" (state/format-resume-command engine))))))
  (testing "a protocol failure yields nil so the exit hint never fails the run"
    (with-redefs [host/stdout-tty? (constantly true)
                  runtime/resume-command (fn [_ _]
                                           (throw (ex-info "server gone" {})))]
      (is (nil? (state/format-resume-command {:tui-client :conn}))))))
