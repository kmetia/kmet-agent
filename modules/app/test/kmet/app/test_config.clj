(ns kmet.app.test-config
  "kmet.app.config — the agent-directory resolution: --agent-dir wins over
   KMET_CODING_AGENT_DIR, which wins over ~/.kmet/agent, and the resume hint
   asks whether the effective directory is the default."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [kmet.app.config :as cfg]))

(defn- default-agent-dir []
  (str (fs/path (fs/home) ".kmet" "agent")))

(use-fixtures :each
  (fn [f]
    (try
      (cfg/set-agent-dir-override! nil)
      (f)
      (finally
        (cfg/set-agent-dir-override! nil)))))

(deftest resolve-agent-dir-precedence
  (testing "the --agent-dir value wins over the environment"
    (is (= "/flag/agent" (cfg/resolve-agent-dir "/flag/agent" "/env/agent"))))
  (testing "the environment wins over the default, with a ~ expanded"
    (is (= "/env/agent" (cfg/resolve-agent-dir nil "  /env/agent  ")))
    (is (= (str (fs/expand-home "~/env-agent"))
           (cfg/resolve-agent-dir nil "~/env-agent"))))
  (testing "a blank environment value is unset"
    (is (= (default-agent-dir) (cfg/resolve-agent-dir nil "")))
    (is (= (default-agent-dir) (cfg/resolve-agent-dir nil "   ")))))

(deftest get-agent-dir-reads-the-override
  (cfg/set-agent-dir-override! "/flag/agent")
  (is (= "/flag/agent" (cfg/get-agent-dir)))
  (cfg/set-agent-dir-override! nil)
  (is (= (cfg/resolve-agent-dir nil (System/getenv "KMET_CODING_AGENT_DIR"))
         (cfg/get-agent-dir))))

(deftest uses-default-agent-dir-checks-the-effective-path
  (testing "the default path — including an explicit flag for it — is default"
    (cfg/set-agent-dir-override! (default-agent-dir))
    (is (true? (cfg/uses-default-agent-dir?))))
  (testing "a custom path is not"
    (cfg/set-agent-dir-override! (str (fs/path (fs/cwd) "target" "agent-dir")))
    (is (false? (cfg/uses-default-agent-dir?)))))
