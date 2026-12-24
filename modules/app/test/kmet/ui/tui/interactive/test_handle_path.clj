(ns kmet.ui.tui.interactive.test-handle-path
  "The interactive mode's own code paths over the composition's handle — the
   re-host landing 8 finished, proven where the TUI runs it rather than against
   a stand-in engine.

   `/new` is the case that shows the seam: the handle's `:new-session!` moves
   the agent in place and installs nothing, so the mode's own
   `install-live-session!` is what points the process-wide extension slot at
   the session an out-of-run handler must see. A test that stood up a
   stand-in `Engine` would pass even if the handle's op were missing, so this
   one creates through `:agents` and reads the registry afterwards: one agent,
   one new session."
  (:require [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]]
            [kmet.app.extensions.core :as extensions]
            [kmet.app.session.runtime :as runtime]
            [kmet.tui.components.editor :as editor]
            [kmet.ui.tui.interactive.session-admin :as session-admin]
            [kmet.app.events :as events]
            [kmet.test-utils :as tu]
            [kmet.ui.tui.interactive.test-handle-support :as hs]))

(t/use-fixtures :each hs/with-boot)

(deftest new-session-moves-the-handles-session-not-an-agent
  (testing "the TUI's /new over a real handle: the agent stays, the session
            moves, the registry still lists one agent, and the front end's
            install is what an out-of-run extension handler sees"
    (let [{:keys [ctx agents handle]} (hs/create-handle! (hs/current))
          old-session (runtime/session handle)
          _ (tu/clear-listeners! (hs/events-ctx handle))
          shutdown-events (atom [])
          _ (events/on! (hs/events-ctx handle)
                        :session-shutdown
                        (fn [ev] (swap! shutdown-events conj ev)))
          cs (hs/core-state handle)]
      (try
        (session-admin/handle-new-session cs)
        (let [new-session (runtime/session handle)]
          (is (not= (:id old-session) (:id new-session))
              "a fresh session is created")
          (is (= (:id new-session) (:id (extensions/get-session)))
              "the process slot names the session the user just switched to: an
               extension command runs outside a run and has no other answer")
          (is (= [(:id handle)] (mapv :id ((:list agents) ctx)))
              "the registry still lists the agent it listed, not a second one")
          (is (= [{:type :session-shutdown :reason :new
                   :target-session-file (:file old-session)}]
                 @shutdown-events)
              "extensions are told the runtime is torn down before the swap")
          (is (str/blank? (editor/editor-get-text (:editor cs)))
              "the editor is cleared"))
        (finally (tu/clear-listeners! (hs/events-ctx handle)))))))

(deftest new-session-goes-through-the-client-when-attached
  (testing "/new sends the client command and does not call the handle's local
            session op; the client's moved session id replaces the TUI's"
    (let [{:keys [handle]} (hs/create-handle! (hs/current))
          old-id (:id (runtime/session handle))
          commands (atom [])
          conn {:send! (fn [command]
                         (swap! commands conj command)
                         (if (= :get-session (:type command))
                           {:type :response :command :get-session
                            :success true
                            :data {:session {:id "client-new"
                                             :file "client-new.ednl"
                                             :cwd "/tmp"}
                                   :header {}
                                   :entries []
                                   :leaf-id nil
                                   :count 0}}
                           {:type :response :command (:type command)
                            :success true
                            :data {:value {:session {:id "client-new"}
                                           :was-running false}}}))}
          engine (assoc handle
                        :tui-client conn
                        :tui-state (atom {:config {}})
                        :tui-session (atom nil))
          cs (assoc (hs/core-state engine) :session-id (atom old-id))]
      (try
        (session-admin/handle-new-session cs)
        (is (some #(= :new-session (:type %)) @commands)
            "the move goes through the client")
        (is (not-any? #(= :new-session! (:type %)) @commands))
        (is (= "client-new" @(:session-id cs)))
        (is (= old-id (:id (runtime/session handle)))
            "the local handle did not create a second session")
        (is (some #(= "Started a new session." (:content %))
                  @(:messages-atom (:chat-history cs))))
        (finally (tu/clear-listeners! (hs/events-ctx handle)))))))
