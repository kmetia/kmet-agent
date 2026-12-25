(ns kmet.app.session.resume
  "The resume command for a stored session — pi formatResumeCommand and the
   argv the OSC 7577 reporter repeats. App-level so a headless process can
   build it without loading the TUI."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [kmet.app.config :as cfg]
            [kmet.app.libs.host :as host]
            [kmet.app.session.core :as session]))

(defn- quote-if-needed
  "pi quoteIfNeeded — leave safe shell tokens bare, else single-quote with
   escaped single quotes."
  [value]
  (if (and (seq value)
           (every? (fn [c]
                     (or (Character/isLetterOrDigit ^char c)
                         (contains? #{\_ \- \. \/ \~ \: \@} c)))
                   value))
    value
    (str "'" (str/replace value "'" "'\\''") "'")))

(defn resume-args
  "The argv that opens SESS in a new process, or nil when there is no
   persisted file yet.

   The command names --agent-dir when the effective agent directory is
   non-default and --session-dir when the session layout is (pi:
   getResumeArgs). Quoting is the formatter's job."
  [sess config]
  (when (and sess (:file sess) (fs/exists? (:file sess)))
    (let [base-dir (cfg/get-session-dir config)
          default-base (cfg/expand-path "~/.kmet/sessions")
          base-is-default? (try
                             (= (str (fs/canonicalize base-dir))
                                (str (fs/canonicalize default-base)))
                             (catch Exception _
                               (= base-dir default-base)))
          actual-dir (str (fs/parent (:file sess)))
            ;; the recorded header cwd, not session/session-cwd (which checks
            ;; existence): the hint needs the directory the session *belongs*
            ;; to even when it is gone — expected-dir below is derived from it
          sess-cwd (or (get-in sess [:header :cwd]) (str (fs/cwd)))
          expected-dir (session/session-dir-for-cwd base-dir sess-cwd)
            ;; Pi's usesDefaultSessionDir: true only when sessionDir equals
            ;; the encoded default for its cwd. For kmet that is actual-dir
            ;; == expected-dir *and* the base itself is the default base.
            ;; A custom base is always non-default even when the per-cwd
            ;; dir matches. An out-of-tree file (absolute --session path)
            ;; is also non-default.
          uses-default? (and base-is-default?
                             (try
                               (= (str (fs/canonicalize actual-dir))
                                  (str (fs/canonicalize expected-dir)))
                               (catch Exception _
                                 (= actual-dir expected-dir))))
          session-dir-arg (when-not uses-default?
                            (if (not base-is-default?)
                              base-dir
                              actual-dir))
          agent-dir-arg (when-not (cfg/uses-default-agent-dir?)
                          ["--agent-dir"
                           (str (fs/absolutize (cfg/get-agent-dir)))])]
      (cond-> ["kmet"]
        agent-dir-arg (into agent-dir-arg)
        session-dir-arg (into ["--session-dir" session-dir-arg])
        true (into ["--session" (:id sess)])))))

(defn format-args
  "Format resume ARGS as shell text, or nil when there are none."
  [args]
  (when (seq args)
    (str/join " " (map quote-if-needed args))))

(defn format-resume-command
  "The resume command as shell text for the user to copy, or nil when there is
   nothing to resume or stdout is not a terminal. The 3-arity takes TTY? from
   a protocol client instead of reading the server's own stdout."
  ([sess config]
   (when (host/stdout-tty?)
     (format-resume-command sess config true)))
  ([sess config tty?]
   (when tty?
     (format-args (resume-args sess config)))))


