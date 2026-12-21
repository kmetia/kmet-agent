(ns kmet.app.test-skills
  (:require [clojure.test :as t]
            [clojure.string :as str]
            [clojure.java.io :as io]
            [babashka.fs :as fs]
            [kmet.app.test-support :as support]
            [kmet.app.skill-block :as skill-block]
            [kmet.app.skills :as skills]
            [kmet.app.tools.read :as read]
            [kmet.app.tools.registry :as tools]
            [kmet.app.tools.tool :as tool]
            [kmet.app.registry :as registry]
            [kmet.srce.core :as srce]
            [kmet.test-utils :as tu]
            [kmet.test-tmp :as test-tmp]))

;; The extension host is the composition's: boot one for the namespace.
(t/use-fixtures :once support/with-composition)

;; The skill registry is process state on the app tree (P2): a test that loads
;; a fixture skill must not leave it for the rest of the process.
(t/use-fixtures :each tu/with-clean-app-registries)

;; ─── Skills ────────────────────────────────────────────────────────────────

(t/deftest test-register-skill
  (let [name "test-skill"
        description "A skill for testing."]
    (skills/register-skill!  name description)
    (let [loaded (skills/get-skill name)]
      (t/is (some? loaded))
      (t/is (= name (:name loaded)))
      (t/is (= description (:description loaded))))))

(t/deftest test-skill-registry-lives-in-the-app-ctx
  ;; The registry is the app root ctx's `:skills` service, not an engine field:
  ;; a skill is readable through the service handle by its name key, and the
  ;; registration's deregister fn removes exactly it.
  ;; the registration goes to the process handle, so the test publishes the
  ;; ctx's own service as that handle for its duration
  (let [ctx (support/composition-ctx)
        previous (registry/publish-process-handle! (srce/get ctx :skills))]
    (try
      (let [dereg (skills/register-skill!  "stored-skill" "Stored.")]
        (t/is (= "stored-skill"
                 (:name (registry/entry (srce/get ctx :skills)
                                        :kmet/skill "stored-skill")))
              "the skill is addressed by its own name")
        (dereg)
        (t/is (nil? (skills/get-skill "stored-skill")) "the returned fn removes it"))
      (finally (registry/publish-process-handle! previous)))))

(t/deftest test-get-skill-not-found
  (t/is (nil? (skills/get-skill "nonexistent"))))

(t/deftest test-build-system-prompt
  (t/testing "default prompt mirrors pi structure"
    (let [result (skills/build-system-prompt :cwd "/tmp")]
      (t/is (str/starts-with? result
                              "You are a coding assistant running inside kmet, a coding agent harness."))
      (t/is (str/includes? result "<tools>"))
      (t/is (str/includes? result "Additional tools may be available."))
      (t/is (str/includes? result "<rules>"))
      (t/is (str/includes? result "- Be concise in your responses"))
      (t/is (str/includes? result "- Show file paths clearly when working with files"))
      (t/is (str/includes? result "<cwd>\n/tmp\n</cwd>"))
      (t/is (re-find #"\n\nCurrent date: \d{4}-\d{2}-\d{2}$" result))))
  (t/testing "tools are listed with one-line snippets"
    (let [result (skills/build-system-prompt :cwd "/tmp")]
      (t/is (str/includes? result "- read: Read file contents"))
      (t/is (str/includes? result "- bash: Execute bash commands (ls, grep, find, etc.)"))))
  (t/testing "tool guidelines appear in the Guidelines list (pi)"
    (let [result (skills/build-system-prompt :cwd "/tmp")]
      (t/is (str/includes? result "- Use read to examine files instead of cat or sed."))
      (t/is (str/includes? result "- Use write only for new files or complete rewrites."))
      (t/is (str/includes? result "- Use edit for precise changes (edits[].oldText must match exactly)"))
      (t/is (str/includes? result "- Keep edits[].oldText as small as possible while still being unique in the file. Do not pad with large unchanged regions."))))
  (t/testing "tool guidelines are appended flat to the rules (pi)"
    (let [result (skills/build-system-prompt :cwd "/tmp")]
      (t/is (str/includes? result "- Use codemode for Clojure — including one-liners —"))
      (t/is (not (str/includes? result "batch the independent ones")))))
  (t/testing "skills are listed as available_skills XML"
    (let [name "test-prompt-skill"
          description "Prompt skill description."
          _ (skills/register-skill!  name description)
          result (skills/build-system-prompt :cwd "/tmp")]
      (t/is (str/includes? result "<available_skills>"))
      (t/is (str/includes? result name))
      (t/is (str/includes? result description))))
  (t/testing "custom-prompt replaces the default base prompt (pi)"
    (let [result (skills/build-system-prompt :custom-prompt "Custom base" :cwd "/tmp")]
      (t/is (str/starts-with? result "Custom base"))
      (t/is (not (str/includes? result "<tools>")))))
  (t/testing "append-prompt is appended after the main prompt (pi)"
    (let [result (skills/build-system-prompt :cwd "/tmp"
                                             :append-prompt "Extra instructions.")]
      (t/is (str/includes? result "Extra instructions."))))
  (t/testing "context files are wrapped in <project_context> (pi)"
    (let [result (skills/build-system-prompt :cwd "/tmp"
                                             :context-files [{:path "/x/AGENTS.md" :content "# Rules"}])]
      (t/is (str/includes? result "<project_context>"))
      (t/is (str/includes? result "<project_instructions path=\"/x/AGENTS.md\">"))
      (t/is (str/includes? result "# Rules"))))
  (t/testing "tools without a snippet are hidden, list shows (none) (pi)"
    (let [result (skills/build-system-prompt :cwd "/tmp"
                                             :tools [(tool/make-tool :name "no-snippet" :description "d")])]
      (t/is (str/includes? result "(none)"))
      (t/is (not (str/includes? result "no-snippet")))))
  (t/testing "bash is a skill reader too (pi: skillFileReadTool)"
    (let [result (skills/build-system-prompt :cwd "/tmp"
                                             :tools [(tool/make-tool :name "bash" :description "d"
                                                                     :prompt-snippet "Execute bash commands")]
                                             :skills [{:name "deploy" :description "Ship it"
                                                       :location "skills/deploy/SKILL.md"}])]
      (t/is (str/includes? result "<available_skills>"))
      (t/is (str/includes? result "Use bash to load a skill's file"))))
  (t/testing "eval is a skill reader through its read verb"
    (let [result (skills/build-system-prompt :cwd "/tmp"
                                             :tools [(tool/make-tool :name "eval" :description "d"
                                                                     :prompt-snippet "Persistent REPL")]
                                             :skills [{:name "deploy" :description "Ship it"
                                                       :location "skills/deploy/SKILL.md"}])]
      (t/is (str/includes? result "<available_skills>"))
      (t/is (str/includes? result "Use the eval tool's (read ...) verb to load a skill's file"))))
  (t/testing "skills block is omitted without a reader (pi)"
    (let [result (skills/build-system-prompt :cwd "/tmp"
                                             :tools [(tool/make-tool :name "write" :description "d"
                                                                     :prompt-snippet "Write a file")]
                                             :skills [{:name "deploy" :description "Ship it"
                                                       :location "skills/deploy/SKILL.md"}])]
      (t/is (not (str/includes? result "<available_skills>"))))))

(t/deftest test-build-system-prompt-shell-rules
  (t/testing "pi: buildRules — the file-exploration rule names the selected shells"
    (let [prompt (fn [names]
                   (skills/build-system-prompt
                    :cwd "/tmp"
                    :skills []
                    :tools (mapv (fn [n] (tool/make-tool :name n :description "d"
                                                         :prompt-snippet n))
                                 names)))]
      (t/is (str/includes? (prompt ["bash" "read"])
                           "Use bash for file operations like ls, rg, find"))
      (t/is (str/includes? (prompt ["powershell" "read"])
                           "Use PowerShell for file operations like listing, searching, and finding files"))
      (t/is (str/includes? (prompt ["bash" "powershell"])
                           "Use bash or PowerShell for file operations like listing, searching, and finding files"))
      (t/is (not (str/includes? (prompt ["read"])
                                "file operations"))
            "no shell selected, no shell rule")))
  (t/testing "a dedicated search tool suppresses the shell rule (pi: hasGrep/hasFind/hasLs)"
    (let [prompt (fn [names]
                   (skills/build-system-prompt
                    :cwd "/tmp"
                    :skills []
                    :tools (mapv (fn [n] (tool/make-tool :name n :description "d"
                                                         :prompt-snippet n))
                                 names)))]
      (doseq [search ["grep" "find" "ls"]]
        (t/is (not (str/includes? (prompt ["bash" "read" search])
                                  "Use bash for file operations"))
              (str search " suppresses the shell rule"))))))

(t/deftest test-get-skills-returns-list
  (let [name "test-gs"
        description "GS description"]
    (skills/register-skill!  name description)
    (let [all (skills/get-skills)]
      (t/is (sequential? all))
      (t/is (some #(= name (:name %)) all)))))

(t/deftest test-load-skills-from-dir-non-existent
  (t/testing "Loading from non-existent dir should not throw"
    (t/is (empty? (skills/load-skills-from-dir  "/nonexistent/skills")))))

(t/deftest test-load-skills-from-dir
  (t/testing "SKILL.md directories are discovered as skill roots"
    (let [tmp-dir (test-tmp/temp-dir! "test-skills-")
          skill-dir (str tmp-dir "/my-skill")
          skill-file (str skill-dir "/SKILL.md")]
      (try
        (io/make-parents skill-file)
        (spit skill-file
              "---\nname: my-skill\ndescription: Test skill for discovery.\n---\n# My Skill\nDo the thing.")
        (spit (str tmp-dir "/note.txt") "not a skill")
        (skills/load-skills-from-dir  tmp-dir)
        (let [loaded (skills/get-skill "my-skill")]
          (t/is (some? loaded))
          (t/is (= "my-skill" (:name loaded)))
          (t/is (= "Test skill for discovery." (:description loaded))))
        (finally (fs/delete-tree tmp-dir))))))

(t/deftest test-load-skills-flat-md-fallback
  (t/testing "flat .md files load when a dir has no SKILL.md (pi discovery)"
    (let [tmp-dir (test-tmp/temp-dir! "test-skills-flat-")
          f (str tmp-dir "/flat-skill.md")]
      (try
        (io/make-parents f)
        (spit f "---\nname: flat-skill\ndescription: Flat skill description.\n---\n# Flat Skill")
        (skills/load-skills-from-dir  tmp-dir)
        (let [loaded (skills/get-skill "flat-skill")]
          (t/is (some? loaded))
          (t/is (= "Flat skill description." (:description loaded))))
        (finally (fs/delete-tree tmp-dir))))))

(t/deftest test-load-skills-skips-missing-description
  (t/testing "skills without a description are not loaded (pi validation)"
    (let [tmp-dir (test-tmp/temp-dir! "test-skills-nodesc-")
          skill-dir (str tmp-dir "/no-desc-skill")
          skill-file (str skill-dir "/SKILL.md")]
      (try
        (io/make-parents skill-file)
        (spit skill-file "---\nname: no-desc-skill\n---\n# No description")
        ;; missing-description diagnostic is printed to stderr — suppress it.
        (tu/with-captured-err
          (skills/load-skills-from-dir  tmp-dir))
        (t/is (nil? (skills/get-skill "no-desc-skill")))
        (finally (fs/delete-tree tmp-dir))))))

(t/deftest test-load-skills-name-fallback
  (t/testing "name falls back to parent dir name when frontmatter has none (pi)"
    (let [tmp-dir (test-tmp/temp-dir! "test-skills-fallback-")
          skill-dir (str tmp-dir "/fallback-skill")
          skill-file (str skill-dir "/SKILL.md")]
      (try
        (io/make-parents skill-file)
        (spit skill-file "---\ndescription: No name in frontmatter.\n---\n# Fallback")
        (skills/load-skills-from-dir  tmp-dir)
        (let [loaded (skills/get-skill "fallback-skill")]
          (t/is (some? loaded))
          (t/is (= "fallback-skill" (:name loaded))))
        (finally (fs/delete-tree tmp-dir))))))

(t/deftest test-load-skills-empty-frontmatter
  (t/testing "empty frontmatter (---\n---) does not crash; skill skipped (no description)"
    (let [tmp-dir (test-tmp/temp-dir! "test-skills-emptyfm-")
          skill-dir (str tmp-dir "/empty-fm")
          skill-file (str skill-dir "/SKILL.md")]
      (try
        (io/make-parents skill-file)
        (spit skill-file "---\n---\n# Empty frontmatter")
        (let [diags (tu/with-captured-err
                      (skills/load-skills-from-dir  tmp-dir))]
          (t/is (some #(= "description is required" (:message %)) diags)))
        (t/is (nil? (skills/get-skill "empty-fm")))
        (finally (fs/delete-tree tmp-dir))))))

(t/deftest test-load-skills-nested-metadata
  (t/testing "nested YAML parses into its own structure without polluting top-level fields"
    (let [tmp-dir (test-tmp/temp-dir! "test-skills-nested-")
          skill-dir (str tmp-dir "/nested-meta")
          skill-file (str skill-dir "/SKILL.md")]
      (try
        (io/make-parents skill-file)
        (spit skill-file
              "---\nname: nested-meta\ndescription: Real description.\nmetadata:\n  description: FAKE\n  name: FAKE\n---\n# Nested")
        (skills/load-skills-from-dir  tmp-dir)
        (let [loaded (skills/get-skill "nested-meta")]
          (t/is (some? loaded))
          (t/is (= "nested-meta" (:name loaded)))
          (t/is (= "Real description." (:description loaded))))
        (finally (fs/delete-tree tmp-dir))))))

(t/deftest test-load-skills-collision-first-wins
  (t/testing "same name from two files keeps the first (pi) and reports collision"
    (let [tmp-dir (test-tmp/temp-dir! "test-skills-collision-")
          f1 (str tmp-dir "/dup-one/SKILL.md")
          f2 (str tmp-dir "/dup-two/SKILL.md")]
      (try
        (io/make-parents f1)
        (io/make-parents f2)
        (spit f1 "---\nname: collision-skill\ndescription: First version.\n---\n# One")
        (spit f2 "---\nname: collision-skill\ndescription: Second version.\n---\n# Two")
        (let [diags (tu/with-captured-err
                      (skills/load-skills-from-dir  tmp-dir))
              loaded (skills/get-skill "collision-skill")]
          (t/is (= "First version." (:description loaded)))
          (t/is (some #(= "collision" (:type %)) diags)))
        (finally (fs/delete-tree tmp-dir))))))

(t/deftest test-expand-skill-command
  (let [tmp-dir (test-tmp/temp-dir! "test-skills-expand-")
        skill-dir (str tmp-dir "/expand-target")
        skill-file (str skill-dir "/SKILL.md")]
    (try
      (io/make-parents skill-file)
      (spit skill-file "---\nname: expand-target\ndescription: Test.\n---\n# My Skill\nDo the thing.")
      (skills/load-skills-from-dir  tmp-dir)
      (t/testing "/skill:name expands to a <skill> block (frontmatter stripped)"
        (let [expanded (skills/expand-skill-command "/skill:expand-target")]
          (t/is (str/includes? expanded "<skill name=\"expand-target\""))
          (t/is (str/includes? expanded "References are relative to"))
          (t/is (str/includes? expanded "# My Skill\nDo the thing."))
          (t/is (str/ends-with? expanded "</skill>"))))
      (t/testing "args are appended raw after the block (pi)"
        (let [expanded (skills/expand-skill-command "/skill:expand-target arg1 \"a b\"")]
          (t/is (str/includes? expanded "Do the thing.\n</skill>\n\narg1 \"a b\""))))
      (t/testing "unknown skill passes through"
        (t/is (= "/skill:nope x" (skills/expand-skill-command "/skill:nope x"))))
      (t/testing "a skill outside the selection does not expand"
        (t/is (= "/skill:expand-target"
                 (skills/expand-skill-command "/skill:expand-target" #{})))
        (t/is (= "/skill:expand-target"
                 (skills/expand-skill-command "/skill:expand-target" #{"other"})))
        (t/is (str/includes? (skills/expand-skill-command "/skill:expand-target"
                                                          #{"expand-target"})
                             "<skill name=\"expand-target\"")))
      (t/testing "non-skill text passes through"
        (t/is (= "hello" (skills/expand-skill-command "hello"))))
      (finally (fs/delete-tree tmp-dir)))))

(t/deftest test-parse-round-trips-the-expander
  ;; the parser is the inverse of what expand-skill-command builds; they live
  ;; apart now (kmet.app.skill-block vs this namespace) so keep them in step
  (let [deregister (skills/register-extension-skill!
                    (str "---\nname: round-trip-demo\ndescription: a demo skill\n---\n"
                         "# Body\n\nStep one.\n")
                    {:location "test-ext:skills/round-trip/SKILL.md"
                     :extension "test-ext"})]
    (try
      (t/testing "no args"
        (let [expanded (skills/expand-skill-command "/skill:round-trip-demo")
              parsed (skill-block/parse expanded)]
          (t/is (= "round-trip-demo" (:name parsed)))
          (t/is (= "test-ext:skills/round-trip/SKILL.md" (:location parsed)))
          (t/is (str/includes? (:content parsed) "Step one."))
          (t/is (nil? (:user-message parsed)))))
      (t/testing "with args"
        (let [parsed (skill-block/parse
                      (skills/expand-skill-command "/skill:round-trip-demo be brief"))]
          (t/is (= "be brief" (:user-message parsed)))))
      (finally (deregister)))))

(t/deftest test-as-command-maps
  (let [skills-list [{:name "code-review" :description "Review code."}
                     {:name "hidden" :description "Hidden." :disable-model-invocation true}]]
    (t/is (= [{:name "skill:code-review" :description "Review code."}
              {:name "skill:hidden" :description "Hidden."}]
             (skills/as-command-maps skills-list)))))

(t/deftest test-format-skills-for-prompt
  (let [skill {:name "xml-skill"
               :description "Uses & <angle> \"quotes\""
               :file-path "/skills/xml-skill/SKILL.md"
               :disable-model-invocation false}
        hidden (assoc skill :name "hidden-skill" :disable-model-invocation true)
        prompt (skills/format-skills-for-prompt [skill hidden])]
    (t/testing "disable-model-invocation skills are excluded"
      (t/is (str/includes? prompt "xml-skill"))
      (t/is (not (str/includes? prompt "hidden-skill"))))
    (t/testing "name, description, location are XML-escaped"
      (t/is (str/includes? prompt "Uses &amp; &lt;angle&gt; &quot;quotes&quot;"))
      (t/is (str/includes? prompt "<location>/skills/xml-skill/SKILL.md</location>")))
    (t/testing "empty input yields empty output"
      (t/is (= "" (skills/format-skills-for-prompt []))))))

(t/deftest test-clear-skills
  (skills/register-skill!  "clear-me" "Will be cleared.")
  (skills/clear-skills!)
  (t/is (nil? (skills/get-skill "clear-me"))))

(t/deftest test-register-extension-skill
  (t/testing "content registration parses, validates and expands from memory"
    (skills/clear-skills!)
    (let [dereg (skills/register-extension-skill!
                 "---\nname: ext-mem\ndescription: In-memory skill\n---\n# Body\nDo it."
                 {:location "my-ext:skills/ext-mem/SKILL.md" :extension "my-ext"})]
      (let [loaded (skills/get-skill "ext-mem")]
        (t/is (some? loaded))
        (t/is (= "# Body\nDo it." (:body loaded)))
        (t/is (= "my-ext:skills/ext-mem/SKILL.md" (:location loaded)))
        (t/is (= "my-ext" (:extension loaded)))
        (t/is (nil? (:file-path loaded))))
      (t/is (str/includes? (skills/expand-skill-command "/skill:ext-mem") "Do it."))
      (t/is (str/includes? (skills/expand-skill-command "/skill:ext-mem")
                           "self-contained")
            "extension skills note they have no skill directory")
      (t/is (str/includes? (skills/format-skills-for-prompt (skills/get-skills))
                           "my-ext:skills/ext-mem/SKILL.md"))
      (dereg)
      (t/is (nil? (skills/get-skill "ext-mem")) "deregister removes the skill")))
  (t/testing "first wins on collision with a file skill"
    (skills/clear-skills!)
    (let [tmp-dir (test-tmp/temp-dir! "test-skills-extcoll-")]
      (try
        (io/make-parents (str tmp-dir "/s/SKILL.md"))
        (spit (str tmp-dir "/s/SKILL.md")
              "---\nname: dup\ndescription: File version.\n---\nFile body")
        (skills/load-skills-from-dir  tmp-dir)
        (tu/with-captured-err
          (skills/register-extension-skill!  "---\nname: dup\ndescription: Ext.\n---\nExt body"
                                             {:location "e:dup/SKILL.md" :extension "e"
                                              :owner [:app :extensions "e"]}))
        (t/is (= "File version." (:description (skills/get-skill "dup"))))
        (t/is (not (contains? (registry/by-owner (registry/current) :kmet/skill "dup")
                              [:app :extensions "e"]))
              "the colliding extension registration was refused, not shadowed")
        (finally (fs/delete-tree tmp-dir)
                 (skills/clear-skills!)))))
  (t/testing "missing description is rejected"
    (skills/clear-skills!)
    (tu/with-captured-err
      (skills/register-extension-skill!  "---\nname: nodesc\n---\nNo desc"
                                         {:location "e:nodesc/SKILL.md" :extension "e"}))
    (t/is (nil? (skills/get-skill "nodesc")))
    (skills/clear-skills!)))

(t/deftest test-extension-skill-deregister-targets-its-registration
  ;; Two extensions claim one name: the second is refused (its deregister is a
  ;; no-op and cannot remove the winner); the winner's own fn removes exactly
  ;; its registration.
  (skills/clear-skills!)
  (try
    (let [dereg-winner (skills/register-extension-skill!
                        "---\nname: dereg-winner\ndescription: Winner.\n---\nW"
                        {:location "a:skills/dereg-winner/SKILL.md" :extension "a"
                         :owner [:app :extensions "a"]})
          dereg-loser (tu/with-captured-err
                        (skills/register-extension-skill!
                         "---\nname: dereg-winner\ndescription: Loser.\n---\nL"
                         {:location "b:skills/dereg-winner/SKILL.md" :extension "b"
                          :owner [:app :extensions "b"]}))]
      (dereg-loser)
      (t/is (= "Winner." (:description (skills/get-skill "dereg-winner")))
            "the loser's no-op left the winner in place")
      (dereg-winner)
      (t/is (nil? (skills/get-skill "dereg-winner")) "the winner's fn removes it")
      (t/is (empty? (registry/by-owner (registry/current) :kmet/skill "dereg-winner"))))
    (finally (skills/clear-skills!))))

(t/deftest test-extension-skill-readable-via-read-tool
  (t/testing "extension skill bodies load through the read tool under their location"
    (skills/clear-skills!)
    (let [dereg (skills/register-extension-skill!
                 "---\nname: read-me\ndescription: Readable skill\n---\n# Body\nDo it."
                 {:location "my-ext:skills/read-me/SKILL.md" :extension "my-ext"})]
      (try
        ;; The resolver is the run's binding now (landing 9b), not a process
        ;; cell this namespace installs at load time: it answers from the
        ;; registry handle it was built over, per call.
        (binding [read/*skill-resolver* (skills/content-resolver (registry/current))]
          (t/testing "exact location resolves"
            (let [result (tools/execute-tool (registry/current) "read" {:path "my-ext:skills/read-me/SKILL.md"})]
              (t/is (not (:is-error result)))
              (t/is (str/includes? (:content result) "Do it."))))
          (t/testing "cwd-joined absolute locator resolves (model verbatim join)"
            (let [result (tools/execute-tool (registry/current) "read" {:path (str (fs/cwd) "/my-ext:skills/read-me/SKILL.md")})]
              (t/is (not (:is-error result)))
              (t/is (str/includes? (:content result) "Do it."))))
          (t/testing "backslash-joined locator resolves (Windows path join)"
            (let [result (tools/execute-tool (registry/current) "read" {:path "C:\\work\\my-ext:skills/read-me/SKILL.md"})]
              (t/is (not (:is-error result)))
              (t/is (str/includes? (:content result) "Do it."))))
          (t/testing "offset/limit apply to skill reads"
            (let [result (tools/execute-tool (registry/current) "read" {:path "my-ext:skills/read-me/SKILL.md" :offset 1 :limit 1})]
              (t/is (not (:is-error result)))
              (t/is (str/includes? (:content result) "---"))))
          (t/testing "unknown locator still reports File not found"
            (let [result (tools/execute-tool (registry/current) "read" {:path "my-ext:skills/nope/SKILL.md"})]
              (t/is (:is-error result))
              (t/is (str/includes? (:content result) "File not found"))))
          (t/testing "deregistered skill no longer resolves"
            (dereg)
            (let [result (tools/execute-tool (registry/current) "read" {:path "my-ext:skills/read-me/SKILL.md"})]
              (t/is (:is-error result)))))
        (finally (skills/clear-skills!))))))
