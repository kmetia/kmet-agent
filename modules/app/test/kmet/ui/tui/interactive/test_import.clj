(ns kmet.ui.tui.interactive.test-import
  "The /import command: picking a session file, switching the live session, and the
   re-render that follows (pi: handleImportCommand)."
  (:require [clojure.test :as t :refer [deftest testing]]
            [kmet.app.events :as events]
            [kmet.test-utils :as tu]
            [clojure.string :as str]
            [kmet.tui.components.editor :as editor]
            [kmet.tui.protocols :as protocols]
            [kmet.tui.terminal :as terminal]
            [kmet.tui.core :as tui]
            [kmet.app.loop.state :as loop-state]
            [kmet.ui.tui.interactive.layout :as layout]
            [kmet.ui.tui.interactive.turn :as turn]
            [kmet.ui.tui.interactive.session-admin :as session-admin]
            [kmet.ui.tui.chat-history :as chat-history]
            [kmet.ui.tui.dock :as dock]
            [kmet.app.session.core :as session]
            [kmet.app.libs.path :as path]
            [kmet.app.session.lifecycle :as lifecycle]
            [kmet.app.session.runtime :as runtime]
            [kmet.app.skills :as skills]
            [kmet.ui.tui.footer-data-provider :as fdp]
            [babashka.fs :as fs]
            [kmet.app.config :as cfg]
            [kmet.ui.tui.interactive.test-handle-support :as hs]
            [kmet.ui.tui.interactive.test-support :as support]
            [kmet.test-tmp :as test-tmp]))

;; The interactive builtins register the app's whole slash registry; clear it
;; so a later namespace never sees the tree filled by this one.
(t/use-fixtures :each hs/with-boot tu/with-clean-app-registries)

;; ─── /import (pi: handleImportCommand) ────────────────────────────────────

(defn- import-test-cs
  "CoreState for the /import and resume tests over a real handle: real
   chat/session/agent/footer state so the resume path runs for real (pi:
   importFromJsonl swaps the runtime), with only the dock and the render calls
   stubbed (no terminal in tests). SESSIONS-DIR, when given, is the runtime
   config's sessions root — the home of a missing-cwd fork.

   The footer provider and the chat history read the handle's runtime cwd, as
   in build-layout, and the state's system-prompt options carry a
   launch-project context file — the switch must keep them (only the cwd line
   follows the session's working directory)."
  ([active-sess] (import-test-cs active-sess nil))
  ([active-sess sessions-dir]
   (let [handle (hs/handle-with {:session active-sess :config {:eval-only false}})
         ch (chat-history/make-chat-history :cwd-fn #(runtime/cwd handle))
         prov (fdp/make-footer-data-provider :cwd-atom (:cwd handle) :session active-sess)
         ed (editor/make-editor)
         prompt-opts {:cwd (runtime/cwd handle)
                      :context-files [{:path "AGENTS.md" :content "LAUNCH-PROJECT CONTEXT"}]}
         ag (runtime/agent-state handle)]
     (reset! (:system-prompt-opts ag) prompt-opts)
     (reset! (:system ag) (apply skills/build-system-prompt (mapcat identity prompt-opts)))
     (hs/core-state handle
                    (cond-> {:tui nil
                             :chat-history ch
                             :editor ed
                             :current-editor-atom (atom ed)
                             :footer-provider prov}
                      sessions-dir (assoc :config (assoc cfg/default-config
                                                         :session-dir sessions-dir)))))))

(defn- append-message!
  "Persist a user+assistant pair — a session file is written lazily (G4),
   so it needs an assistant message to exist on disk."
  [sess text]
  (session/append-entry sess {:role :user :content [{:type :text :text text}]})
  (session/append-entry sess {:role :assistant :content [{:type :text :text "ok"}]}))

(deftest test-import-path-argument
  (testing "pi: getPathCommandArgument (shared with /export) — quotes are
            stripped, trailing arguments ignored, an unterminated quote is
            no argument at all"
    (let [parse (var path/parse-path-argument)]
      (t/is (nil? (parse "")))
      (t/is (nil? (parse "   ")))
      (t/is (= "a.ednl" (parse "a.ednl")))
      (t/is (= "a.ednl" (parse "a.ednl extra ignored")))
      (t/is (= "my file.ednl" (parse "  \"my file.ednl\" extra")))
      (t/is (= "my file.ednl" (parse "'my file.ednl'")))
      (t/is (nil? (parse "\"unterminated"))))))

(deftest test-session-switch-drops-runtime-tool-selection
  (testing "pi: a session switch (kmet -c at launch, /resume, /import)
            recreates the runtime from settings — the outgoing session's
            runtime tool selection must not leak into the resumed one"
    (let [dir (test-tmp/temp-dir! "test-switch-tools-")
          project (str (fs/path dir "project"))]
      (try
        (fs/create-dirs (fs/path project ".kmet"))
        (spit (str (fs/path project ".kmet" "settings.edn"))
              (pr-str {:resources {:tools ["-bash"]}}))
        (let [outgoing (session/create-session (str dir "/out") {:cwd project})
              _ (append-message! outgoing "hello")
              incoming (session/create-session (str dir "/in") {:cwd project})
              _ (append-message! incoming "imported question")
              cs (import-test-cs outgoing)
              ag (fn [] (runtime/agent-state (:engine cs)))
              active-names (fn [] (into #{} (map :name) (loop-state/active-tools (ag))))
              prompt-tool-names (fn []
                                  (into #{}
                                        (map :name)
                                        (get-in @(:system-prompt-opts (ag)) [:tools])))]
          (t/is (not (contains? (active-names) "bash"))
                "the project's configured surface excludes bash")
          (testing "a /tools selection in the outgoing session enables bash"
            (loop-state/set-active-tools! (ag) (conj (vec (active-names)) "bash"))
            (t/is (contains? (active-names) "bash"))
            (t/is (contains? (prompt-tool-names) "bash")
                  "the system prompt options follow the runtime selection"))
          (with-redefs [tui/tui-request-render (fn [_])
                        tui/tui-set-focus (fn [_ _])]
            (session-admin/restore-session! cs incoming true))
          (t/is (nil? @(:active-tools (ag)))
                "the runtime allowlist does not carry over")
          (t/is (not (contains? (active-names) "bash"))
                "the new session world's selection governs the resumed session")
          (t/is (not (contains? (prompt-tool-names) "bash"))
                "and the rebuilt prompt options agree"))
        (finally (fs/delete-tree dir))))))

(deftest test-the-startup-restore-keeps-the-run-tools
  (testing "a --tools run whose session has entries (the driver records the
            selection as a :tool-change entry) keeps its selection across the
            startup restore, which applies the session's settings and clears
            the override"
    (let [dir (test-tmp/temp-dir! "test-startup-tools-")
          sess (session/create-session dir)
          handle (hs/handle-with {:session sess :config {:tools ["eval"]}})
          cs (hs/core-state handle {:tui nil})]
      (try
        (t/is (= #{"eval"} @(:active-tools (runtime/agent-state handle))))
        (with-redefs [tui/tui-request-render (fn [_])]
          (session-admin/restore-session! cs sess true))
        (t/is (= #{"eval"} @(:active-tools (runtime/agent-state handle)))
              "the run's --tools selection survives the startup restore")
        (t/is (= #{"eval"} (runtime/enabled-tool-names handle)))
        (finally (fs/delete-tree dir))))))

(deftest test-a-session-switch-updates-the-front-ends-shadow-session
  (testing "the front end updates its client-side shadow after a move; the
            extension session context travels with the hub session, so there
            is no process-wide install to keep in step"
    (let [dir (test-tmp/temp-dir! "test-install-session-")]
      (try
        (let [outgoing (session/create-session (str dir "/out"))
              _ (append-message! outgoing "hello")
              incoming (session/create-session (str dir "/in"))
              _ (append-message! incoming "imported")
              cs (import-test-cs outgoing)]
          (with-redefs [tui/tui-request-render (fn [_])
                        tui/tui-set-focus (fn [_ _])]
            (session-admin/restore-session! cs incoming true))
          (t/is (= (:id incoming) (:id (runtime/session (:engine cs))))))
        (finally (fs/delete-tree dir))))))

(deftest test-resume-missing-cwd-continue-and-cancel
  (testing "the resume path asks Continue/Fork/Cancel; Continue loads the
            session in the current cwd, Cancel leaves the current session"
    (let [dir (test-tmp/temp-dir! "test-resume-gone-cwd-")
          gone (str dir "/gone-project")]
      (try
        (let [src (session/create-session (str dir "/src") {:cwd gone})
              _ (append-message! src "from a deleted project")
              active (session/create-session (str dir "/dest"))
              _ (append-message! active "hello")
              cs (import-test-cs active (str dir "/sessions"))
              before (fdp/fdp-get-cwd (:footer-provider cs))
              sel-ref (atom nil)]
          (with-redefs [tui/tui-request-render (fn [_])
                        tui/tui-set-focus (fn [_ _])
                        dock/mount! (support/capture-mount! sel-ref)]
            (session-admin/switch-to-session! cs (:file src))
            (t/is (some? @sel-ref) "the missing-cwd choice is mounted")
            (protocols/handle-input @sel-ref "\r")  ;; Continue
            (t/is (= (:id src) (:id (runtime/session (:engine cs))))
                  "Continue loads the session")
            (t/is (= before (fdp/fdp-get-cwd (:footer-provider cs)))
                  "in the current cwd")))
        (finally (fs/delete-tree dir))))
    (let [dir (test-tmp/temp-dir! "test-resume-gone-cwd-cancel-")
          gone (str dir "/gone-project")]
      (try
        (let [src (session/create-session (str dir "/src") {:cwd gone})
              _ (append-message! src "from a deleted project")
              active (session/create-session (str dir "/dest"))
              _ (append-message! active "hello")
              cs (import-test-cs active (str dir "/sessions"))
              before (fdp/fdp-get-cwd (:footer-provider cs))
              sel-ref (atom nil)]
          (with-redefs [tui/tui-request-render (fn [_])
                        tui/tui-set-focus (fn [_ _])
                        dock/mount! (support/capture-mount! sel-ref)]
            (session-admin/switch-to-session! cs (:file src))
            (protocols/handle-input @sel-ref "\u001b[B")
            (protocols/handle-input @sel-ref "\u001b[B")  ;; Cancel
            (protocols/handle-input @sel-ref "\r")
            (t/is (= (:id active) (:id (runtime/session (:engine cs))))
                  "Cancel keeps the current session")
            (t/is (= before (fdp/fdp-get-cwd (:footer-provider cs))))))
        (finally (fs/delete-tree dir))))))

(deftest test-resume-missing-cwd-fork
  (testing "Fork on resume copies the session into the current cwd, leaving
            the original untouched (pi: switchToForkedSession)"
    (let [dir (test-tmp/temp-dir! "test-resume-fork-gone-cwd-")
          gone (str dir "/gone-project")
          sessions-dir (str dir "/sessions")]
      (try
        (let [src (session/create-session (str dir "/src") {:cwd gone})
              _ (append-message! src "from a deleted project")
              src-file (:file src)
              active (session/create-session (str dir "/dest"))
              _ (append-message! active "hello")
              cs (import-test-cs active sessions-dir)
              before (fdp/fdp-get-cwd (:footer-provider cs))
              sel-ref (atom nil)]
          (with-redefs [tui/tui-request-render (fn [_])
                        tui/tui-set-focus (fn [_ _])
                        dock/mount! (support/capture-mount! sel-ref)]
            (session-admin/switch-to-session! cs src-file)
            (protocols/handle-input @sel-ref "\u001b[B")  ;; down → Fork
            (protocols/handle-input @sel-ref "\r")
            (let [live (runtime/session (:engine cs))]
              (t/is (not= (:id src) (:id live)) "the fork has a new session id")
              (t/is (not= src-file (:file live)) "the original file is untouched")
              (t/is (fs/exists? src-file) "the original stays on disk")
              (t/is (= before (fdp/fdp-get-cwd (:footer-provider cs)))
                    "the runtime cwd stays the current folder")
              (t/is (= (str (fs/absolutize before)) (get-in live [:header :cwd])))
              (t/is (str/starts-with? (:file live) (str (fs/absolutize sessions-dir)))))))
        (finally (fs/delete-tree dir))))))

(deftest test-resume-missing-cwd-fork-veto-cleans-up
  (testing "an extension vetoing the fork switch removes the new copy and
            leaves the current session live"
    (let [dir (test-tmp/temp-dir! "test-resume-fork-veto-")
          gone (str dir "/gone-project")
          sessions-dir (str dir "/sessions")
          ctx-ref (atom nil)]
      (try
        (let [src (session/create-session (str dir "/src") {:cwd gone})
              _ (append-message! src "from a deleted project")
              src-file (:file src)
              active (session/create-session (str dir "/dest"))
              _ (append-message! active "hello")
              cs (import-test-cs active sessions-dir)
              ch (:chat-history cs)
              sel-ref (atom nil)]
          (tu/clear-listeners! (runtime/agent-ctx (:engine cs)))
          (reset! ctx-ref (runtime/agent-ctx (:engine cs)))
          (events/on! @ctx-ref :session-before-switch (fn [_] {:cancel true}))
          (with-redefs [tui/tui-request-render (fn [_])
                        tui/tui-set-focus (fn [_ _])
                        dock/mount! (support/capture-mount! sel-ref)]
            (session-admin/switch-to-session! cs src-file)
            (protocols/handle-input @sel-ref "\u001b[B")  ;; down → Fork
            (protocols/handle-input @sel-ref "\r")
            (t/is (= (:id active) (:id (runtime/session (:engine cs))))
                  "the current session stays live")
            (t/is (empty? (fs/glob sessions-dir "**.ednl"))
                  "the fork copy is removed")
            (t/is (fs/exists? src-file) "the original stays on disk")
            (t/is (some #(and (= :status (:role %))
                              (str/includes? (str (:content %)) "cancelled"))
                        @(:messages-atom ch)))))
        (finally
          (when @ctx-ref (tu/clear-listeners! @ctx-ref))
          (fs/delete-tree dir))))))

(deftest test-startup-missing-cwd-prompt-fork
  (testing "startup --session asks about a gone recorded cwd; Fork copies the
            session into the current cwd (pi: forkSessionOrExit)"
    (let [dir (test-tmp/temp-dir! "test-startup-fork-gone-cwd-")
          gone (str dir "/gone-project")
          sessions-dir (str dir "/sessions")]
      (try
        (let [src (session/create-session (str dir "/src") {:cwd gone})
              _ (append-message! src "from a deleted project")
              src-file (:file src)
              active (session/create-session (str dir "/dest"))
              _ (append-message! active "hello")
              cs (import-test-cs active sessions-dir)
              before (fdp/fdp-get-cwd (:footer-provider cs))
              sel-ref (atom nil)]
          (with-redefs [tui/tui-request-render (fn [_])
                        tui/tui-set-focus (fn [_ _])
                        dock/mount! (support/capture-mount! sel-ref)]
            (session-admin/prompt-missing-cwd! cs src-file)
            (t/is (some? @sel-ref) "the startup choice is mounted")
            (protocols/handle-input @sel-ref "\u001b[B")  ;; down → Fork
            (protocols/handle-input @sel-ref "\r")
            (let [live (runtime/session (:engine cs))]
              (t/is (not= (:id src) (:id live)) "the fork has a new session id")
              (t/is (fs/exists? src-file) "the original stays on disk")
              (t/is (= before (fdp/fdp-get-cwd (:footer-provider cs)))))))
        (finally (fs/delete-tree dir))))))

(deftest test-path-argument-empty-is-none
  (testing "a quoted but empty path argument reads as none (pi:
            getPathCommandArgument) — /export falls back to its default and
            /import to its usage line instead of resolving the process cwd"
    (let [parse (var path/parse-path-argument)]
      (t/is (nil? (parse "")))
      (t/is (nil? (parse "   ")))
      (t/is (nil? (parse "\"\"")))
      (t/is (nil? (parse "''")))
      (t/is (nil? (parse "\"   \"")))
      (t/is (= "/tmp/x.ednl" (parse "\"/tmp/x.ednl\"")))
      (t/is (= "/tmp/x.ednl" (parse "/tmp/x.ednl extra"))))))

(deftest test-summarization-retry-event-handlers
  (testing "the summarization retry events drive the status area (pi:
            summarization_retry_scheduled → error line + RetryStatusIndicator,
            _attempt_start → the compaction/branch-summary indicator,
            _finished → the kind-gated retry clear)"
    (let [cs (support/test-status-cs)
          h ((var layout/make-agent-event-handler)
             {:chat-history (chat-history/make-chat-history)
              :tui {:render-requested? (atom false)}
              :cs-ref (atom cs)
              :pending-tool-comps (atom {})})]
      (h {:type :summarization-retry-scheduled
          :attempt 1 :max-attempts 3 :delay-ms 2000
          :error-message "rate limit exceeded"})
      (t/is (= :retry (:kind @(:status-current cs)))
            "the retry countdown took the status slot")
      (t/is (some #(str/includes? % "Retrying (1/3)") (support/status-lines cs))
            "pi's countdown text renders")
      (h {:type :summarization-retry-attempt-start :source :compaction
          :reason :threshold})
      (t/is (= :compaction (:kind @(:status-current cs)))
            "the retried compaction re-shows its indicator")
      (h {:type :summarization-retry-attempt-start :source :branch-summary})
      (t/is (= :branch-summary (:kind @(:status-current cs)))
            "a retried branch summarization re-shows the branch indicator")
      (h {:type :summarization-retry-finished})
      (t/is (= :branch-summary (:kind @(:status-current cs)))
            "the retry clear is kind-gated (pi: clearStatusIndicator)"))))

(deftest test-same-cwd-spelled-differently-is-not-a-switch
  (testing "a session whose recorded cwd differs only in spelling (trailing
            slash) leaves the runtime cwd and the prompt alone — the
            comparison is spelling-insensitive"
    (let [dir (test-tmp/temp-dir! "test-cwd-spelling-")
          project (str dir "/project")
          spelled (str project "/")]
      (try
        (fs/create-dirs project)
        (let [sess (session/create-session (str dir "/sessions") {:cwd project})
              engine (hs/handle-with {:session sess :cwd spelled})]
          (t/is (= spelled ((var lifecycle/apply-session-cwd!) engine sess))
                "the cwd in effect is returned unchanged")
          (t/is (= spelled (runtime/cwd engine)) "and kept as spelled"))
        (finally (fs/delete-tree dir))))))

(deftest test-set-terminal-progress-clears-when-disabled
  (testing "a turn end clears even while the setting is off; activation
            stays gated (pi gates both ends, leaving its keepalive asserting
            after a mid-turn disable)"
    (let [missing (str (fs/absolutize (fs/file "target" (str "test-progress-missing-"
                                                             (System/currentTimeMillis))))
                       "/settings.edn")
          calls (atom [])
          term (reify terminal/ITerminal
                 (start! [_ _ _] nil)
                 (stop! [_] nil)
                 (started? [_] true)
                 (write-output [_ _] nil)
                 (read-input [_ _] -1)
                 (columns [_] 80)
                 (rows [_] 24)
                 (set-progress! [_ active] (swap! calls conj active)))
          cs (hs/core-state (hs/new-handle)
                            {:config {:show-terminal-progress false}
                             :tui {:terminal (atom term)}})]
      (with-redefs [cfg/global-settings-path (fn [] missing)]
        ((var turn/set-terminal-progress!) cs false)
        (t/is (= [false] @calls) "the clear passes while disabled")
        ((var turn/set-terminal-progress!) cs true)
        (t/is (= [false] @calls) "activation is still settings-gated")))))



