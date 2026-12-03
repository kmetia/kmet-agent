(ns kmet.ui.tui.interactive.dialogs
  "Synchronous terminal dialogs shared by the local UI provider and the
   client-request event path.

   A local request (no client attached, or a client with no listener) answers
   from this namespace directly. A request routed through an attached client
   arrives as a `:ui-request` record; `answer-client!` mounts the same dialog
   and sends the matching `:respond` command, so the client's request call
   unblocks with the same answer shape."
  (:require [clojure.string :as str]
            [kmet.app.debug :as debug]
            [kmet.app.extensions.core :as extensions]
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
  "Arm the watcher that answers an open dialog with OPTS' `:abandon` answer
   once its `:signal` — the run's cancel flag — is set. Returns the timer id
   for the caller to cancel when the dialog closes first, nil when the dialog
   names no run."
  [{:keys [signal abandon]} answer!]
  (when (and signal abandon)
    (timers/every! 100 (fn [] (when @signal (answer! abandon))))))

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
          (when-let [conn (:client-conn cs)]
            (runtime/send! conn response))
          answer)
        (catch Throwable t
          (debug/log "extension UI dialog failed: " t)
          (when-let [conn (:client-conn cs)]
            (try
              (runtime/send! conn {:type :respond :id (:id request)
                                   :cancelled true :value nil})
              (catch Throwable t
                (debug/log "extension UI response failed: " t))))
          nil)))))
