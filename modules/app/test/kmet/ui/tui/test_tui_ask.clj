(ns kmet.ui.tui.test-tui-ask
  "T-3: per-agent gating reaches a TUI run's child ctx two ways: the row's
   preset config (`:presets [:bundle/gated]`, carried through `run-opts` into
   the session's creation options and mounted under the agent's child ctx before
   the agent exists) and the hub settings policy (`:permissions {:policy
   :ask-all}` in the session world the driver reads). The plain `:tui` profile
   names no preset; `:tui-ask` is retired and ask-all is a hub/session policy.

   No terminal: the composition's terminal approver is what a gated agent's tool
   call asks, and its answer with no terminal running is the denial asserted
   here."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [kmet.app.core :as core]
            [kmet.app.permissions :as permissions]
            [kmet.app.profiles :as profiles]
            [babashka.fs :as fs]
            [kmet.app.config :as cfg]
            [kmet.app.runtime :as runtime]
            [kmet.srce.core :as srce]
            [kmet.ui.tui :as tui-row]
            [kmet.ui.tui.interactive :as interactive]
            [kmet.ui.tui.interactive.layout :as layout]
            [kmet.test-tmp :as test-tmp]))

(def ^:private config
  "Where the run's session goes: a disposable dir, never the developer's own."
  {:session-dir (test-tmp/temp-dir! "test-tui-ask-")})

(defn- mode-row
  "The row `:mode true` marks — the one the entry hands the invocation's input."
  [profile]
  (first (filter :mode (:rows (core/compose-config {:profile profile})))))

(def ^:private a-call
  "A tool call the gate can be asked about."
  {:tool-name "bash" :args {:command "echo hi"} :tool-call-id "call-1"})

(deftest the-terminal-answer-names-the-scope-a-human-chose
  (is (= ["Yes" "Always for this agent" "Always for this workspace" "No"]
         interactive/ask-choices)
      "the order a human reads: this call, then the remembered ones, then no")
  (is (= :allow (interactive/ask-answer "Yes"))
      "yes once carries no scope — `:once` is what an unscoped allow means")
  (is (= {:decision :allow :scope :agent}
         (interactive/ask-answer "Always for this agent")))
  (is (= {:decision :allow :scope :workspace}
         (interactive/ask-answer "Always for this workspace")))
  (is (= {:decision :deny :reason "denied at the terminal"}
         (interactive/ask-answer "No")))
  (is (= {:decision :deny :reason "denied at the terminal"}
         (interactive/ask-answer nil))
      "a cancelled dialog is a no, not a yes")
  (is (= (interactive/ask-answer "No")
         (interactive/ask-answer nil))
      "cancel is that same single No: this call denied, nothing remembered")
  (is (= permissions/cancelled-answer
         (interactive/ask-answer permissions/cancelled-answer))
      "a ready answer — the deny a cancelled run gives — passes through"))

(deftest the-plain-tui-names-no-preset-and-tui-ask-is-retired
  (is (not (contains? (:profiles (profiles/builtin)) :tui-ask))
      "ask-all is a hub/session policy, not a profile")
  (is (nil? (get-in (mode-row :tui) [:config :presets]))
      "the default TUI names no preset: its agent's world is the root's"))

(deftest the-settings-key-mounts-the-gate-per-agent
  ;; `:permissions {:policy :ask-all}` is the hub-owned settings policy: the
  ;; driver mounts it on each agent's own child ctx when no composition row
  ;; already provides the policy, so every session in any profile/transport
  ;; asks through the hub's approval path.
  (let [boot (runtime/boot (core/compose-config {:profile :tui}) {})
        ctx (:ctx boot)
        registry (srce/get ctx :sessionRegistry)
        dir (cfg/get-session-dir config)
        cwd (str (fs/cwd))]
    (try
      (let [gate-config {:permissions {:policy :ask-all}}
            s ((:create! registry) {:dir dir :cwd cwd
                                    :create-opts {:config gate-config}})
            gated ((:ensure! registry) (:id s))]
        (is (= "no approval channel is mounted — this run cannot ask"
               (:reason (permissions/check (:ctx gated) a-call)))
            "the config's :permissions policy gates the agent")
        (is (nil? (srce/get ctx :permissions))
            "the policy row is the agent's, not the root's"))
      (finally (srce/dispose-subtree! ctx)))))

(deftest one-name-or-a-list-and-an-empty-list-is-none
  ;; The row's config is EDN a profile author writes: one name is as natural as
  ;; a vector, and an empty vector must mean "no preset", not a setup that
  ;; mounts nothing.
  (let [config {}
        presets-of (fn [presets] (:presets (layout/create-opts config {:presets presets})))]
    (is (= [:bundle/gated] (presets-of [:bundle/gated])))
    (is (= :bundle/gated (presets-of :bundle/gated)) "one name needs no vector")
    (is (nil? (presets-of [])) "an empty list mounts nothing")
    (is (nil? (presets-of nil)) "and no key at all is the plain TUI")))

(deftest the-rows-preset-is-carried-into-the-run-and-mounted-per-agent
  (let [presets [:bundle/gated]
        opts ((var tui-row/run-opts) {:presets presets})]
    (is (= presets (:presets opts)) "the row's names reach the run opts")
    (let [boot (runtime/boot (core/compose-config {:profile :tui}) {})
          ctx (:ctx boot)
          registry (srce/get ctx :sessionRegistry)]
      (try
        (let [create-opts (layout/create-opts config opts)
              dir (cfg/get-session-dir config)
              cwd (str (fs/cwd))
              plain-session ((:create! registry) {:dir dir :cwd cwd
                                                  :create-opts {:config config}})
              plain ((:ensure! registry) (:id plain-session))
              gated-session ((:create! registry) {:dir dir :cwd cwd
                                                  :create-opts create-opts})
              gated ((:ensure! registry) (:id gated-session))]
          (is (= presets (:presets create-opts))
              "the create opts carry the row's preset names")
          (is (nil? (permissions/check (:ctx plain) a-call))
              "a plain agent's call proceeds: no policy on its chain")
          (is (= "no approval channel is mounted — this run cannot ask"
                 (:reason (permissions/check (:ctx gated) a-call)))
              (str "the gated agent asks — the row's preset is that agent's,"
                   " and the hub's approval seam has no attached subscriber"))
          (is (nil? (srce/get ctx :permissions))
              "the policy row is the agent's, not the root's"))
        (finally (srce/dispose-subtree! ctx))))))

(deftest the-question-shows-the-call-being-approved
  ;; The transcript block sits behind the dialog and its call line can be
  ;; scrolled out of the visible window, so the question carries the call —
  ;; the tool's own one-line title (`$ <command>` for bash, the path for the
  ;; file tools), plus a bounded preview of a code call's strings payload.
  ;; A human approves what they can see.
  (let [boot (runtime/boot (core/compose-config {:profile :tui}) {})
        ctx (:ctx boot)]
    (try
      (is (= "Allow bash?\n$ echo hi"
             (interactive/ask-title ctx {:tool-name "bash"
                                         :args {:command "echo hi"}})))
      (is (= "Allow bash?\n$ from the hub\nask"
             (interactive/ask-title nil {:tool-name "bash"
                                         :call "$ from the hub"
                                         :reason "ask"}))
          "a hub-rendered call title needs no client-side tool lookup")
      (is (= "Allow bash?\n$ echo hi\nask before every call"
             (interactive/ask-title ctx {:tool-name "bash"
                                         :args {:command "echo hi"}
                                         :reason "ask before every call"}))
          "the policy's reason stays under the call")
      (is (= "Allow bash?\n$ echo hi\n42"
             (interactive/ask-title ctx {:tool-name "bash"
                                         :args {:command "echo hi"}
                                         :reason 42}))
          "a non-string reason is stringified, not thrown")
      (is (= "Allow read?\nread README.md"
             (interactive/ask-title ctx {:tool-name "read"
                                         :args {:path "README.md"}}))
          "a file tool shows the path its own title names")
      (is (= (str "Allow eval?\n"
                  "eval $ (bash ($ \"script\"))\n"
                  "$ \"script\":\n"
                  "printf 'a\\nb\\n'")
             (interactive/ask-title ctx {:tool-name "eval"
                                         :args {:code "(bash ($ \"script\"))"
                                                :strings {:script "printf 'a\\nb\\n'"}}}))
          "a code tool's string payload is shown, not just its name")
      (let [value (str/join "\n" (mapv #(str "line-" %) (range 12)))
            title (interactive/ask-title ctx {:tool-name "eval"
                                              :args {:code "($ \"f\")"
                                                     :strings {:f value}}})]
        (is (str/includes? title "$ \"f\":\nline-0\n"))
        (is (str/includes? title "line-6"))
        (is (not (str/includes? title "line-7")) "only the bounded head")
        (is (str/includes? title "... (+5 lines not shown; see transcript)")))
      (is (= (str "Allow eval?\n"
                  "eval $ 1\n"
                  "strings: \"a\", \"b\"\n"
                  "$ \"a\":\none\n"
                  "$ \"b\":\ntwo\nthree")
             (interactive/ask-title ctx {:tool-name "eval"
                                         :args {:code "1"
                                                :strings {:b "two\nthree" :a "one"}}}))
          "several entries are all named, then previewed in name order")
      (is (= "Allow no-such-tool?"
             (interactive/ask-title ctx {:tool-name "no-such-tool"}))
          "a tool outside the table still names itself, with no call line")
      (finally (srce/dispose-subtree! ctx)))))

