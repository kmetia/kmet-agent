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

(defonce ^:private pending-client-dialogs
  ;; Open client-routed dialogs keyed by request id: {:cs :dismiss!}. The
  ;; listener thread mounts and returns; request-resolved records dismiss them.
  (atom {}))

(defn deny-pending!
  "Answer every dialog still waiting with nil, so a stopped mode never parks a
   caller forever. Returns nil."
  []
  (let [pending @pending-client-dialogs]
    (reset! pending-client-dialogs {})
    (doseq [[_ {:keys [dismiss!]}] pending]
      (try (dismiss!) (catch Throwable _ nil))))
  (doseq [p @pending-answers]
    (deliver p nil))
  nil)

(defn dismiss-all!
  "Dismiss every client-routed dialog open for CS without responding. Used when
   the transport closes or the session stream resets. Returns nil."
  [cs]
  (doseq [[id handle] @pending-client-dialogs]
    (when (identical? cs (:cs handle))
      (swap! pending-client-dialogs dissoc id)
      (try ((:dismiss! handle)) (catch Throwable _ nil))))
  nil)

(defn resolve-client-request!
  "Dismiss CS's dialog for RECORD's request id without sending a response: the
   request was answered elsewhere, timed out, was cancelled or detached."
  [cs record]
  (when-let [id (:id record)]
    (when-let [handle (get @pending-client-dialogs id)]
      (when (identical? cs (:cs handle))
        (swap! pending-client-dialogs dissoc id)
        (try ((:dismiss! handle)) (catch Throwable _ nil))
        true))))

(declare abandon-on-cancel!)

(defn mount-client-dialog!
  "Mount MAKE's dialog on CS for request ID without blocking. ANSWER! delivers
   the dialog value to ON-ANSWER (which sends the protocol response), while a
   dismissal closes the dialog without responding. Returns the handle."
  [cs id make {:keys [on-answer on-close] :as opts}]
  (let [dlg-atom (atom nil)
        result (promise)
        settled? (atom false)
        watcher (atom nil)
        cleanup! (fn []
                   (some-> @watcher timers/cancel!)
                   (try (dock/close-atom! cs dlg-atom) (catch Throwable _ nil))
                   (when on-close
                     (try (on-close) (catch Throwable _ nil)))
                   (swap! pending-client-dialogs dissoc id)
                   (swap! pending-answers disj result))
        finish! (fn [value send?]
                  (when (compare-and-set! settled? false true)
                    (cleanup!)
                    (deliver result value)
                    (when (and send? on-answer)
                      (try (on-answer value)
                           (catch Throwable t
                             (debug/log "extension UI response failed: " t))))))
        answer! (fn [value] (finish! value true))]
    (swap! pending-answers conj result)
    (swap! pending-client-dialogs assoc id
           {:cs cs
            :dismiss! (fn [] (finish! nil false))})
    (try
      (let [dlg (make answer!)]
        (reset! dlg-atom dlg)
        (dock/mount! cs dlg)
        (tui/tui-request-render (:tui cs))
        (when-not @settled?
          (reset! watcher (abandon-on-cancel! opts answer!))))
      (catch Throwable t
        (finish! nil false)
        (throw t)))
    {:result result}))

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
  "Request kinds the terminal can answer as a dialog. Kinds without a local
   surface (:form, :wait) stay with the hub's pending request until a client
   renderer handles them."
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

(defn- client-dialog-maker
  "The terminal dialog factory for REQUEST's kind, or nil when the kind has no
   terminal surface (the caller answers its default immediately)."
  [request]
  (case (:kind request)
    :confirm (fn [answer!]
               (widgets/make-selector-dialog (dialog-title request)
                                             ["Yes" "No"] answer!
                                             #(answer! nil)
                                             (th/get-current-theme)))
    :select (let [options (vec (:options request))
                  labels (mapv #(str (if (map? %) (:label %) %)) options)]
              (fn [answer!]
                (widgets/make-selector-dialog
                 (dialog-title request) labels
                 (fn [chosen] (answer! (selected-value options chosen)))
                 #(answer! nil) (th/get-current-theme))))
    :input (fn [answer!]
             (widgets/make-input-dialog
              (dialog-title request) answer! #(answer! nil)
              (th/get-current-theme)
              (or (:prefill request) (:value request))))
    nil))

(defn answer-client!
  "Mount a `:ui-request` dialog record on CS's terminal and return immediately —
   the client listener stays free for another client's answer, a timeout, a gap
   or an output record while the dialog is open. Answering later sends the
   `:respond` command; `resolve-client-request!` dismisses it. A non-dialog
   output record is ignored here (the client applies it). Returns nil."
  [cs request]
  (let [id (:id request)
        kind (:kind request)]
    (when (and id (contains? dialog-kinds kind)
               (not (get @pending-client-dialogs id)))
      (if-let [make (client-dialog-maker request)]
        (try
          (mount-client-dialog!
           cs id make
           {:on-answer (fn [answer]
                         (send-response!
                          cs
                          (if (= :confirm kind)
                            {:type :respond :id id
                             :answer {:value (= "Yes" answer)
                                      :cancelled (nil? answer)}}
                            {:type :respond :id id
                             :answer {:value answer
                                      :cancelled (nil? answer)}})))})
          nil
          (catch Throwable t
            (debug/log "extension UI dialog failed: " t)
            (send-response! cs {:type :respond :id id
                                :answer {:cancelled true :value nil}})
            nil))
        (do (send-response! cs {:type :respond :id id
                                :answer {:cancelled true :value nil}})
            nil)))
    nil))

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

(defn- approval-cancel-opts
  "OPTS with the request's cancel signal, or CS's client cancel predicate,
   and the abandon answer attached."
  [cs request opts]
  (let [signal (:signal request)
        cancelled? (when (nil? signal) (client-cancel-predicate cs))
        abandon (or (:abandon opts) permissions/cancelled-answer)]
    (cond
      signal (assoc opts :signal signal :abandon abandon)
      (and cancelled? (not (:cancelled? opts)))
      (assoc opts :cancelled? cancelled? :abandon abandon)
      :else opts)))

(defn- add-dialog-listener!
  "Install OPTS's `:listener` on CS's terminal while its dialog is open;
   returns whether one was installed."
  [cs opts]
  (let [listener (:listener opts)
        tui (:tui cs)
        listen? (and listener (:input-listeners tui))]
    (when listen? (tui/tui-add-input-listener tui listener))
    listen?))

(defn- remove-dialog-listener!
  [cs opts listen?]
  (when listen?
    (try (tui/tui-remove-input-listener (:tui cs) (:listener opts))
         (catch Throwable _ nil))))

(defn answer-approval!
  "Mount an approval `:request` record (`:method :ask`) on CS's terminal
   and return immediately; the listener stays free while the dialog is
   open. The first terminal answer sends its `:respond` verdict data;
   `resolve-client-request!` dismisses the dialog. Returns nil (also for a
   record that is not an approval question)."
  ([cs request] (answer-approval! cs request nil))
  ([cs request opts]
   (let [id (:id request)]
     (when (and id (= :ask (:method request))
                (not (get @pending-client-dialogs id)))
       (let [opts (approval-cancel-opts cs request (or opts {}))
             listen? (add-dialog-listener! cs opts)]
         (try
           (mount-client-dialog!
            cs id
            (fn [answer!]
              (widgets/make-selector-dialog
               (ask-title (:ctx (:engine cs)) request) ask-choices
               answer! #(answer! nil) (th/get-current-theme)))
            (assoc opts
                   :on-close (when listen?
                               #(remove-dialog-listener! cs opts true))
                   :on-answer (fn [answer]
                                (send-response!
                                 cs
                                 {:type :respond
                                  :id id
                                  :answer (approval-data (ask-answer answer))}))))
           nil
           (catch Throwable t
             (remove-dialog-listener! cs opts listen?)
             (debug/log "approval dialog failed: " t)
             (send-response! cs {:type :respond :id id
                                 :answer permissions/cancelled-answer})
             nil)))
       nil))))
