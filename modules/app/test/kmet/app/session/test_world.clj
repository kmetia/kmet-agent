(ns kmet.app.session.test-world
  "The hub-derived per-session world: config from global + session-cwd project
   settings, project skills/prompts/context files from the session cwd, the
   session resources selection, and the command view built from that world."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [kmet.app.config :as cfg]
            [kmet.app.registry :as registry]
            [kmet.app.session.views :as views]
            [kmet.app.session.world :as world]
            [kmet.app.tools.registry :as tools]
            [kmet.test-tmp :as test-tmp]))

(defn- write! [path content]
  (fs/create-dirs (fs/parent path))
  (spit (str path) content))

(defn- fixture []
  (let [root (test-tmp/temp-dir! "session-world-")
        agent-dir (fs/path root "agent")
        project-a (fs/path root "project-a")
        project-b (fs/path root "project-b")]
    (write! (fs/path agent-dir "settings.edn")
            (pr-str {:provider :opencode-go
                     :model "global-model"
                     :shell-command-prefix "GLOBAL="
                     :resources {:skills ["-project-skill"]}}))
    (write! (fs/path project-a ".kmet" "settings.edn")
            (pr-str {:shell-command-prefix "PROJECT="
                     :session-dir "sessions"
                     :resources {:skills ["+project-skill"]}}))
    (write! (fs/path project-a ".kmet" "skills" "project-skill" "SKILL.md")
            "---\nname: project-skill\ndescription: A project skill.\n---\nSteep 3 minutes.\n")
    (write! (fs/path project-a ".kmet" "prompts" "greet.md")
            "Hi $1.\n")
    (write! (fs/path project-a "AGENTS.md") "Project A rules.\n")
    (write! (fs/path project-b ".kmet" "prompts" "other.md")
            "Other body.\n")
    {:agent-dir (str agent-dir)
     :project-a (str project-a)
     :project-b (str project-b)}))

(defn- tool-handle []
  (let [handle (registry/atom-registry)]
    (tools/register-tool! handle {:name "bash"
                                  :label "Bash"
                                  :description "Run a command"
                                  :parameters {:type "object" :properties {}}
                                  :execute (fn [_] {:content "ok"})})
    handle))

(deftest config-is-derived-from-the-session-cwd
  (let [{:keys [agent-dir project-a]} (fixture)]
    (with-redefs [cfg/get-agent-dir (fn [] agent-dir)
                  cfg/getenv (fn [_] nil)]
      (let [config (world/config-for project-a {})
            override (world/config-for project-a {:config {:shell-command-prefix "OVERRIDE="}})]
        (is (= :opencode-go (:provider config)))
        (is (= "global-model" (:model config))
            "global settings supply the model default")
        (is (= "PROJECT=" (:shell-command-prefix config))
            "the session cwd's project settings override global settings")
        (is (= (str (fs/absolutize (fs/path project-a ".kmet" "sessions")))
               (:session-dir config))
            "project relative paths resolve against the session's .kmet")
        (is (= "OVERRIDE=" (:shell-command-prefix override))
            "an explicit :config override map wins over the derived config")))))

(deftest resources-skills-prompts-context-come-from-the-session-cwd
  (let [{:keys [agent-dir project-a project-b]} (fixture)]
    (with-redefs [cfg/get-agent-dir (fn [] agent-dir)
                  cfg/getenv (fn [_] nil)]
      (let [tools (tool-handle)
            empty-reg #(registry/atom-registry)
            a (world/derive-world project-a {:tools tools
                                             :skills (empty-reg)
                                             :prompts (empty-reg)})
            b (world/derive-world project-b {:tools tools
                                             :skills (empty-reg)
                                             :prompts (empty-reg)})]
        (is (= ["project-skill"] (mapv :name (world/skills a))))
        (is (= ["project-skill"] (mapv :name (world/enabled-skills a)))
            "the project selection re-enables the skill the global list disables")
        (is (= ["greet"] (mapv :name (world/prompts a))))
        (is (= ["greet"] (mapv :name (world/enabled-prompts a))))
        (is (= :enabled ((:project-state (:resources a)) :skill "project-skill")))
        (is (some #(= "greet" (:name %))
                  ((:catalog (:resources a)) :prompt)))
        (is (= "Hi Bob.\n" (world/expand-input a "/greet Bob")))
        (is (str/includes?
             (world/expand-input a "/skill:project-skill more")
             "Steep 3 minutes.")
            "the session world expands its project skill command")
        (is (some #(str/includes? (:content %) "Project A rules.")
                  (:context-files a))
            "project context files follow the session cwd")
        (is (= ["other"] (mapv :name (world/prompts b)))
            "another session's cwd does not see this project's prompts")
        (is (empty? (world/skills b))
            "and not this project's skills")))))

(deftest commands-view-uses-the-session-world
  (let [{:keys [agent-dir project-a]} (fixture)]
    (with-redefs [cfg/get-agent-dir (fn [] agent-dir)
                  cfg/getenv (fn [_] nil)]
      (let [sw (world/derive-world project-a {:tools (tool-handle)
                                              :skills (registry/atom-registry)
                                              :prompts (registry/atom-registry)})
            handle {:agent-state (atom {:ctx nil})
                    :session-world (atom sw)
                    :config (atom (world/config-for project-a {}))}
            rows (views/commands-view handle :rpc)]
        (is (some #(and (= "greet" (:name %)) (= :prompt (:source %))) rows))
        (is (some #(and (= "skill:project-skill" (:name %))
                        (= :skill (:source %)))
                  rows))))))
