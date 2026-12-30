(ns kmet.app.test-program-resume
  "kmet.app.program-resume — the OSC 7577 command and reporter."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [kmet.app.child-env :as child-env]
            [kmet.app.program-resume :as program-resume]))

(defn- sender []
  {:token "token" :pid 1234 :time 1700000000})

(deftest formats-the-osc-report
  (testing "the protocol body, base64 text and sha-256 mac"
    (is (= (str "\u001b]7577;pid=1234:time=1700000000:"
                "argv=a21ldA==,LS1zZXNzaW9u,YWJj:"
                "cwd=L3dvcmsvcHJvamVjdA==:"
                "mac=96900e9f2266e7ff6207d2d6387f16c9c8b3659ae239739900ea68dae49c3a0b"
                "\u001b\\")
           (program-resume/format-program-resume
            {:argv ["kmet" "--session" "abc"] :cwd "/work/project"}
            (sender)))))
  (testing "a clear-only report"
    (let [clear (program-resume/format-program-resume-clear (sender))]
      (is (str/includes? clear ":clear=1:"))
      (is (re-find #":mac=[0-9a-f]{64}$" (subs clear 0 (- (count clear) 2)))))))

(deftest refuses-commands-the-protocol-cannot-carry
  (is (nil? (program-resume/format-program-resume
             {:argv ["kmet" "a\nb"] :cwd "/work"} (sender)))
      "control characters")
  (is (nil? (program-resume/format-program-resume
             {:argv ["kmet"] :cwd "relative"} (sender)))
      "a relative cwd")
  (is (nil? (program-resume/format-program-resume
             {:argv ["./kmet"] :cwd "/work"} (sender)))
      "a program with a path separator but not absolute")
  (is (nil? (program-resume/format-program-resume
             {:argv (into ["kmet"] (repeat 64 "x")) :cwd "/work"} (sender)))
      "over the argv-element limit")
  (is (nil? (program-resume/format-program-resume
             {:argv ["kmet"] :cwd (str "/" (apply str (repeat 2100 "a")))}
             (sender)))
      "over the sequence-byte limit"))

(deftest resume-command-builds-the-osc-command
  (let [cwd (str (fs/cwd))
        info {:session-id "abc"
              :session-dir "/tmp/sessions"
              :argv ["kmet" "--agent-dir" "/custom/agent"
                     "--session-dir" "/tmp/sessions" "--session" "abc"]
              :cwd cwd}]
    (testing "the hub's complete argv and the session cwd"
      (is (= {:argv ["kmet" "--agent-dir" "/custom/agent"
                     "--session-dir" "/tmp/sessions" "--session" "abc"]
              :cwd (str (fs/absolutize cwd))}
             (program-resume/resume-command info []))))
    (testing "restriction flags ride after the hub resume args"
      (is (= ["kmet" "--agent-dir" "/custom/agent"
              "--session-dir" "/tmp/sessions" "--session" "abc"
              "--tools" "a,b"]
             (:argv (program-resume/resume-command info ["--tools" "a,b"])))))
    (testing "relative flags are not reported after a session switch"
      (is (nil? (program-resume/resume-command
                 (assoc info :cwd "/some/other/project")
                 ["--tools" "a,b"]))))
    (testing "no persisted session has no command"
      (is (nil? (program-resume/resume-command nil []))))))

(deftest take-token-removes-it-from-child-environments
  (try
    (child-env/set-extra! {})
    (is (= "token" (child-env/take-token! "token")))
    (is (= {"OSC7577_TOKEN" nil} (child-env/extra)))
    (child-env/take-token! nil)
    (is (= {} (child-env/extra)))
    (finally
      (child-env/take-token! nil))))

(deftest reporter-reports-when-asked
  (let [cwd (str (fs/cwd))
        info {:argv ["kmet" "--session" "abc"] :cwd cwd}
        writes (atom [])]
    (try
      (program-resume/start-reporter!
       {:write! #(swap! writes conj %)
        :restriction-flags []
        :info-fn (constantly info)})
      (is (empty? @writes) "start only installs the reporter")
      (program-resume/report!)
      (is (= 1 (count @writes)))
      (is (str/includes? (first @writes) "argv="))
      (finally
        (program-resume/stop-reporter!)))))
