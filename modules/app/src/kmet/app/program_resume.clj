(ns kmet.app.program-resume
  "OSC 7577 program resume: the protocol encoding, the terminal token, and the
   process-wide reporter. The encoding lives here rather than in the TUI layer
   because app business code must not require a front end; the TUI supplies
   only the live-terminal write."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [kmet.app.child-env :as child-env]
            [kmet.app.session.lifecycle :as lifecycle]
            [kmet.app.session.resume :as session-resume]))

(def ^:private max-sequence-bytes 2048)
(def ^:private max-argv-elements 64)
(def ^:private base64-chars
  "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/")
(def ^:private control-chars
  (set (map char (concat (range 0 32) (range 127 160)))))

(defn- utf8-bytes [s]
  (.getBytes (str s) "UTF-8"))

(defn- base64
  "Base64 of TEXT's UTF-8 bytes, padded as the protocol requires. A pure
   encoder so the report also works on hosts without java.util.Base64."
  [text]
  (let [bs (utf8-bytes text)
        n (alength bs)]
    (loop [i 0, out (transient [])]
      (if (>= i n)
        (apply str (persistent! out))
        (let [b0 (bit-and (aget bs i) 0xff)
              b1 (if (< (inc i) n) (bit-and (aget bs (inc i)) 0xff) 0)
              b2 (if (< (+ i 2) n) (bit-and (aget bs (+ i 2)) 0xff) 0)
              triple (bit-or (bit-shift-left b0 16)
                             (bit-shift-left b1 8)
                             b2)]
          (recur (+ i 3)
                 (reduce conj! out
                         [(get base64-chars (bit-and (bit-shift-right triple 18) 63))
                          (get base64-chars (bit-and (bit-shift-right triple 12) 63))
                          (if (< (inc i) n)
                            (get base64-chars (bit-and (bit-shift-right triple 6) 63))
                            \=)
                          (if (< (+ i 2) n)
                            (get base64-chars (bit-and triple 63))
                            \=)])))))))

(defn- sha256-hex [text]
  (let [md (java.security.MessageDigest/getInstance "SHA-256")
        digest (.digest md (utf8-bytes text))]
    (apply str (map (fn [b] (format "%02x" (bit-and b 0xff))) digest))))

(defn- current-pid
  "The process id the terminal associates the report with. Fully qualified so
   Babashka's SCI resolves the class; 0 when the host cannot answer."
  []
  (try
    (-> (java.lang.ProcessHandle/current) .pid)
    (catch Throwable _ 0)))

(defn- reportable-text? [text]
  (and (string? text)
       (not-any? control-chars text)))

(defn- bare-program? [program]
  (and (seq program)
       (not (str/starts-with? program "-"))
       (not (str/includes? program "/"))
       (not (str/includes? program "\\"))))

(defn- reportable-command? [{:keys [argv cwd]}]
  (and (sequential? argv)
       (<= 1 (count argv) max-argv-elements)
       (let [program (first argv)]
         (and (reportable-text? program)
              (or (bare-program? program) (fs/absolute? program))
              (every? reportable-text? argv)))
       (or (nil? cwd)
           (and (fs/absolute? cwd) (reportable-text? cwd)))))

(defn- format-report [pairs {:keys [token pid time]}]
  (let [body (str "pid=" pid ":time=" time ":" (str/join ":" pairs))
        mac (sha256-hex (str body ":" token))
        sequence (str "\u001b]7577;" body ":mac=" mac "\u001b\\")]
    (when (<= (alength (utf8-bytes sequence)) max-sequence-bytes)
      sequence)))

(defn format-program-resume
  "The OSC 7577 report for COMMAND ({:argv [...] :cwd absolute-or-nil}), or
   nil when the protocol cannot carry it (control characters, a relative
   program or cwd, or over the limits). The caller then sends
   `format-program-resume-clear` so the terminal does not resume an older
   command in its place."
  [command sender]
  (when (reportable-command? command)
    (format-report (cond-> [(str "argv="
                                 (str/join "," (map base64 (:argv command))))]
                     (some? (:cwd command))
                     (conj (str "cwd=" (base64 (:cwd command)))))
                   sender)))

(defn format-program-resume-clear
  "The OSC 7577 report that removes the sender's command, for example when the
   user quits the program."
  [sender]
  (format-report ["clear=1"] sender))

(defn reporter
  "A stateful reporter over WRITE! (one protocol sequence per call) and
   COMMAND-FN (the current {:argv :cwd}, or nil when there is nothing to
   resume). Returns :report!, :report-if-none!, :report-again! and :clear!."
  [{:keys [token write! command-fn]}]
  (let [reported (atom nil)
        sender (fn []
                 {:token token
                  :pid (current-pid)
                  :time (quot (System/currentTimeMillis) 1000)})
        send! (fn [command]
                (let [text (or (when command
                                 (format-program-resume command (sender)))
                               (format-program-resume-clear (sender)))]
                  (when text (write! text))
                  (reset! reported (when command (pr-str command)))
                  nil))
        report! (fn []
                  (let [command (when command-fn (command-fn))]
                    (when (not= (when command (pr-str command)) @reported)
                      (send! command))))]
    {:report! report!
     :report-if-none! (fn []
                        (when (nil? @reported)
                          (report!)))
     :report-again! (fn []
                      (let [command (when command-fn (command-fn))]
                        (when (or command (some? @reported))
                          (send! command))))
     :clear! (fn []
               (when (some? @reported)
                 (send! nil)))}))

(defonce ^:private active (atom nil))

(defn token
  "The terminal's OSC 7577 token, or nil (see kmet.app.child-env/token)."
  []
  (child-env/token))

(defn resume-command
  "The {:argv [...] :cwd ...} the terminal runs to bring SESS back, or nil
   when there is no persisted file. RESTRICTION-FLAGS are the raw restriction
   and resource flags typed at startup (pi: resumeFlags): they are appended so
   a resumed session does not come back with more access. A relative flag
   would point elsewhere after a session switch, so flags are only reported
   when the session's cwd is the process cwd (pi's rule)."
  [sess config restriction-flags]
  (when-let [argv (session-resume/resume-args sess config)]
    (let [cwd (str (fs/absolutize (or (get-in sess [:header :cwd]) (fs/cwd))))]
      (when (or (empty? restriction-flags)
                (= cwd (str (fs/absolutize (fs/cwd)))))
        {:argv (into argv restriction-flags)
         :cwd cwd}))))

(defn stop-reporter!
  "Remove the active reporter and its session-change hook."
  []
  (when-let [r @active]
    (when-let [dispose (:dispose r)] (dispose))
    (reset! active nil))
  nil)

(defn start-reporter!
  "Install the active reporter over WRITE! (one protocol sequence) and
   SESS-FN (the live session), and follow session swaps. The TUI also reports
   on the first persisted entry. Replaces an existing reporter."
  [{:keys [write! config restriction-flags sess-fn]}]
  (stop-reporter!)
  (let [r (reporter
           {:token (token)
            :write! write!
            :command-fn #(resume-command (sess-fn) config restriction-flags)})
        dispose (lifecycle/on-session-change! (fn [_] ((:report! r))))]
    (reset! active (assoc r :dispose dispose))
    r))

(defn- call! [k]
  (when-let [reporter @active]
    ((get reporter k))))

(defn report! [] (call! :report!))
(defn report-if-none! [] (call! :report-if-none!))
(defn report-again! [] (call! :report-again!))
(defn clear! [] (call! :clear!))
