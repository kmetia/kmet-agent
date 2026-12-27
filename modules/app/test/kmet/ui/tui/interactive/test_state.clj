(ns kmet.ui.tui.interactive.test-state
  "kmet.ui.tui.interactive.state: the shared bash-cancel helper and the
   client-routed resume hint."
  (:require [clojure.test :as t :refer [deftest is testing]]
            [kmet.app.libs.host :as host]
            [kmet.ui.client :as runtime]
            [kmet.ui.tui.interactive.state :as state]))

(deftest cancel-bash-signals-and-reports
  (testing "cancel-bash! signals a running command, drops its flag, and
            reports whether one was running — the Escape path and the /new
            hook gate their UI work on that answer"
    (let [cs {:bash-running? (atom true) :bash-signal (atom false)}]
      (is (true? (state/cancel-bash! cs)) "a running command reports true")
      (is (true? @(:bash-signal cs)) "the executor is signalled")
      (is (false? @(:bash-running? cs)) "the running flag drops")
      (is (false? (state/cancel-bash! cs)) "an idle command reports false"))))

(deftest ^:slow settle-bash-cancels-and-waits
  (testing "settle-bash! signals a running command and returns only after its
            result was recorded; with no command it is immediate"
    (is (true? (state/settle-bash!
                {:bash-running? (atom false)
                 :bash-signal (atom false)}))
        "nothing to wait for")
    (let [done (promise)
          cs {:bash-running? (atom true)
              :bash-signal (atom false)
              :bash-future (atom done)}
          deliverer (future (Thread/sleep 20) (deliver done true))]
      (try
        (is (true? (state/settle-bash! cs)))
        (is (true? @(:bash-signal cs)) "the command is cancelled")
        (is (false? @(:bash-running? cs)) "the running flag drops")
        (finally
          (deliver done true)
          (deref deliverer 1000 nil))))))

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
