(ns kmet.ui.tui.interactive.state
  "Shared state of the interactive mode: the CoreState record, the
   process config ref, session-directory helpers, header formatting,
   and the live-state updaters (footer/title/border + selector
   mounting) called from every interactive section."
  (:require [clojure.string :as str]
            [babashka.fs :as fs]
            [kmet.app.config :as cfg]
            [kmet.app.session.core :as session]
            [kmet.app.session.resume :as session-resume]
            [kmet.ui.client :as runtime]
            [kmet.app.keybindings :as app-kb]
            [kmet.ui.tui.key-hint :as key-hint]
            [kmet.ui.tui.footer-data-provider :as fdp]
            [kmet.tui.theme :as th]
            [kmet.tui.terminal :as term]
            [kmet.app.libs.host :as host]))

;; ─── Session helpers ───────────────────────────────────────────────────────

(defn ensure-session-dir
  "The base sessions dir (created). Listings (resume-session) walk it plus
   its cwd-encoded subdirectories (pi: listAll — G2), so legacy flat session
   files remain visible alongside per-project ones. CONFIG is the loaded
   config map."
  [config]
  (let [d (cfg/get-session-dir config)]
    (fs/create-dirs d)
    d))

(defn ensure-cwd-session-dir
  "The sessions dir for a cwd — where new sessions are placed:
   BASE/<encode-cwd CWD>/ (pi: getDefaultSessionDir — per-project isolation, G2).
   CONFIG is the loaded or runtime config map and CWD is the directory the
   session belongs to."
  [config cwd]
  (let [dir (session/session-dir-for-cwd (cfg/get-session-dir config) cwd)]
    (fs/create-dirs dir)
    dir))

(defn runtime-cwd
  "The working directory of CS's runtime (pi: AgentSession._cwd, seeded from
   the active session's recorded cwd): the live value the footer pwd, the
   extension ctx.cwd, and tool components read. The footer data provider
   holds the runtime's cwd atom in production; a test CoreState without one
   falls back to the engine's, else the process cwd."
  [cs]
  (or (some-> (:footer-provider cs) fdp/fdp-get-cwd)
      (runtime/cwd (:engine cs))
      (str (fs/cwd))))

(defn turn-running?
  "True while a prompt has not settled. The run owns the turn flag — an
   engine's prompt wrapper or a handle's start/settle — and a nil engine
   counts as idle."
  [cs]
  (runtime/turn-running? (:engine cs)))

(defn cancel-bash!
  "Ask the mode's running bash command to stop: signal it and drop the
   running flag (the executor returns, the bash future records the result
   and marks its component complete). True when one was running, else
   false."
  [cs]
  (if @(:bash-running? cs)
    (do (reset! (:bash-signal cs) true)
        (reset! (:bash-running? cs) false)
        true)
    false))

(def bash-settle-ms
  "How long a branch move waits for a cancelled bash command to record its
   result. On expiry the caller abandons the future; the branch guard drops
   the late result instead of writing it to the new branch."
  1000)

(defn settle-bash!
  "Cancel a running bash command and wait (bounded by `bash-settle-ms`) for
   its result to be recorded. A branch move calls this before it changes the
   leaf; on expiry the caller clears `:bash-future` and proceeds, and the
   branch guard drops the late result."
  [cs]
  (cancel-bash! cs)
  (if-let [f (some-> (:bash-future cs) deref)]
    (try
      (not= ::timeout (deref f bash-settle-ms ::timeout))
      (catch InterruptedException _
        false)
      (catch Throwable _
        true))
    true))

(defn find-session
  "Most recent session for the current cwd (pi: continueRecent →
   findMostRecentSession — header-based discovery in the cwd-encoded dir;
   legacy headerless sessions and other-cwd files are excluded, no fallback).
   Used by --continue so the current project's last session is resumed.
   CONFIG is the loaded config map."
  [config]
  (let [base-dir (ensure-session-dir config)
        cwd (str (fs/cwd))]
    (->> [(session/session-dir-for-cwd base-dir cwd)
          (session/legacy-session-dir-for-cwd base-dir cwd)]
         (keep #(session/find-most-recent-session % cwd))
         (sort-by #(.toMillis (fs/last-modified-time %)) >)
         first)))

(defn format-resume-command
  "The shell-text resume command for SESS (pi formatResumeCommand), or nil
   when there is nothing to resume. The argv also feeds the OSC 7577 reporter
   (`kmet.app.session.resume/resume-args`)."
  [sess config]
  (session-resume/format-resume-command sess config))

;; ─── Core state ────────────────────────────────────────────────────────────

(defrecord CoreState [tui
                      chat-history
                      editor
                      current-editor-atom
                      header-comp
                      loaded-resources-comp
                      anim-timer
                      footer-comp
                      footer-provider
                      status-indicator
                      status-root
                      status-current
                      pending-messages-comp
                      pending-tool-comps
                      bash-running?
                      bash-signal
                      bash-future
                      pending-bash-components
                      pending-messages-container
                      dock-root
                      dock-stack
                      theme-controller
                      ;; the kmet.app.session.runtime engine; the layout owns
                      ;; view state and subscribes to the engine's stream. With
                      ;; a client, the handle also carries :tui-client and
                      ;; :tui-state for the protocol reads/settings.
                      engine
                      ;; the session registry that owns the live agent, and the
                      ;; client connection the TUI attached through (`nil` on
                      ;; a composition that mounts no registry)
                      session-registry
                      session-id
                      client-conn
                      ;; the run's composition ctx: `/units` and /reload's
                      ;; stage re-seat read it, so the mode never reaches for a
                      ;; process root it was not given
                      ctx])

;; ─── Formatting helpers ────────────────────────────────────────────────────

(defn- fmt-key-hint
  "Pi: keyHint — dim key + muted description, from the live keybindings."
  [id desc]
  (key-hint/key-hint id desc))

(defn- fmt-raw-hint
  "Pi: rawKeyHint — dim literal key text + muted description."
  [key desc]
  (str (th/dim key) (th/fg (th/get-current-theme) :muted (str " " desc))))

(defn- fmt-header-logo
  "Pi: logo — bold accent app name, followed by the hosting runtime in
   parentheses (kmet deviation)."
  []
  (th/bold (th/fg (th/get-current-theme) :accent
                  (str "kmet (" (host/runtime-name) ")"))))

(defn fmt-header-compact
  "Compact welcome header (pi: compactInstructions + compactOnboarding)."
  []
  (let [expand-key (or (app-kb/key-text "app.tools.expand") "Ctrl+O")
        compact-instructions
        (str/join (th/dim " · ")
                  [(fmt-key-hint "app.interrupt" "interrupt")
                   (fmt-raw-hint (str (or (app-kb/key-text "app.clear") "Ctrl+C")
                                      "/" (or (app-kb/key-text "app.exit") "Ctrl+D"))
                                 "clear/exit")
                   (fmt-raw-hint "/" "commands")
                   (fmt-raw-hint "!" "bash")
                   (fmt-key-hint "app.tools.expand" "more")])
        compact-onboarding (th/dim (str "Press " expand-key " to show full startup help and loaded resources."))]
    (str (fmt-header-logo) "\n" compact-instructions "\n" compact-onboarding)))

(defn fmt-header-full
  "Full welcome header (pi: expandedInstructions)."
  []
  (let [clear-key (or (app-kb/key-text "app.clear") "Ctrl+C")
        expanded-instructions
        (str/join "\n"
                  [(fmt-key-hint "app.interrupt" "to interrupt")
                   (fmt-key-hint "app.clear" "to clear")
                   (fmt-raw-hint (str clear-key " twice") "to exit")
                   (fmt-key-hint "app.exit" "to exit (empty)")
                   (fmt-key-hint "app.quit" "to quit anywhere")
                   (fmt-key-hint "app.thinking.cycle" "to cycle thinking level")
                   (fmt-key-hint "app.model.cycleForward" "to cycle models")
                   (fmt-key-hint "app.model.select" "to select model")
                   (fmt-key-hint "app.tools.expand" "to cycle tool display")
                   (fmt-key-hint "app.thinking.toggle" "to expand thinking")
                   (fmt-key-hint "app.editor.external" "for external editor")
                   (fmt-raw-hint "/" "for commands")
                   (fmt-raw-hint "!" "to run bash")
                   (fmt-raw-hint "!!" "to run bash (no context)")
                   (fmt-key-hint "app.message.followUp" "to queue follow-up")
                   (fmt-key-hint "app.message.dequeue" "to edit all queued messages")])
        onboarding (th/dim "kmet can explain its own features. Ask it how to use or extend kmet.")]
    (str (fmt-header-logo) "\n" expanded-instructions "\n\n" onboarding)))

(defn update-editor-border-color!
  "Update the editor border color to reflect the given thinking LEVEL.
   Pi: updateEditorBorderColor — sets borderColor based on session.thinkingLevel.
   Reads the ACTIVE theme (not the config :theme setting, which is a stale
   startup snapshot after /theme), so a theme switch re-styles the border."
  [cs level]
  (reset! (:border-fn (:editor cs))
          (th/get-thinking-border-color (th/get-current-theme) level)))

(defn update-footer!
  "Sync the footer's session data source (cs → fdp bridge). No explicit
   invalidation: the footer's render body reads the fdp atoms and the live
   session :entries/:leaf-id atoms explicitly through tracked-deref, so
   every change here re-derives the footer and schedules the frame
   reactively (§3.4 hook)."
  [cs]
  (fdp/fdp-set-session! (:footer-provider cs) (runtime/session (:engine cs)))
  nil)

(defn update-terminal-title!
  "Set the terminal window title to \"kmet - <session name> - <cwd basename>\"
   (pi: updateTerminalTitle — the session's runtime cwd, not the process
   cwd). The session display name is included when set (/name); an explicit
   empty name clears it, falling back to just app + cwd. No-ops when the
   TUI/terminal isn't live (e.g. tests with a stub tui)."
  [cs]
  (let [title (str "kmet"
                   (when-let [name (session/get-session-name (runtime/session (:engine cs)))]
                     (str " - " name))
                   " - " (fs/file-name (runtime-cwd cs)))]
    (when-let [term (:terminal (:tui cs))]
      (term/set-title! @term title))))
