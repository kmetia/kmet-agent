(ns kmet.app.protocol.test-support
  "A scripted in-process protocol peer for the skeleton's conformance tests:
   a fake model, a fake session runtime and a client that sees only EDN records.

   The server keeps each session's stream of stamped event records. The client
   consumes them; a missing sequence number becomes a `:stream-gap`, and an
   `attach` with the last cursor replays what the gap hid."
  (:require [kmet.app.protocol :as protocol]))

(defn replying
  "A fake model: every prompt answers with TEXT through the wire's message
   events and settles."
  [text]
  (fn [_command]
    [{:type :message-start
      :message {:role :assistant :content []}}
     {:type :message-update
      :delta {:type :text :content text}}
     {:type :message-end
      :message {:role :assistant
                :content [{:type :text :text text}]}}
     {:type :agent-settled :outcome :completed}]))

(defn echoing
  "A fake model that answers each prompt with its own text."
  []
  (fn [command]
    ((replying (:message command)) command)))

(defn server
  "A fake protocol server over MODEL: `:streams` maps a session id to its
   stamped event records, and `:seqs` is the protocol's counter."
  [model]
  {:model model
   :streams (atom {})
   :seqs (atom {})})

(defn- append!
  "Append RECORD to SESSION-ID's stream, stamped with its next sequence number."
  [server session-id record]
  (let [record (protocol/stamp record (:seqs server) session-id)]
    (swap! (:streams server) update session-id (fnil conj []) record)
    record))

(defn create-session!
  "Create a session and return its response. The response is connection-scoped:
   it names the new session but is not replayed."
  [server]
  (let [id (str (random-uuid))]
    (swap! (:streams server) assoc id [])
    [(protocol/with-session
       (protocol/success :create-session {:session-id id}) id)]))

(defn replay!
  "The session's stream records after SINCE, or a failure for an unknown
   session."
  [server {:keys [session since]}]
  (if-let [records (get @(:streams server) session)]
    (vec (filter #(> (:seq %) (or since 0)) records))
    [(protocol/failure :attach (str "Unknown session: " (pr-str session)))]))

(defn prompt!
  "Start a fake run: the prompt response, then the model's events. Only the
   events enter the session stream."
  [server session-id command]
  (let [response (protocol/with-session
                   (protocol/success :prompt {:disposition :started}) session-id)
        events (map #(append! server session-id %) ((:model server) command))]
    (into [response] events)))

(defn handle!
  "Serve one command against SERVER, returning the records it produced."
  [server command]
  (let [type (:type command)
        session-id (:session command)]
    (case type
      :create-session (create-session! server)
      :attach (replay! server command)
      :detach (if (contains? @(:streams server) session-id)
                [(protocol/with-session
                   (protocol/success :detach {:session session-id}) session-id)]
                [(protocol/failure :detach (str "Unknown session: "
                                                (pr-str session-id)))])
      :prompt (prompt! server session-id command)
      (protocol/failure type (str "The skeleton does not serve "
                                  (pr-str type))))))

(defn client
  "A protocol client over SERVER. It holds only EDN records and a cursor."
  [server]
  (atom {:server server
         :session nil
         :cursor 0
         :records []}))

(defn deliver!
  "Deliver one record to CLIENT. A sequence number past the cursor becomes a
   `:stream-gap` before the record; a replay at or before the cursor is already
   seen and is ignored."
  [client record]
  (let [{:keys [session cursor]} @client
        sid (:session record)
        n (:seq record)
        same-session? (= session sid)]
    (cond
      ;; a session move replaces the stream: the reset gap invalidates the
      ;; cursor, so the restarted stream's first seq is new, not a replay
      (and (= :stream-gap (:type record)) (:reset? record))
      (do (swap! client assoc
                 :session sid
                 :cursor 0
                 :records (conj (:records @client) record))
          @client)

      (and same-session? n (<= n cursor))
      nil

      :else
      (do
        (when (and same-session? n (> n (inc cursor)))
          (swap! client update :records conj
                 {:type :stream-gap
                  :session sid
                  :dropped (- n (inc cursor))}))
        (swap! client update :records conj record)
        (when (and same-session? n)
          (swap! client assoc :cursor n)))))
  @client)

(defn attach!
  "Attach CLIENT to SESSION from SINCE (the last cursor it saw) and deliver the
   replay. The client's record window restarts at the replay, as a reconnect
   reads the log rather than the connection's dead stream."
  [client session since]
  (swap! client assoc :session session :cursor (or since 0) :records [])
  (doseq [record (replay! (:server @client)
                          {:session session :since since})]
    (deliver! client record))
  @client)

(defn send!
  "Send COMMAND through CLIENT's server. The command carries the client's
   session when it names none; a create-session response binds the new one."
  [client command]
  (let [command (cond-> command
                  (and (:session @client) (nil? (:session command)))
                  (assoc :session (:session @client)))
        records (handle! (:server @client) command)
        created (some-> (first records) :data :session-id)]
    (doseq [record records]
      (deliver! client record))
    (when created
      (swap! client assoc :session created :cursor 0))
    @client))

(defn detach!
  [client]
  (send! client {:type :detach})
  (swap! client assoc :session nil)
  @client)

(defn assistant-text
  "The assistant text CLIENT has seen, concatenated from message-update
   deltas."
  [client]
  (->> (:records @client)
       (keep (fn [record]
               (when (and (= :message-update (:type record))
                          (= :text (get-in record [:delta :type])))
                 (get-in record [:delta :content]))))
       (apply str)))

(def command-samples
  "One representative payload per protocol command, so the EDN guard covers
   every command shape, not just the bare envelope."
  {:list-sessions {:dir "/tmp/sessions"}
   :create-session {:dir "/tmp/sessions" :cwd "/tmp/project"
                    :create-opts {:model "fake/model"
                                  :config {:theme :dark}}}
   :load-session {:path "/tmp/sessions/a.ednl"
                  :create-opts {:config {:theme :dark}}}
   :resolve-session {:path "a.ednl" :base-dir "/tmp/sessions"
                     :create-opts {:config {:theme :dark}}}
   :attach {:session "session-1" :since 4}
   :detach {}
   :prompt {:message "hello" :expand? true
            :images [{:data "AA" :mime-type "image/png"}]}
   :steer {:message "steer this"}
   :follow-up {:message "follow up"}
   :abort {}
   :continue {}
   :send {:message "next" :target :next-turn}
   :extension-command? {:message "/ext"}
   :execute-extension-command {:message "/ext run"}
   :session-start {:reason :resume}
   :session-shutdown {:reason :reload}
   :session-before-tree {:preparation {:target-id "e1"}}
   :user-bash {:command "ls" :cwd "/tmp/project"
               :exclude-from-context? false}
   :bash {:command "ls" :exclude-from-context? false}
   :abort-bash {}
   :get-state {}
   :get-live-state {}
   :get-system-prompt {}
   :get-system-prompt-options {}
   :ui {:record {:method :notify :message "hi" :notify-type :warning}}
   :get-entries {}
   :get-session {:since 2}
   :set-entry-label {:entry-id "e1" :label "checkpoint"}
   :get-active-tools {}
   :get-commands {:frontend :interactive}
   :get-loaded-resources {}
   :get-tools {}
   :get-resources {}
   :get-models {:ids ["test/m1"]}
   :save-setting {:path [:thinking] :value :high}
   :edit-preview {:path "a.clj" :cwd "/tmp/project"
                  :edits [{:old-text "a" :new-text "b"}]}
   :share-session {}
   :get-ui-state {}
   :set-resource {:kind :tool :name "read" :scope :global :value true}
   :set-active-tools {:names ["read" "bash"]}
   :add-context-message {:message {:role :user :content "note"}}
   :add-bash-result {:shell-command "ls" :result {:output "x" :exit-code 0}
                     :exclude-from-context true}
   :dialog {:request {:kind :confirm :title "Proceed?"}}
   :respond {:id "req-1" :data {:decision :allow :scope :workspace}}
   :rebuild-system-prompt {:cwd "/tmp/project"
                           :custom-prompt "be brief"
                           :append-prompt "cite"
                           :prompt-guidelines ["g"]
                           :context-files [{:path "AGENTS.md" :content "rules"}]}
   :plan-session-import {:path "/tmp/other.ednl"}
   :import-session {:path "/tmp/other.ednl"}
   :fork-from {:path "/tmp/sessions/a.ednl"}
   :folder-completions {:prefix "proj"}
   :set-model {:provider :test :model-id "m1"}
   :switch-model {:provider :test :model-id "m2" :thinking-level :high}
   :cycle-model {:direction 1}
   :set-thinking-level {:level :high}
   :cycle-thinking-level {}
   :set-config {:config {:theme :dark :model "fake/model"}}
   :set-scoped-models {:models ["test/m1" "test/m2"]}
   :set-run-options {:options {:max-retries 2 :loop-guard-enabled true}}
   :set-auto-compact {:enabled true}
   :set-steering-mode {:mode :all}
   :set-follow-up-mode {:mode :all}
   :set-block-images {:blocked? true}
   :set-http-idle-timeout {:ms 30000}
   :set-http-total-timeout {:ms 60000}
   :refresh-loop-stages {}
   :apply-run-tools {:entries [{:name "read" :description "Read a file"}]}
   :refresh-resources {:kinds [:tool :skill]}
   :branch-summary {:id "summary-1" :aborted? false
                    :entries [{:id "e1" :role :user :content "hi"}]
                    :custom-instructions "keep it short"
                    :replace-instructions? false}
   :abort-branch-summary {:request-id "summary-1"}
   :clear-queues {}
   :queue-compaction-message {:message "compact later" :mode :follow-up}
   :abort-compaction {}
   :clear-compaction-queue {}
   :set-session-name {:name "My session"}
   :rename-session {:path "/tmp/sessions/a.ednl" :name "renamed"}
   :delete-session {:path "/tmp/sessions/b.ednl"}
   :export-session {:format :html :path "/tmp/out.html"}
   :new-session {:create-opts {:config {:theme :dark}}}
   :fork {:entry-id "e1"}
   :clone {}
   :switch-session {:path "/tmp/sessions/a.ednl"}
   :branch-session {:old-leaf "e1" :target-leaf "e2"
                    :summary-result {:summary "summary"
                                     :usage {:input 1 :output 2}}
                    :label "checkpoint" :from-extension? false}
   :compact {:custom-instructions "keep" :keep-user-turns 2}
   :get-tree {}
   :read-session-header {:path "a.ednl"}
   :render-session-html {}
   :resume-command {:tty? true}
   :reload {}})
