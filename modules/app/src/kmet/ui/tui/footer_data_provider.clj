(ns kmet.ui.tui.footer-data-provider
  "FooterDataProvider — data source for FooterComponent (pi:
   core/footer-data-provider.ts). Pure data, no TUI deps: cwd, git branch
   (cached, resolved lazily), session (usage totals + context estimates),
   configured provider count, and the model context window."
  (:require [kmet.app.project-context :as project-context]
            [kmet.app.session.core :as session]
            [kmet.ai.usage :as usage]
            [kmet.app.compaction.core :as core]))

(defrecord FooterDataProvider [cwd-atom git-branch-atom git-branch-resolved?-atom
                               git-branch-fn
                               session-atom provider-count-atom context-window-atom
                               model-atom provider-atom thinking-atom reasoning-atom])

(defn- resolve-git-branch
  "Local filesystem fallback for the git branch at CWD: reads the repository's
   HEAD through the pure project helper (no subprocess). The TUI injects the
   hub-backed resolver with :git-branch-fn so an attached client reads the
   hub's answer, never its own filesystem."
  [cwd]
  (project-context/git-branch cwd))

(defn make-footer-data-provider
  "Create a FooterDataProvider.
   Options:
     :cwd            — process cwd (default (System/getProperty \"user.dir\"))
     :cwd-atom       — inject the cwd atom instead of creating one (the
                       interactive mode shares it with the chat history, so
                       one write switches both — see fdp-set-cwd!)
     :session        — a kmet.app.session.store/Session or nil
     :provider-count — number of configured providers (pi: availableProviderCount)
     :context-window — model context window in tokens, or nil when unknown
     :model          — current model id
     :provider       — current provider keyword
     :thinking       — current thinking level keyword
     :reasoning      — whether the current model supports reasoning (pi:
                       state.model.reasoning — gates the footer's thinking
                       suffix)
     :git-branch-fn  — 1-arg fn (cwd -> branch) resolving the branch; the TUI
                       passes the hub-backed resolver, default is the local
                       pure fallback"
  [& {:keys [cwd cwd-atom session provider-count context-window model provider thinking reasoning git-branch-fn]
      :or {cwd (System/getProperty "user.dir")
           provider-count 1}}]
  (map->FooterDataProvider
   {:cwd-atom (or cwd-atom (atom cwd))
    :git-branch-atom (atom nil)
    :git-branch-resolved?-atom (atom false)
    :git-branch-fn git-branch-fn
    :session-atom (atom session)
    :provider-count-atom (atom provider-count)
    :context-window-atom (atom context-window)
    :model-atom (atom model)
    :provider-atom (atom provider)
    :thinking-atom (atom thinking)
    :reasoning-atom (atom (boolean reasoning))}))

;; ─── Accessors ─────────────────────────────────────────────────────────────

(defn fdp-get-cwd [provider] @(:cwd-atom provider))

(defn fdp-set-cwd! [provider cwd]
  (reset! (:cwd-atom provider) cwd)
  ;; Branch depends on cwd — invalidate the lazy resolution
  (reset! (:git-branch-atom provider) nil)
  (and (reset! (:git-branch-resolved?-atom provider) false)
       nil))

(defn fdp-get-git-branch
  "Resolve the git branch once per cwd, then return the cached value (pi:
   FooterDataProvider.getGitBranch). fdp-set-cwd! clears the cache because
   the branch depends on the cwd. Uses the injected hub-backed resolver when
   present, else the local pure fallback."
  [provider]
  (when-not @(:git-branch-resolved?-atom provider)
    (reset! (:git-branch-resolved?-atom provider) true)
    (reset! (:git-branch-atom provider)
            ((or (:git-branch-fn provider) resolve-git-branch)
             (fdp-get-cwd provider))))
  @(:git-branch-atom provider))

(defn fdp-get-session [provider] @(:session-atom provider))

(defn fdp-set-session! [provider session]
  (and (reset! (:session-atom provider) session)
       nil))

(defn fdp-get-session-name
  "Session display name from the latest session_info entry (pi:
   getSessionName), or nil when the session has no name."
  [provider]
  (when-let [sess (fdp-get-session provider)]
    (session/get-session-name sess)))

(defn fdp-get-provider-count [provider] @(:provider-count-atom provider))

(defn fdp-set-provider-count!
  "Set the configured provider count shown in the footer (pi:
   FooterDataProvider.setAvailableProviderCount — updated live by the
   /scoped-models selector and cycling)."
  [provider count]
  (and (reset! (:provider-count-atom provider) count)
       nil))

(defn fdp-get-context-window [provider] @(:context-window-atom provider))

(defn fdp-get-model [provider] @(:model-atom provider))

(defn fdp-get-provider [provider] @(:provider-atom provider))

(defn fdp-get-thinking [provider] @(:thinking-atom provider))

(defn fdp-set-model! [provider model]
  (and (reset! (:model-atom provider) model)
       nil))

(defn fdp-set-provider! [provider provider-id]
  (and (reset! (:provider-atom provider) provider-id)
       nil))

(defn fdp-set-thinking! [provider level]
  (and (reset! (:thinking-atom provider) level)
       nil))

(defn fdp-get-reasoning
  "Whether the current model supports reasoning (pi: state.model.reasoning —
   gates the footer's thinking suffix)."
  [provider]
  @(:reasoning-atom provider))

(defn fdp-set-reasoning! [provider reasoning?]
  (and (reset! (:reasoning-atom provider) (boolean reasoning?))
       nil))

(defn fdp-set-context-window! [provider window]
  (and (reset! (:context-window-atom provider) window)
       nil))

(defn fdp-usage-totals
  "Cumulative usage (incl. USD :cost) across all session entries (pi:
   FooterComponent accumulates usage from ALL session entries, not just
   post-compaction)."
  [provider]
  (if-let [sess (fdp-get-session provider)]
    (session/usage-totals sess)
    {:input 0 :output 0 :cache-read 0 :cache-write 0 :cost 0.0}))

(defn fdp-latest-cache-hit-rate
  "Cache hit rate of the most recent assistant message with usage (pi:
   latestCacheHitRate — cacheRead / promptTokens of the latest message), or
   nil when no assistant message reports usage. Only assistant entries count
   (pi: the rate updates on assistant messages only — compaction entries
   carry the summarization call's usage, which does not reflect the
   context). Walks the context (build-context), not the full branch:
   compaction is append-only, so the branch keeps pre-compaction messages
   whose usage reflects the old, larger context."
  [provider]
  (if-let [sess (fdp-get-session provider)]
    (some (fn [e]
            (when (= :assistant (:role e))
              (when-let [u (usage/entry-usage (:usage e))]
                (let [total (+ (:input u) (:cache-read u) (:cache-write u))]
                  (when (pos? total)
                    (double (/ (* 100.0 (:cache-read u)) total)))))))
          (reverse (session/build-context sess)))
    nil))

(defn fdp-context-tokens
  "Estimated tokens of the active session context (pi: getContextUsage →
   estimateContextTokens): the latest assistant message's measured usage
   (input+output+cacheRead+cacheWrite — exactly what was sent to the LLM)
   plus a chars/4 estimate of the entries after it. Returns nil when the
   count is unknown: after the latest compaction only assistant responses
   that came after it in the branch are trusted — kept-tail entries carry
   pre-compaction usage reflecting the old context (pi: unknown until the
   next LLM response — the footer then shows ?/window).
   Measures build-context, not the full branch: compaction is append-only,
   so the branch never shrinks and would show a stale context percentage
   that compaction never relieves."
  [provider]
  (when-let [sess (fdp-get-session provider)]
    (core/context-tokens (session/get-branch sess))))
