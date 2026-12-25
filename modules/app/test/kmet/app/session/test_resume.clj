(ns kmet.app.session.test-resume
  "kmet.app.session.resume: the exit-hint conditions (pi formatResumeCommand:
   a persisted session file, attached stdout, and the --session-dir argument
   only for a non-default layout)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [babashka.fs :as fs]
            [kmet.app.config :as cfg]
            [kmet.app.libs.host :as host]
            [kmet.app.session.core :as session]
            [kmet.app.session.resume :as resume]))

(defn- persisted-session
  "A minimal session map whose :file exists on disk under DIR for CWD — the
   per-cwd layout session-dir-for-cwd produces."
  [dir cwd]
  (let [d (session/session-dir-for-cwd dir cwd)
        _ (fs/create-dirs d)
        file (str (fs/path d "1_test-session.ednl"))]
    (spit file "{}")
    {:id "test-session" :file file :header {:type :session :cwd cwd}}))

(deftest format-resume-command-conditions
  (let [root (str (fs/create-temp-dir {:dir "target" :prefix "resume-hint-"}))
        dir (str (fs/path root "sessions"))
        ;; a forward-slash path stays a safe shell token on every host; a
        ;; Windows path's backslashes are quoted by pi's quoteIfNeeded
        custom (str/replace (str (fs/path root "custom")) "\\" "/")
        cwd "/some/project"]
    (try
      (testing "persisted session, attached stdout, default layout: bare command"
        (let [sess (persisted-session dir cwd)]
          (with-redefs [host/stdout-tty? (constantly true)
                        ;; the config's session dir and the default base both
                        ;; answer DIR, so the layout counts as default
                        cfg/get-session-dir (constantly dir)
                        cfg/expand-path (constantly dir)
                        cfg/uses-default-agent-dir? (constantly true)]
            (is (= "kmet --session test-session"
                   (resume/format-resume-command sess {:session-dir dir}))))))
      (testing "a custom session dir is named on the command line"
        (let [sess (persisted-session custom cwd)]
          (with-redefs [host/stdout-tty? (constantly true)
                        cfg/uses-default-agent-dir? (constantly true)]
            (is (= (str "kmet --session-dir " custom " --session test-session")
                   (resume/format-resume-command sess {:session-dir custom}))))))
      (testing "no persisted file (lazy persistence — nothing to resume)"
        (with-redefs [host/stdout-tty? (constantly true)]
          (is (nil? (resume/format-resume-command
                     {:id "ghost" :file (str (fs/path dir "missing.ednl"))}
                     {:session-dir dir})))
          (is (nil? (resume/format-resume-command nil {:session-dir dir})))))
      (testing "stdout is not a terminal (pi: process.stdout.isTTY false)"
        (let [sess (persisted-session dir cwd)]
          (with-redefs [host/stdout-tty? (constantly false)]
            (is (nil? (resume/format-resume-command sess {:session-dir dir}))))))
      (testing "the protocol arity takes the client's TTY state explicitly"
        (let [sess (persisted-session dir cwd)]
          (with-redefs [host/stdout-tty? (constantly false)
                        cfg/get-session-dir (constantly dir)
                        cfg/expand-path (constantly dir)
                        cfg/uses-default-agent-dir? (constantly true)]
            (is (= "kmet --session test-session"
                   (resume/format-resume-command sess {:session-dir dir} true))))))
      (finally
        (fs/delete-tree root)))))

(deftest format-resume-command-names-a-non-default-agent-dir
  (let [root (str (fs/create-temp-dir {:dir "target" :prefix "resume-hint-"}))
        dir (str (fs/path root "sessions"))
        agent (str (fs/absolutize (fs/path root "agent dir")))
        cwd "/some/project"]
    (try
      (let [sess (persisted-session dir cwd)]
        (with-redefs [host/stdout-tty? (constantly true)
                      cfg/get-session-dir (constantly dir)
                      cfg/expand-path (constantly dir)
                      cfg/uses-default-agent-dir? (constantly false)
                      cfg/get-agent-dir (constantly agent)]
          (is (= (str "kmet --agent-dir '" agent "' --session test-session")
                 (resume/format-resume-command sess {:session-dir dir}))
              "the flag is named and quoted when the path needs it")))
      (finally
        (fs/delete-tree root)))))
