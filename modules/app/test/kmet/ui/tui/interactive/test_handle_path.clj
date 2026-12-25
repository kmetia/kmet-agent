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
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]]
            [kmet.app.extensions.core :as extensions]
            [kmet.app.session.runtime :as runtime]
            [kmet.tui.components.editor :as editor]
            [kmet.ui.tui.interactive.session-admin :as session-admin]
            [kmet.app.config :as cfg]
            [kmet.app.events :as events]
            [kmet.app.session.core :as session]
            [kmet.test-tmp :as test-tmp]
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

(deftest new-session-folder-argument
  (testing "/new <folder> starts the session in that folder, and bare /new
            returns to the client folder rather than the previous session's"
    (let [{:keys [handle]} (hs/create-handle! (hs/current))
          cs (hs/core-state handle)
          folder (str (fs/normalize (fs/absolutize
                                     (test-tmp/temp-dir! "test-new-folder-"))))
          client-folder (str (fs/normalize (fs/absolutize (fs/cwd))))
          sessions-dir (cfg/get-session-dir (runtime/config handle))]
      (try
        (session-admin/handle-new-session cs folder)
        (let [sess (runtime/session handle)]
          (is (= folder (get-in sess [:header :cwd]))
              "the explicit folder is the new session's cwd")
          (is (= folder (runtime/cwd handle))
              "the runtime follows the new session's folder")
          (is (= (str (fs/canonicalize
                       (session/session-dir-for-cwd sessions-dir folder)))
                 (str (fs/canonicalize (fs/parent (:file sess)))))
              "the file lands in the folder's sessions directory"))
        (session-admin/handle-new-session cs)
        (let [sess (runtime/session handle)]
          (is (= client-folder (get-in sess [:header :cwd]))
              "bare /new defaults to the client folder")
          (is (= client-folder (runtime/cwd handle))))
        (finally (tu/clear-listeners! (hs/events-ctx handle)))))))

(deftest new-session-invalid-folder-warns
  (testing "a missing or non-directory folder warns and creates no session"
    (let [{:keys [handle]} (hs/create-handle! (hs/current))
          cs (hs/core-state handle)
          old-session (runtime/session handle)
          dir (test-tmp/temp-dir! "test-new-invalid-")
          missing (str (fs/path dir "absent"))
          file (str (fs/create-file (fs/path dir "file.txt")))]
      (try
        (doseq [bad [missing file]]
          (session-admin/handle-new-session cs bad)
          (is (= old-session (runtime/session handle))
              "the active session is unchanged")
          (is (some #(and (= :warning (:role %))
                          (str/includes? (:content %) (fs/file-name bad)))
                    @(:messages-atom (:chat-history cs)))
              "the warning names the rejected folder"))
        (finally (tu/clear-listeners! (hs/events-ctx handle)))))))
