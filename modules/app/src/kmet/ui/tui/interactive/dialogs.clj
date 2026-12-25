(ns kmet.ui.tui.interactive.dialogs
  "Synchronous terminal dialogs shared by the local UI provider and the
   client-request event path.

   A local request (no client attached, or a client with no listener) answers
   from this namespace directly. A request routed through an attached client
   arrives as a `:ui-request` record or an approval `:request` record;
   `answer-client!` and `answer-approval!` mount the same dialog and send
   the matching `:respond` command, so the client's request call unblocks
   with the same answer shape."
  (:require [clojure.string :as str]
            [kmet.app.debug :as debug]
            [kmet.app.extensions.core :as extensions]
            [kmet.app.libs.text :as text]
            [kmet.app.permissions :as permissions]
            [kmet.app.tools.registry :as tool-registry]
            [kmet.app.tools.util :as tool-util]
            [kmet.srce.core :as srce]
            [kmet.tui.core :as tui]
            [kmet.tui.timers :as timers]
            [kmet.tui.theme :as th]
            [kmet.ui.client :as runtime]
            [kmet.ui.tui.dialogs :as widgets]
            [kmet.ui.tui.dock :as dock]))

(defonce ^:private pending-answers
  ;; Promises for dialogs currently on screen; mode teardown denies them all.
  (atom #{}))

(defn deny-pending!
  "Answer every dialog still waiting with nil, so a stopped mode never parks a
   caller forever. Returns nil."
  []
  (doseq [p @pending-answers]
    (deliver p nil))
  nil)

(defn- abandon-on-cancel!
  "Arm the watcher that answers an open dialog with OPTS' `:abandon` once its
   cancel signal — OPTS' `:signal` or its `:cancelled?` predicate — says the
   run is gone. Returns the timer id for the caller to cancel when the dialog
   closes first, nil when the dialog names no run."
  [{:keys [signal cancelled? abandon]} answer!]
  (let [cancelled? (or cancelled? (when signal (fn [] @signal)))]
    (when (and cancelled? abandon)
      (timers/every! 100 (fn [] (when (cancelled?) (answer! abandon)))))))

(defn- wait-for-dialog!
  "Mount MAKE's dialog on CS's dock and block until a callback answers.
   Returns nil when the mode tears down first."
  [cs make opts]
  (let [dlg-atom (atom nil)
        result (promise)
        close! (fn [] (dock/close-atom! cs dlg-atom))
        answer! (fn [value]
                  (close!)
                  (deliver result value))
        dlg (make answer!)
        watcher (atom nil)]
    (reset! dlg-atom dlg)
    (swap! pending-answers conj result)
    (try
      (dock/mount! cs dlg)
      (tui/tui-request-render (:tui cs))
      (reset! watcher (abandon-on-cancel! opts answer!))
      (deref result)
      (finally
        (some-> @watcher timers/cancel!)
        (swap! pending-answers disj result)))))

(defn choose!
  "Mount a selector over OPTIONS on CS's dock and return the chosen label,
   nil when it is cancelled or the mode tears down first. OPTS as in
   `wait-for-dialog!`."
  ([cs title options] (choose! cs title options nil))
  ([cs title options opts]
   (wait-for-dialog!
    cs (fn [answer!]
         (widgets/make-selector-dialog title options
                                       answer! #(answer! nil)
                                       (th/get-current-theme)))
    opts)))

(defn- type-in!
  "Mount a one-line input dialog on CS's dock and return the submitted text,
   nil when it is cancelled or the mode tears down first."
  [cs title prefill]
  (wait-for-dialog!
   cs (fn [answer!]
        (widgets/make-input-dialog title answer! #(answer! nil)
                                   (th/get-current-theme) prefill))
   nil))

(defn- selected-value
  "The value CHOSEN names among OPTIONS: a map option's `:value`, a plain
   option itself. nil when nothing was chosen."
  [options chosen]
  (when chosen
    (if (every? map? options)
      (:value (some #(when (= chosen (str (:label %))) %) options))
      chosen)))

(defn dialog-title
  "TITLE and MESSAGE as the selector's one title block."
  [request]
  (let [title (or (:title request) "Confirm")
        message (str (:message request))]
    (if (str/blank? message) title (str title "\n" message))))

(def ^:private dialog-kinds
  "Request kinds the terminal can answer as a dialog."
  #{:confirm :select :input :editor})

(defn- answer-dialog!
  "Mount REQUEST's terminal dialog and return its chosen value — a label for
   confirm/select, text for input — or nil for a kind with no terminal
   surface."
  [cs request]
  (case (:kind request)
    :confirm (choose! cs (dialog-title request) ["Yes" "No"])
    :select (let [options (vec (:options request))]
              (selected-value options
                              (choose! cs (dialog-title request)
                                       (mapv #(str (if (map? %) (:label %) %))
                                             options))))
    :input (type-in! cs (dialog-title request)
                     (or (:prefill request) (:value request)))
    nil))

(defn answer-local!
  "Answer REQUEST through the terminal, or return the ABI default for a kind
   with no terminal surface. Blocks on the dialog."
  [cs request]
  (if (dialog-kinds (:kind request))
    (let [answer (answer-dialog! cs request)]
      (if (= :confirm (:kind request)) (= "Yes" answer) answer))
    (extensions/ui-request-default (:kind request))))

(defn request!
  "Answer REQUEST for CS through the attached client's request/respond path;
   when no client listener answers, fall back to the terminal dialog. Other
   kinds take the ABI default."
  [cs request]
  (let [default (extensions/ui-request-default (:kind request))]
    (if (dialog-kinds (:kind request))
      (let [answer (runtime/request! (:engine cs) request)]
        (if (= answer runtime/no-client)
          (answer-local! cs request)
          answer))
      default)))

(defn- send-response!
  "Send RESPONSE through CS's attached client, if it has one."
  [cs response]
  (when-let [conn (:client-conn cs)]
    (try
      (runtime/send! conn response)
      (catch Throwable t
        (debug/log "UI response failed: " t))))
  nil)

(defn answer-client!
  "Answer a `:ui-request` dialog record through CS's terminal and send its
   `:respond` command. Non-dialog records (extension output) are ignored.
   Returns the answer."
  [cs request]
  (when (and (:id request) (dialog-kinds (:kind request)))
    (let [kind (:kind request)]
      (try
        (let [answer (answer-dialog! cs request)
              response (if (= kind :confirm)
                         {:type :respond :id (:id request)
                          :confirmed (= "Yes" answer)
                          :cancelled (nil? answer)}
                         {:type :respond :id (:id request)
                          :value answer
                          :cancelled (nil? answer)})]
          (send-response! cs response)
          answer)
        (catch Throwable t
          (debug/log "extension UI dialog failed: " t)
          (send-response! cs {:type :respond :id (:id request)
                              :cancelled true :value nil})
          nil)))))

(def ask-choices
  "What a permission `:ask` can be answered with at the terminal. The labels are
   the list order a human reads: the narrow answer first, then the two that are
   remembered (`kmet.app.permissions/remembering`), then no."
  ["Yes" "Always for this agent" "Always for this workspace" "No"])

(defn ask-answer
  "The approver answer CHOICE names: `:allow` for this call, `:allow` scoped to
   the agent or the workspace, or a deny — `:once` is what an unscoped `:allow`
   already means, so `Yes` carries no scope rather than a redundant one. A
   cancelled dialog (nil) is the No answer: it denies this one call, remembers
   nothing, and is not a verdict of its own. A ready answer map — the deny a
   cancelled run answers its question with — passes through."
  [choice]
  (if (map? choice)
    choice
    (case choice
      "Yes" :allow
      "Always for this agent" {:decision :allow :scope :agent}
      "Always for this workspace" {:decision :allow :scope :workspace}
      ;; "No", and a cancelled dialog (nil): deny this call, remember nothing
      {:decision :deny :reason "denied at the terminal"})))

(def ^:private ask-strings-preview-lines
  "Lines a permission question shows from a call's `strings` payload. The
   full call is in the transcript behind the dialog; the selector, its
   options and the policy reason must stay on screen."
  8)

(defn- ask-strings-preview
  "Plain-text preview of ARGS' `strings` argument for a permission question:
   a one-line summary of the entry names when there are several, `$ \"name\":`
   labels over a bounded head of the text, and the count of lines not shown.
   The full text is in the transcript call block. Nil when the call carries
   none."
  [args]
  (when-let [entries (tool-util/strings-entries args)]
    (let [summary (when (< 1 (count entries))
                    (text/title-line
                     (str "strings: "
                          (str/join ", " (map (comp pr-str :name) entries)))
                     100))
          lines (mapcat (fn [{:keys [name text]}]
                          (cons (str "$ " (pr-str name) ":")
                                (str/split-lines text)))
                        entries)
          budget (- ask-strings-preview-lines (if summary 1 0))
          [shown hidden] (split-at budget lines)]
      (str (when summary (str summary "\n"))
           (str/join "\n" (map #(or (text/title-line %) "") shown))
           (when (seq hidden)
             (str "\n... (+" (count hidden)
                  " lines not shown; see transcript)"))))))

(defn ask-title
  "The dialog title a permission `:ask` puts to the human: the tool's name, the
   call's one-line title when its definition has one (`$ <command>` for bash,
   the path for read/write/edit — `kmet.app.tools.util/title-body`, the same
   plain-text body the quiet transcript line falls back to), a bounded preview
   of the call's `strings` payload, then the policy's reason. Plain text: the
   dialog styles it. The call belongs in the question because the transcript
   block is behind the dialog and may be scrolled out of the visible window —
   a human approves what they can see; the full string text stays in the
   transcript call block behind it."
  [ctx request]
  ;; stringified: a broken policy reason must degrade this line, not throw it
  (let [reason (str (:reason request))
        call (or (:call request)
                 (when-let [tools (srce/get ctx :tools)]
                   (when-let [tool (tool-registry/get-tool tools (:tool-name request))]
                     (tool-util/title-body (:title tool) (:args request)))))
        strings (ask-strings-preview (:args request))]
    (str "Allow " (or (:tool-name request) "this tool") "?"
         (when call (str "\n" call))
         (when strings (str "\n" strings))
         (when-not (str/blank? reason) (str "\n" reason)))))

(defn ask-choice!
  "Mount the permission selector for REQUEST on CS and return the answer map.
   CTX supplies the tool table for the question title. OPTS pass the dialog's
   cancel options to `choose!` and may carry `:listener`, a terminal input
   listener installed while the dialog is open (the transcript's tool-display
   cycle)."
  [cs ctx request {:keys [listener] :as opts}]
  (let [tui (:tui cs)
        listen? (and listener (:input-listeners tui))]
    (when listen? (tui/tui-add-input-listener tui listener))
    (try
      (ask-answer (choose! cs (ask-title ctx request) ask-choices opts))
      (finally
        (when listen? (tui/tui-remove-input-listener tui listener))))))

(defn- approval-data
  "The verdict map an approval `:respond` carries for ANSWER: a map
   passes through, a bare `:allow` becomes its decision, and anything
   else is a deny."
  [answer]
  (cond
    (map? answer) answer
    (= :allow answer) {:decision :allow}
    (= :deny answer) {:decision :deny}
    :else {:decision :deny :reason "denied at the terminal"}))

(defn- client-cancel-predicate
  "A predicate polling the attached client's live cancel signal, or nil when CS
   has no client connection."
  [cs]
  (let [engine (:engine cs)]
    (when (:tui-client engine)
      (fn []
        (try (boolean (runtime/cancel-signal engine))
             (catch Throwable _ false))))))

(defn answer-approval!
  "Answer an approval `:request` record (`:method :ask`) through CS's terminal
   and send its `:respond` command carrying the verdict data. Returns the
   verdict map, or nil for a record that is not an approval question."
  ([cs request] (answer-approval! cs request nil))
  ([cs request opts]
   (when (and (:id request) (= :ask (:method request)))
     (let [opts (or opts {})
           signal (:signal request)
           cancelled? (when (nil? signal) (client-cancel-predicate cs))
           opts (cond
                  signal
                  (assoc opts :signal signal
                         :abandon (or (:abandon opts)
                                      permissions/cancelled-answer))

                  (and cancelled? (not (:cancelled? opts)))
                  (assoc opts :cancelled? cancelled?
                         :abandon (or (:abandon opts)
                                      permissions/cancelled-answer))

                  :else opts)
           verdict (try
                     (approval-data
                      (ask-choice! cs (:ctx (:engine cs)) request opts))
                     (catch Throwable t
                       (debug/log "approval dialog failed: " t)
                       permissions/cancelled-answer))]
       (send-response! cs {:type :respond
                           :id (:id request)
                           :data verdict})
       verdict))))
