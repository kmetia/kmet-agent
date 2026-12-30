(ns kmet.app.test-client-world
  "The protocol connection's trust boundary: client-supplied auth and command
   fields stay inside the hub's session root, allowed roots and policy keys."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [kmet.app.client.world :as world]
            [kmet.app.config :as cfg]
            [kmet.test-tmp :as test-tmp]))

(defn- thrown-ex
  [f]
  (try (f) nil (catch Throwable t t)))

(defn- type-of [f]
  (:type (ex-data (thrown-ex f))))

(defn- setup
  []
  (let [root (str (fs/create-dirs (fs/path (test-tmp/temp-dir! "world-root-")
                                           "sessions")))
        project (str (fs/create-dirs (fs/path (test-tmp/temp-dir! "world-project-")
                                              "a")))
        other (str (fs/create-dirs (fs/path (test-tmp/temp-dir! "world-other-")
                                            "b")))
        outside (str (fs/create-dirs (fs/path (test-tmp/temp-dir! "world-outside-")
                                              "c")))
        settings {:session-dir root :allowed-roots [project]}]
    {:root root
     :project project
     :other other
     :outside outside
     :settings settings
     :world (world/auth-world {:settings settings} {:cwd project})}))

(deftest configured-allowed-roots-default-and-expand
  (let [roots (cfg/get-allowed-roots nil)
        home (str (fs/normalize (fs/absolutize (str (fs/home)))))
        cwd (str (fs/normalize (fs/absolutize (str (fs/cwd)))))]
    (is (some #{home} roots) "the home directory is a default root")
    (is (some #{cwd} roots) "the process cwd is a default root"))
  (is (= ["/srv/a" "/srv/b"]
         (cfg/get-allowed-roots {:allowed-roots ["/srv/a" "/srv/b"]}))
      "an explicit setting replaces the defaults"))

(deftest a-nil-world-leaves-the-command-untouched
  (let [command {:type :create-session :create-opts {:thinking :high}}]
    (is (= command (world/apply-world nil command)))))

(deftest a-trusted-world-passes-its-create-options-through
  (let [w {:trusted? true}]
    (is (= {:thinking :high}
           (world/check-create-opts! w {:thinking :high})))))

(deftest an-untrusted-auth-record-cannot-supply-hub-owned-options
  (let [{:keys [root project outside]} (setup)
        settings {:session-dir root :allowed-roots [project]}]
    (is (= :kmet.app/forbidden-create-option
           (type-of #(world/auth-world {:settings settings}
                                       {:cwd project :session-dir "/tmp/other"})))
        "the session root is the hub's")
    (is (= :kmet.app/forbidden-create-option
           (type-of #(world/auth-world {:settings settings}
                                       {:cwd project
                                        :create-opts {:session-dir "/tmp/other"}}))))
    (is (= :kmet.app/forbidden-create-option
           (type-of #(world/auth-world {:settings settings}
                                       {:cwd project
                                        :create-opts {:config {:theme :dark}}}))))
    (is (= :kmet.app/forbidden-create-option
           (type-of #(world/auth-world {:settings settings}
                                       {:cwd project
                                        :create-opts {:presets [:bundle/gated]}}))))
    (is (= :kmet.app/forbidden-create-option
           (type-of #(world/auth-world {:settings settings}
                                       {:cwd project
                                        :create-opts {:not-a-run-override 1}})))
        "unknown creation options are refused, not merged")
    (is (= :kmet.app/bad-connection-config
           (type-of #(world/auth-world {:settings settings}
                                       {:cwd project :config {:model "m"}})))
        "the retired loaded-config field is still refused by name")
    (testing "a cwd outside the allowed roots is refused"
      (is (= :kmet.app/outside-allowed-roots
             (type-of #(world/auth-world {:settings settings} {:cwd outside})))))
    (let [w (world/auth-world {:settings settings}
                              {:cwd project
                               :model "m"
                               :create-opts {:thinking :high}})]
      (is (= project (:cwd w)))
      (is (= root (:dir w)))
      (is (= {:model "m" :thinking :high}
             (select-keys (:create-opts w) [:model :thinking]))
          "run overrides still ride the connection world"))))

(deftest a-trusted-connection-may-supply-presets-but-not-the-session-root
  (let [root (str (fs/create-dirs (fs/path (test-tmp/temp-dir! "world-trusted-")
                                           "sessions")))
        cwd (str (fs/cwd))
        settings {:session-dir root}]
    (doseq [auth [{:cwd cwd :session-dir "/tmp/other"}
                  {:cwd cwd :create-opts {:session-dir "/tmp/other"}}]]
      (is (= :kmet.app/forbidden-create-option
             (type-of #(world/auth-world {:trusted? true :settings settings}
                                         auth)))
          "every connection, trusted included, refuses a client-supplied session root"))
    (let [w (world/auth-world {:trusted? true :settings settings}
                              {:cwd cwd
                               :create-opts {:presets [:bundle/gated]}})]
      (is (= root (:dir w)) "the hub's settings own the session root")
      (is (= [:bundle/gated] (get-in w [:create-opts :presets])))
      (is (= root (:dir (world/apply-world w {:type :create-session}))))
      (is (= :kmet.app/forbidden-create-option
             (type-of #(world/apply-world
                        w {:type :create-session
                           :create-opts {:session-dir "/tmp/other"}})))
          "a trusted command cannot override the session root either")
      (is (= :kmet.app/forbidden-config
             (type-of #(world/check-config! w {:session-dir "/tmp/x"})))
          "set-config refuses :session-dir on every connection"))))

(deftest every-session-file-command-stays-under-the-hub-root
  (let [{:keys [root project outside world]} (setup)
        outside-file (str (fs/path outside "outside.ednl"))
        _ (spit outside-file "{}")
        root-file (str (fs/path root "inside.ednl"))
        _ (spit root-file "{}")
        project-file (str (fs/path project "import.ednl"))
        _ (spit project-file "{}")]
    (is (= root (:dir (world/apply-world world {:type :create-session :cwd project}))))
    (is (= root (:dir (world/apply-world world {:type :list-sessions}))))
    (is (= root (:dir (world/apply-world world {:type :list-sessions :dir root})))
        "naming the hub root is accepted")
    (is (= :kmet.app/outside-session-root
           (type-of #(world/apply-world world {:type :create-session :cwd project
                                               :dir outside}))))
    (is (= :kmet.app/outside-session-root
           (type-of #(world/apply-world world {:type :list-sessions :dir outside}))))
    (is (= :kmet.app/outside-session-root
           (type-of #(world/apply-world world {:type :load-session :path outside-file}))))
    (is (= (str (fs/canonicalize root-file))
           (:path (world/apply-world world {:type :load-session :path root-file}))))
    (is (= :kmet.app/outside-session-root
           (type-of #(world/apply-world world {:type :switch-session :path outside-file}))))
    (is (= :kmet.app/outside-session-root
           (type-of #(world/apply-world world {:type :resolve-session
                                               :base-dir outside
                                               :path "abc"}))))
    (is (= :kmet.app/outside-session-root
           (type-of #(world/apply-world world {:type :resolve-session
                                               :path outside-file}))))
    (let [resolved (world/apply-world world {:type :resolve-session :path "abc"})]
      (is (= root (:base-dir resolved))
          "a bare id resolves against the hub root"))
    (is (= root (:base-dir (world/apply-world world {:type :rename-session :path root-file
                                                     :base-dir outside}))))
    (is (= root (:base-dir (world/apply-world world {:type :delete-session
                                                     :path root-file}))))
    (testing "import and export are bounded by the allowed roots"
      (is (= (str (fs/canonicalize project-file))
             (:path (world/apply-world world {:type :import-session
                                              :path project-file}))))
      (is (= :kmet.app/outside-allowed-roots
             (type-of #(world/apply-world world {:type :import-session :path outside-file}))))
      (is (= (str (fs/canonicalize project-file))
             (:path (world/apply-world world {:type :plan-session-import
                                              :path project-file}))))
      (is (= :kmet.app/outside-allowed-roots
             (type-of #(world/apply-world world {:type :plan-session-import
                                                 :path outside-file}))))
      (is (= (str (fs/canonicalize project-file))
             (:path (world/apply-world world {:type :fork-from :path project-file}))))
      (is (= :kmet.app/outside-allowed-roots
             (type-of #(world/apply-world world {:type :fork-from
                                                 :path outside-file}))))
      (let [target (str (fs/path project "out.html"))]
        (is (= (str (fs/canonicalize project) "/out.html")
               (:path (world/apply-world world {:type :export-session
                                                :path target})))
            "a target that does not exist yet is canonicalized through its parent"))
      (is (= :kmet.app/outside-allowed-roots
             (type-of #(world/apply-world world {:type :export-session
                                                 :path (str (fs/path outside "out.html"))}))))
      (is (= :kmet.app/bad-session-path
             (type-of #(world/apply-world world {:type :export-session
                                                 :path project})))
          "a directory is not an export target"))
    (testing "cwd policy bounds create and new sessions"
      (is (= :kmet.app/outside-allowed-roots
             (type-of #(world/apply-world world {:type :create-session :cwd outside}))))
      (is (= :kmet.app/outside-allowed-roots
             (type-of #(world/apply-world world {:type :new-session :cwd outside}))))
      (is (= project (:cwd (world/apply-world world {:type :new-session :cwd project}))))
      (is (= :kmet.app/outside-allowed-roots
             (type-of #(world/apply-world world {:type :rebuild-system-prompt
                                                 :cwd outside})))))
    (testing "set-config cannot replace hub-owned keys"
      (is (= {:theme :dark} (world/check-config! world {:theme :dark})))
      (doseq [cfg-map [{:session-dir "/tmp/x"} {:permissions {:policy :allow-all}}
                       {:allowed-roots ["/"]}]]
        (is (= :kmet.app/forbidden-config
               (type-of #(world/check-config! world cfg-map)))))
      (is (= :kmet.app/bad-config
             (type-of #(world/check-config! world [[:session-dir "/tmp/x"]])))
          "a non-map payload cannot merge hub-owned keys through core/merge")
      (is (= :kmet.app/forbidden-config
             (type-of #(world/check-config!
                        (world/auth-world {:trusted? true}
                                          {:cwd (str (fs/cwd))})
                        {:session-dir "/tmp/x"})))
          "a trusted connection cannot set :session-dir either"))))

(deftest folder-completions-stay-under-the-allowed-roots
  (let [{:keys [root project outside world]} (setup)
        _ (fs/create-dirs (fs/path project "alpha"))
        _ (fs/create-dirs (fs/path outside "beta"))]
    (is (= [{:value "alpha/" :label "alpha/"}]
           (world/folder-completions world "al")))
    (is (= :kmet.app/outside-allowed-roots
           (type-of #(world/folder-completions world (str outside "/")))))
    (testing "a relative new-session folder resolves against the connection cwd"
      (let [resolved (world/apply-world world {:type :new-session :cwd "alpha"})]
        (is (= (str (fs/canonicalize (fs/path project "alpha")))
               (str (fs/canonicalize (:cwd resolved)))))
        (is (= root (:dir (world/apply-world world {:type :create-session}))))))))

(deftest a-resolved-session-file-must-stay-under-the-root
  (let [{:keys [root project outside world]} (setup)
        outside-file (str (fs/path outside "x.ednl"))
        _ (spit outside-file "{}")
        inside-file (str (fs/path root "inside.ednl"))]
    (is (= :kmet.app/outside-session-root
           (type-of #(world/check-session! world {:file outside-file}))))
    (is (= :kmet.app/outside-session-root
           (type-of #(world/check-session! world {:file (str (fs/path root ".." "x.ednl"))}))))
    (is (= :kmet.app/outside-allowed-roots
           (type-of #(world/check-session!
                      world {:file inside-file :header {:cwd outside}}))))
    (is (some? (world/check-session!
                world {:file inside-file :header {:cwd project}}))
        "a recorded cwd under the allowed roots passes")
    (is (some? (world/check-session!
                world {:file inside-file :header {:cwd (str (fs/path project "gone"))}}))
        "a missing recorded cwd passes (Continue/Fork owns that prompt)")))
