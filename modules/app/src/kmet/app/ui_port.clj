(ns kmet.app.ui-port
  "Extension UI capabilities as protocol records.

   A front end's capability map keeps its local behavior; `record-port` wraps
   the output capabilities so each call also writes the EDN record a remote
   client renders. RPC uses it directly; the TUI wraps its local registry with
   it, so the same calls drive the terminal and the session stream."

  (:require [kmet.app.protocol :as protocol]))

(def output-capabilities
  "The optional UI capabilities `record-port` emits protocol records for. A
   provider wrapping a port advertises these; UI records never carry the
   local-only component/theme/working-indicator capabilities."
  #{:notify :set-status :set-widget :set-title :chat-info
    :set-editor-text :paste-to-editor})

(defn- write-ui-record!
  "WRITE RECORD as an extension UI record, with a fresh id."
  [write record]
  (write (protocol/ui-request record)))

(defn- record!
  "Call BASE's CAPABILITY with ARGS when it has one, then write the record."
  [base write capability record args]
  (when-let [f (get base capability)]
    (apply f args))
  (write-ui-record! write record))

(defn record-port
  "BASE with the wire-capable output capabilities replaced by functions that
   perform the local call and then write the protocol record through WRITE (a
   fn of record). Widget content cannot cross the wire, so only nil or string
   lines are recorded."
  [base write]
  (assoc base
         :notify (fn [message type & opts]
                   (when-let [f (get base :notify)]
                     (apply f message type opts))
                   (write-ui-record!
                    write
                    (cond-> {:method :notify :message message}
                      type (assoc :notify-type type))))
         :set-status (fn [key text]
                       (record! base write :set-status
                                {:method :set-status
                                 :status-key key
                                 :status-text text}
                                [key text]))
         :set-widget (fn [key content {:keys [placement]}]
                       (when-let [f (get base :set-widget)]
                         (f key content {:placement placement}))
                       (when (or (nil? content)
                                 (and (sequential? content)
                                      (every? string? content)))
                         (write-ui-record!
                          write
                          (cond-> {:method :set-widget
                                   :widget-key key
                                   :widget-lines content}
                            placement (assoc :widget-placement placement)))))
         :set-title (fn [title]
                      (record! base write :set-title
                               {:method :set-title :title title}
                               [title]))
         :chat-info (fn [label content]
                      (record! base write :chat-info
                               (cond-> {:method :chat-info :content content}
                                 label (assoc :label label))
                               [label content]))
         :set-editor-text (fn [text]
                            (record! base write :set-editor-text
                                     {:method :set-editor-text :text text}
                                     [text]))
         :restore-editor-text (fn [text]
                                (write-ui-record!
                                 write
                                 {:method :restore-editor-text :text text}))
         :paste-to-editor (fn [text]
                            (record! base write :paste-to-editor
                                     {:method :paste-to-editor :text text}
                                     [text]))))

(defn- port-call
  "Call PORT's CAPABILITY with ARGS when the provider exposes it; absent
   capabilities are inert, as the shared command-UI contract expects."
  [port capability & args]
  (when-let [f (get port capability)]
    (apply f args)))

(defn command-ui
  "The shared command-UI value over a provider PORT: `:message`/`:info`
   become `:chat-info`, `:warning` becomes a warning `:notify`, `:status`
   becomes the `status` status row, and `:notify` stays a notification. The
   terminal title is not a wire capability (like RPC): a renamed session
   updates it through `:session-info-changed`."
  [port]
  {:message (fn [text] (port-call port :chat-info nil text))
   :info (fn [label content] (port-call port :chat-info label content))
   :warning (fn [text] (port-call port :notify text :warning))
   :status (fn [text] (port-call port :set-status "status" text))
   :notify (fn [text] (port-call port :notify text))
   :set-editor-text (fn [text] (port-call port :set-editor-text text))
   :restore-editor-text (fn [text] (port-call port :restore-editor-text text))})
