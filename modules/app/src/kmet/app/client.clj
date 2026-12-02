(ns kmet.app.client
  "The in-process protocol client: EDN commands in, EDN records out, over the
   session registry.

   A client is a connection-scoped value. It owns no engine object: commands
   are maps with `:type`, responses are `kmet.app.protocol` maps, and events
   arrive as the registry's stamped session records. The same shapes are what
   the socket transport will carry.

   The client starts detached. `create-session` or `attach` binds it to one
   session; `detach` drops the subscription without touching the agent. The
   session registry owns lazy agents, replay and approvals; this namespace only
   translates the protocol."
  (:require [kmet.app.protocol :as protocol]
            [kmet.srce.core :as srce]))

(defn- deliver!
  "Append RECORD to CLIENT's received records and notify its listeners."
  [client record]
  (swap! client update :records conj record)
  (doseq [[_ listener] (:listeners @client)]
    (try (listener record) (catch Throwable _ nil)))
  record)

(defn- subscriber
  "The registry subscriber for CLIENT. During attach, records go to BUFFER so a
   truncation gap can precede the replay; after that they go straight to the
   client."
  [client buffer replaying?]
  {:id (:id @client)
   :send! (fn [record]
            (if @replaying?
              (swap! buffer conj record)
              (deliver! client record)))})

(defn- respond!
  "DELIVER as the response to COMMAND, carrying the command's id and session."
  [client command response]
  (deliver! client
            (protocol/correlated
             (protocol/with-session response
               (or (:session command) (:session @client)))
             (:id command))))

(defn- fail!
  [client command message]
  (respond! client command (protocol/failure (:type command) message)))

(defn- session-summary
  [attached]
  {:session-id (get-in attached [:session :id])
   :session-file (get-in attached [:session :file])
   :leaf-id (get-in attached [:session :leaf-id])
   :seq (:seq attached)
   :replayed (:replayed attached)
   :truncated? (:truncated? attached)})

(defn- attach-client!
  "Subscribe CLIENT to SESSION from SINCE. Replay is buffered so a truncation
   gap is delivered before the records it hides, not after them."
  [client session since]
  (let [buffer (atom [])
        replaying? (atom true)
        attached ((:attach! (:registry @client))
                  session (subscriber client buffer replaying?) {:since since})]
    (swap! client assoc :session (:id (:session attached)))
    (when (:truncated? attached)
      (let [dropped (max 0 (- (:first-seq attached) (inc (or since 0))))]
        (deliver! client (protocol/with-session
                           {:type :stream-gap :dropped dropped}
                           (:id (:session attached))))))
    (doseq [record @buffer] (deliver! client record))
    (reset! replaying? false)
    attached))

(defn- client
  [registry]
  (let [client (atom {:id (str "client-" (random-uuid))
                      :registry registry
                      :session nil
                      :records []
                      :listeners {}})]
    {:id (:id @client)
     :send! (fn [command]
              (try
                (let [type (:type command)
                      session (or (:session command) (:session @client))
                      on-session (fn [f]
                                   (if session
                                     (f session)
                                     (fail! client command
                                            (str (name type)
                                                 " requires an attached session"))))]
                  (case type
                    :list-sessions
                    (respond! client command
                              (protocol/success :list-sessions
                                                {:sessions ((:list registry) (:dir command))}))

                    :create-session
                    (let [created ((:create! registry)
                                   {:dir (:dir command)
                                    :cwd (:cwd command)
                                    :create-opts (:create-opts command)})
                          attached (attach-client! client (:id created) 0)]
                      (respond! client command
                                (protocol/success :create-session
                                                  (select-keys (session-summary attached)
                                                               [:session-id :session-file
                                                                :leaf-id]))))

                    :attach
                    (if-let [id (:session command)]
                      (respond! client command
                                (protocol/success :attach
                                                  (session-summary
                                                   (attach-client! client id (:since command)))))
                      (fail! client command "attach requires :session"))

                    :detach
                    (on-session (fn [id]
                                  ((:detach! registry) id (:id @client))
                                  (swap! client assoc :session nil)
                                  (respond! client command
                                            (protocol/success :detach nil))))

                    :prompt
                    (on-session (fn [id]
                                  (let [result (case (:streaming-behavior command)
                                                 :steer ((:steer! registry) id (:message command))
                                                 :follow-up ((:follow-up! registry)
                                                             id (:message command))
                                                 ((:submit! registry) id (:message command)
                                                                      {:images (:images command)}))]
                                    (respond! client command
                                              (protocol/success :prompt
                                                                {:disposition result})))))

                    :steer
                    (on-session (fn [id]
                                  (respond! client command
                                            (protocol/success
                                             :steer
                                             {:disposition ((:steer! registry) id (:message command))}))))

                    :follow-up
                    (on-session (fn [id]
                                  (respond! client command
                                            (protocol/success
                                             :follow-up
                                             {:disposition ((:follow-up! registry)
                                                            id (:message command))}))))

                    :abort
                    (on-session (fn [id]
                                  (let [idle? (not= :running (:status ((:state registry) id)))]
                                    ((:cancel! registry) id {:kind :user})
                                    (respond! client command
                                              (protocol/success :abort {:idle idle?})))))

                    :get-state
                    (on-session (fn [id]
                                  (respond! client command
                                            (protocol/success :get-state
                                                              ((:state registry) id)))))

                    :get-entries
                    (on-session (fn [id]
                                  (respond! client command
                                            (protocol/success
                                             :get-entries
                                             {:entries ((:entries registry) id)}))))

                    (fail! client command
                           (str "Unknown command: " (pr-str type)))))
                (catch Throwable t
                  (fail! client command (or (ex-message t) (str t))))))
     :records (fn [] (:records @client))
     :session (fn [] (:session @client))
     :subscribe! (fn [id listener] (swap! client assoc-in [:listeners id] listener))
     :close! (fn [] (when-let [session (:session @client)]
                      ((:detach! (:registry @client)) session (:id @client))))}))

(defn service
  "The `:client` value: `:connect!` returns a fresh in-process client."
  [registry]
  (when-not (fn? (:attach! registry))
    (throw (ex-info "a client needs the :sessionRegistry service"
                    {:type :kmet.app/incomplete-service :missing :sessionRegistry})))
  {:connect! (fn [] (client registry))})

(defn- serve
  "The `:client` row: the in-process transport over the session registry."
  [ctx _config]
  (srce/provide! ctx :client (service (srce/get ctx :sessionRegistry))
                 {:in (:parent ctx)}))

(srce/defplugin plugin
  {:name :client
   :inject [:sessionRegistry]
   :provide #{:client}
   :apply serve})
