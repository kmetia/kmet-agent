(ns kmet.ui.tui.interactive.test-turn
  "The turn path's shell handling: a `!` command runs with the agent's own
   `:shell` settings.

   Landing 9a made the shell settings a per-agent value and removed the process
   default `execute-bash` used to fall back on, so the TUI's `!` path — which
   calls the executor directly, outside any tool — has to pass them itself. A
   `future` conveys no dynamic bindings, which is why the test observes the
   executor's options rather than a `*shell*` binding."
  (:require [clojure.test :as t :refer [is testing]]
            [kmet.test-utils :as tu]
            [kmet.app.session.runtime :as runtime]
            [kmet.ui.client :as ui-client]
            [kmet.app.tools.bash-executor :as bash-exec]
            [kmet.app.tools.shell :as shell]
            [kmet.ui.tui.interactive.turn :as turn]
            [kmet.ui.tui.interactive.test-handle-support :as hs]))

(t/use-fixtures :each hs/with-boot tu/with-clean-app-registries)

(defn- await-until
  "Poll PRED every few ms until it holds or the deadline passes."
  [pred deadline-ms]
  (let [deadline (+ (System/currentTimeMillis) deadline-ms)]
    (loop []
      (cond
        (pred) true
        (> (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 10) (recur))))))

(t/deftest a-user-bash-command-runs-with-the-agents-shell
  (testing "`!` passes the agent's :shell settings to the executor — the
            process default that used to cover this path is gone"
    (let [calls (atom [])
          cs (hs/core-state (hs/new-handle))
          handle (:engine cs)]
      (shell/refresh! (runtime/agent-ctx handle)
                      {:shell-command-prefix "USER_SHELL=one"})
      (with-redefs [bash-exec/execute-bash
                    (fn [opts]
                      (swap! calls conj opts)
                      {:output "" :exit-code 0})]
        ((var turn/handle-bash-command) cs "echo hi" false)
        (is (await-until #(seq @calls) 3000) "the command reached the executor")
        (is (= "USER_SHELL=one" (:command-prefix (first @calls)))
            "with the agent's command prefix")
        (is (= "echo hi" (:command (first @calls))))))))

(t/deftest a-late-bash-result-stays-with-the-outgoing-session
  (testing "a result that completes after the session moved appends to the
            outgoing session log instead of the live one"
    (let [handle (hs/new-handle)
          old-sess (runtime/session handle)
          cs (hs/core-state handle)
          added (atom nil)]
      (with-redefs [ui-client/live-session (fn [_] {:id "new-session"})
                    ui-client/add-bash-result! (fn [& args]
                                                 (reset! added args))]
        ((var turn/record-bash-result!) cs old-sess @(:leaf-id old-sess)
                                        "echo hi" {:output "ok" :exit-code 0} false)
        (is (nil? @added) "the live agent is not used")
        (let [entry (last @(:entries old-sess))]
          (is (= :bash (:role entry)))
          (is (= "echo hi" (:command entry)))
          (is (= "ok" (:output entry))))))))

(t/deftest a-late-result-after-a-branch-move-is-dropped
  (testing "a result whose branch moved is dropped, not written to the new
            branch"
    (let [sess {:leaf-id (atom "old") :entries (atom [])}
          cs (hs/core-state (hs/new-handle))
          added (atom nil)]
      (with-redefs [ui-client/live-session (fn [_] sess)
                    ui-client/add-bash-result! (fn [& args]
                                                 (reset! added args))]
        (reset! (:leaf-id sess) "new")
        ((var turn/record-bash-result!) cs sess "old" "echo hi"
                                        {:output "ok" :exit-code 0} false)
        (is (nil? @added) "the live agent is not used")
        (is (empty? @(:entries sess)) "the late result is not recorded")))))

(t/deftest a-user-bash-command-without-shell-settings-passes-none
  (testing "an agent whose config names no shell has nothing to pass — the
            executor's platform default is the answer, not another agent's
            settings"
    (let [calls (atom [])
          cs (hs/core-state (hs/new-handle))]
      (shell/refresh! (runtime/agent-ctx (:engine cs)) {})
      (with-redefs [bash-exec/execute-bash
                    (fn [opts]
                      (swap! calls conj opts)
                      {:output "" :exit-code 0})]
        ((var turn/handle-bash-command) cs "echo hi" false)
        (is (await-until #(seq @calls) 3000))
        (is (nil? (:command-prefix (first @calls))))
        (is (nil? (:shell-path (first @calls))))))))
