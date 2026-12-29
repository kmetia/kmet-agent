(ns kmet.ui.tui.interactive.test-layout
  "Rendering plumbing: the dock generation gate and widget-area reactivity, and the
   editor's submit ordering (submitValue clears before onSubmit)."
  (:require [babashka.fs :as fs]
            [clojure.test :as t :refer [deftest testing]]
            [clojure.string :as str]
            [kmet.test-utils :as tu :refer [strip-ansi]]
            [kmet.tui.components.editor :as editor]
            [kmet.tui.hikap :as hikap]
            [kmet.hikap.component :as component]
            [kmet.tui.protocols :as protocols]
            [kmet.tui.core :as tui]
            [kmet.ui.tui.interactive.auth :as ia]
            [kmet.ui.tui.interactive.dialogs :as interactive-dialogs]
            [kmet.ui.tui.interactive.layout :as layout]
            [kmet.ui.tui.interactive.turn :as turn]
            [kmet.ui.tui.interactive.session-admin :as session-admin]
            [kmet.ui.tui.interactive.ui-registry :as ui-registry]
            [kmet.app.commands :as commands]
            [kmet.app.extensions.core :as extensions]
            [kmet.ui.tui.status-indicator :as status-indicator]
            [kmet.ui.tui.chat-history :as chat-history]
            [kmet.ui.tui.tool-execution :as te]
            [kmet.ui.tui.dock :as dock]
            [kmet.ai.auth :as auth]
            [kmet.ui.tui.footer-data-provider :as fdp]
            [kmet.app.config :as cfg]
            [kmet.srce.core :as srce]
            [kmet.ui.tui.interactive.test-handle-support :as hs]
            [kmet.ui.tui.interactive.test-support :as support]))

;; The interactive builtins register the app's whole slash registry; clear it
;; so a later namespace never sees the tree filled by this one.
(t/use-fixtures :each hs/with-boot tu/with-clean-app-registries)

;; ─── DSL stage 4 review: dock generation gate + widget-area reactivity ────

(deftest test-dock-membership-handles
  (testing "a release removes only its own component, wherever it sits, so a
            replaced selector's close cannot yank the newer one out of the
            dock (membership replaced pi's activeSelectorToken); release is
            idempotent and restores the CURRENT active editor"
    (with-redefs [tui/tui-set-focus (fn [_ _] nil)
                  tui/tui-request-render (fn [_] nil)]
      (let [ed (editor/make-editor)
            cs (assoc (hs/core-state (hs/new-handle)
                                     {:tui {}
                                      :current-editor-atom (atom ed)})
                      :dock-stack (atom []))
            panel-a (status-indicator/make-status-indicator)
            panel-b (editor/make-editor)]
        ;; A mounts, then B replaces it
        (dock/mount! cs panel-a)
        (dock/mount! cs panel-b)
        (t/is (= panel-b (dock/top-component @(:dock-stack cs))) "B recorded")
        (dock/release! cs panel-a)
        (t/is (= panel-b (dock/top-component @(:dock-stack cs)))
              "the absent component's release is inert")
        ;; B's release reveals the editor; a second call is harmless
        (dock/release! cs panel-b)
        (t/is (nil? (dock/top-component @(:dock-stack cs))) "editor restored")
        (dock/release! cs panel-b)
        (t/is (nil? (dock/top-component @(:dock-stack cs)))
              "double release stays nil")))))

(deftest the-layout-hands-the-transcript-the-tool-registry
  (testing "the chat history the layout builds resolves a tool's own renderers
            through the app registry — the UI layer takes the lookup from its
            caller — and tool components resolve paths against the session's
            cwd, not the process's"
    (let [cwd (atom "/project/session")
          ch (layout/make-app-chat-history {:tool-display-mode :quiet} cwd
                                           (tu/tool-fn))
          _ (chat-history/chat-history-add-message!
             ch {:role :tool :tool-name "read" :arguments {:path "a.txt"}
                 :content "" :is-error false})
          comps (filter #(= :tool (:kind %)) (map :component @(:messages-atom ch)))
          rendered (mapv strip-ansi (mapcat #(protocols/render % 60) comps))
          ctx (var te/tool-execution-context)]
      (t/is (seq comps) "the tool message became a component")
      (t/is (some #(re-find #"read a\.txt" %) rendered)
            "the tool definition's :title rendered — the registry lookup
             reached the component")
      (t/is (= "/project/session" (:cwd (ctx (first comps) nil true)))
            "tool components resolve paths against the session's cwd"))))

(deftest test-oauth-login-dialog-covers-and-releases
  (testing "kmetia/kmet-agent#5: the :select round trip COVERS the login
            dialog with the method selector (dock/cover!) instead of
            re-mounting it, so no mount handle can go stale; closing the
            selector reveals the dialog, and the flow's release + dispose
            leaves the dock empty with the editor holding input"
    (support/install-app-keybindings!)
    (let [ui (tui/create-tui nil)
          ed (editor/make-editor)
          cs (assoc (hs/core-state (hs/new-handle)
                                   {:tui ui
                                    :current-editor-atom (atom ed)
                                    :chat-history (chat-history/make-chat-history)})
                    :dock-stack (atom []))
          covers (atom 0)
          selector-p (promise)
          released-p (promise)
          _ (tui/tui-add-child ui ed)
          _ (tui/tui-set-focus-home!
             ui #(or (dock/top-focus-target (deref (:dock-stack cs)))
                     (deref (:current-editor-atom cs))))
          ;; 1 = the dialog, 2 = the method selector covering it; the
          ;; cover leaves the dialog below (depth 2), the flow's final
          ;; release empties the stack and the guard hands focus back to
          ;; the editor — waiting on the FOCUS atom (not the stack) lands
          ;; after the guard has run
          _ (add-watch (:dock-stack cs) ::issue-5-covers
                       (fn [_ _ _ new]
                         (when (= 2 (swap! covers inc))
                           (deliver selector-p {:selector (dock/top-component new)
                                                :depth (count new)}))))
          _ (add-watch (:focused-component ui) ::issue-5-released
                       (fn [_ _ _ new]
                         (when (and (identical? ed new)
                                    (empty? @(:dock-stack cs)))
                           (deliver released-p :released))))
          provider {:id :test-provider
                    :name "Test Provider"
                    :oauth {:login (fn [interaction]
                                     (let [method ((:prompt interaction)
                                                   {:type :select
                                                    :message "Select login method:"
                                                    :options [{:id "browser"
                                                               :label "Browser login"}
                                                              {:id "device"
                                                               :label "Device code login"}]})]
                                       (when-not (= "browser" method)
                                         (throw (ex-info "unexpected method"
                                                         {:method method})))
                                       {:type :oauth :access "a" :refresh "r"}))}}]
      (with-redefs [auth/set-oauth-credential! (fn [_ _] nil)]
        ((var ia/oauth-login!) cs provider)
        (let [covered (deref selector-p 5000 :timeout)]
          (t/is (not= :timeout covered) "the method selector mounted")
          (t/is (= 2 (:depth covered))
                "the selector COVERS the dialog — it stayed below instead of
                 being replaced/re-mounted (pi showAuthSelect)")
          (protocols/handle-input (:selector covered) "\r"))
        (t/is (= :released (deref released-p 5000 :timeout))
              "the flow released the dock")
        (t/is (empty? @(:dock-stack cs)) "no dialog left on screen")
        (t/is (identical? ed (tui/tui-focused-component ui))
              "the editor holds input again")))))

(defn- strip-ansi-lines [lines]
  (mapv strip-ansi lines))

(deftest test-widget-area-tracked-reactivity
  (testing "the widget strips re-derive from pure map swaps: registered
            widgets appear, removals disappear, the below strip renders
            nothing while empty, dispose unwinds cleanly"
    (let [above (atom {})
          below (atom {})
          mk (fn [label] ((var ui-registry/make-extension-widget-component) nil
                                                                            [:text {:padding-x 1 :padding-y 0} label]))
          above-root (hikap/root ((var ui-registry/make-widget-area-above) above))
          below-root (hikap/root ((var ui-registry/make-widget-area-below) below))]
      (try
        (swap! above assoc :w1 (mk "widget one"))
        (let [lines (strip-ansi-lines (protocols/render above-root 40))]
          (t/is (some #(re-find #"widget one" %) lines) "widget rendered"))
        ;; a pure map swap re-derives on next render (tracked read)
        (swap! above assoc :w2 (mk "widget two"))
        (let [lines (strip-ansi-lines (protocols/render above-root 40))]
          (t/is (some #(re-find #"widget two" %) lines) "second widget shown")
          (t/is (some #(re-find #"widget one" %) lines) "first still shown"))
        ;; below strip renders nothing while empty, widgets once added
        (t/is (empty? (protocols/render below-root 40)) "empty below strip")
        (reset! below {:wb (mk "below widget")})
        (let [lines (strip-ansi-lines (protocols/render below-root 40))]
          (t/is (some #(re-find #"below widget" %) lines) "below widget shown"))
        ;; removal disappears on next render
        (swap! above dissoc :w1)
        (let [lines (strip-ansi-lines (protocols/render above-root 40))]
          (t/is (not-any? #(re-find #"widget one" %) lines) "removed widget gone"))
        (finally
          (protocols/dispose above-root)
          (protocols/dispose below-root))))))

(deftest test-widget-tree-content-and-dispose
  (testing "hiccup tree content compiles to a renderable wrapper whose
            :dispose unwinds owned cleanups (the set-widget replace/remove
            hook's contract)"
    (let [cleanups (atom 0)
          cleanup-fn (fn [_props]
                       (component/with-let [_ (swap! cleanups inc)]
                         [:text {:padding-x 0 :padding-y 0} "owned"]
                         (finally (swap! cleanups dec))))
          w ((var ui-registry/make-extension-widget-component)
             nil [:container {}
                  [:text {:padding-x 1 :padding-y 0} "tree widget"]
                  [cleanup-fn {}]])]
      ;; vector content compiles to a real stamped component — spliceable
      (t/is (satisfies? protocols/IComponent w))
      (let [lines (strip-ansi-lines (protocols/render w 40))]
        (t/is (some #(re-find #"tree widget" %) lines)))
      (t/is (= 1 @cleanups) "render initialized the owned subtree")
      (protocols/dispose w)
      (t/is (= 0 @cleanups) "component dispose unwound the owned subtree"))))

(deftest test-custom-component-tree-content
  (testing "normalize-custom-component accepts a hiccup element tree for
            ui-custom dialogs — compiles to a renderable IComponent whose
            dispose unwinds owned cleanups"
    (let [cleanups (atom 0)
          cleanup-fn (fn [_props]
                       (component/with-let [_ (swap! cleanups inc)]
                         [:text {:padding-x 0 :padding-y 0} "dialog body"]
                         (finally (swap! cleanups dec))))
          comp (var-get #'ui-registry/normalize-custom-component)
          c (comp [:container {}
                   [:text {:padding-x 1 :padding-y 0} "MCP OAuth"]
                   [cleanup-fn {}]])]
      ;; NOTE: satisfies? is unreliable for reify under SCI — assert via
      ;; protocol dispatch (render/dispose), which is what the host uses
      (let [lines (strip-ansi-lines (protocols/render c 40))]
        (t/is (some #(re-find #"MCP OAuth" %) lines))
        (t/is (some #(re-find #"dialog body" %) lines)))
      (t/is (= 1 @cleanups))
      ;; the host's close/replace/shutdown sites all funnel through
      ;; dispose-dialog-component! — prove THAT path unwinds tree dialogs
      ((var-get #'ui-registry/dispose-dialog-component!) c)
      (t/is (= 0 @cleanups) "dispose unwinds on dialog close"))))

(deftest test-dispose-dialog-component-shapes
  (testing "dispose-dialog-component! (kmet.ui.tui.custom-dialog-adapter/
            dispose-component!) handles every component shape: duck-typed
            maps via their :dispose key, records via the protocol, nil
            no-op — and a throwing foreign dispose never propagates"
    (let [dispose! (var-get #'ui-registry/dispose-dialog-component!)
          called (atom 0)]
      (dispose! {:render (fn [_] ["duck"]) :dispose (fn [] (swap! called inc))})
      (t/is (= 1 @called) "duck-typed :dispose invoked")
      (dispose! {:render (fn [_] ["duck"]) :dispose (fn [] (throw (ex-info "boom" {})))})
      (t/is true "a throwing foreign dispose is swallowed")
      (dispose! {:render (fn [_] ["no dispose key"])})
      (t/is true "a map without :dispose does not propagate the dispatch error")
      (dispose! nil)
      (t/is true "nil is a no-op")
      (let [c (hikap/compile-tree [:container {} [:text {:padding-x 0 :padding-y 0} "x"]])]
        (dispose! c)
        (t/is true "records dispatch through the protocol")))))

(deftest test-widget-string-vector-no-longer-lines
  (testing "breaking change: string vectors are NOT line lists anymore —
            they fail tree compilation loudly instead of silently rendering
            text lines"
    (t/is (thrown? Exception
                   ((var ui-registry/make-extension-widget-component) nil ["just" "lines"])))))

;; ─── Editor submit ordering (pi: submitValue clears before onSubmit) ───────

(deftest test-submit-clears-editor-before-command-dispatch
  (testing "a submitted command finds the editor already empty (pi: the
            editor clears in submitValue before onSubmit runs): a ui-custom
            dialog the command mounts saves that empty draft, so closing
            the /tools dialog cannot put the submitted '/tools' line back
            into the editor — while a dialog opened outside a submit still
            restores the draft it covered"
    (commands/clear-commands!)
    (let [ui (tui/create-tui nil)
          ed (editor/make-editor)
          ch (chat-history/make-chat-history)
          fdp-instance (fdp/make-footer-data-provider)
          cs (assoc (hs/core-state (hs/new-handle)
                                   {:tui ui
                                    :current-editor-atom (atom ed)
                                    :editor ed
                                    :chat-history ch
                                    :footer-provider fdp-instance
                                    :status-indicator (status-indicator/make-status-indicator)
                                    :config cfg/default-config
                                    :turn-running? false})
                    :dock-stack (atom []))
          seen (atom ::unset)
          close-ref (atom nil)
          submit ((var layout/make-editor-submit-handler) cs)
          factory (fn [_tui _th _kb close]
                    (reset! close-ref close)
                    {:render (fn [_width] [""])})
          registry ((var ui-registry/build-extension-ui-registry)
                    {:tui ui :cs cs}
                    {:ftr {:extension-statuses-atom (atom {})}
                     :ed ed
                     :ch ch
                     :fdp fdp-instance
                     :widgets-above-atom (atom {})
                     :widgets-below-atom (atom {})}
                    nil)]
      (binding [extensions/*agent-context*
                {:front-end {:mode :interactive :has-ui true :ui registry}}]
        (try
          (commands/register-command!
           {:name "tools"
            :description "test"
            :extension-handler (fn [_ctx _args]
                                 (reset! seen (extensions/ui-get-editor-text))
                                 (extensions/ui-custom factory {}))})
          (editor/editor-set-text! ed "/tools")
          (submit "/tools")
          (t/is (= "" @seen)
                "the command handler sees the cleared editor")
          (t/is (= 1 (count @(:dock-stack cs)))
                "the dialog mounted over the editor")
          (@close-ref nil)
          (t/is (= "" (editor/editor-get-text ed))
                "closing the dialog leaves the editor empty — no resurrected /tools")
          (t/is (empty? @(:dock-stack cs)) "the dialog left the dock")
          (testing "a dialog opened outside a submit still restores the draft"
            (editor/editor-set-text! ed "draft")
            (extensions/ui-custom factory {})
            (@close-ref nil)
            (t/is (= "draft" (editor/editor-get-text ed))))
          (finally
            (commands/clear-commands!)
            (tu/clear-extension-wiring!)))))))

(deftest test-editor-content-survives-dialogs-and-swaps
  (testing "a collapsed paste keeps its bindings across a ui-custom draft
            restore and an editor-component swap: the marker is restored as a
            marker and still expands to the pasted text, so the model never
            receives the placeholder"
    (commands/clear-commands!)
    (let [ui (tui/create-tui nil)
          ed (editor/make-editor)
          ch (chat-history/make-chat-history)
          fdp-instance (fdp/make-footer-data-provider)
          cs (assoc (hs/core-state (hs/new-handle)
                                   {:tui ui
                                    :current-editor-atom (atom ed)
                                    :editor ed
                                    :chat-history ch
                                    :footer-provider fdp-instance
                                    :status-indicator (status-indicator/make-status-indicator)
                                    :config cfg/default-config
                                    :turn-running? false})
                    :dock-stack (atom []))
          pasted (str/join "\n" (repeat 15 "payload"))
          submitted (atom nil)
          close-ref (atom nil)
          registry ((var ui-registry/build-extension-ui-registry)
                    {:tui ui :cs cs}
                    {:ftr {:extension-statuses-atom (atom {})}
                     :ed ed
                     :ch ch
                     :fdp fdp-instance
                     :widgets-above-atom (atom {})
                     :widgets-below-atom (atom {})}
                    nil)
          paste! (fn [target]
                   (tui/handle-input target (str "\u001b[200~" pasted "\u001b[201~"))
                   (t/is (str/includes? (tui/editor-get-text target) "[paste #1")))
          submit! (fn [target]
                    (reset! submitted nil)
                    (tui/handle-input target "\r")
                    @submitted)]
      (binding [extensions/*agent-context*
                {:front-end {:mode :interactive :has-ui true :ui registry}}]
        (try
          (tui/editor-set-on-submit! ed #(reset! submitted %))
          (paste! ed)
          (testing "a ui-custom dialog restores the draft with its bindings"
            (extensions/ui-custom (fn [_tui _th _kb close]
                                    (reset! close-ref close)
                                    {:render (fn [_width] [""])})
                                  {})
            (@close-ref nil)
            (t/is (str/includes? (tui/editor-get-text ed) "[paste #1")
                  "the marker comes back as a marker")
            (t/is (= pasted (submit! ed))))
          (testing "a custom editor swap carries the bindings both ways"
            (let [custom (editor/make-editor)]
              (with-redefs [tui/tui-set-focus (fn [_ _] nil)
                            tui/tui-request-render (fn [_] nil)]
                ((:set-editor-component registry) (fn [_ _ _] custom))
                (t/is (identical? custom @(:current-editor-atom cs)))
                (t/is (str/includes? (tui/editor-get-text custom) "[paste #1")
                      "the custom editor shows the marker")
                (t/is (= pasted (submit! custom)) "and expands it on submit")
                ((:set-editor-component registry) nil)
                (t/is (identical? ed @(:current-editor-atom cs)))
                (t/is (str/includes? (tui/editor-get-text ed) "[paste #1")
                      "the default editor gets the marker back")
                (t/is (= pasted (submit! ed)) "with its content still bound"))))
          (finally
            (commands/clear-commands!)
            (tu/clear-extension-wiring!)))))))

(defn- session-view-data
  [id]
  {:session {:id id :file (str "/s/" id ".ednl") :cwd (str (fs/cwd))}
   :header {:type :session :id id :cwd (str (fs/cwd))}
   :entries [] :leaf-id nil :count 0})

(defn- protocol-conn
  "A fake client connection: commands are recorded and answered by RESPOND."
  [commands closed respond]
  {:send! (fn [command]
            (swap! commands conj command)
            (respond command))
   :close! (fn [] (swap! closed inc))})

(deftest test-connect-session-opens-a-client-and-creates-the-session
  (testing "the layout opens the composition's client with the run's auth world,
            registers the session through the protocol and never touches a hub
            registry or builds a local agent"
    (let [auth (atom nil)
          commands (atom [])
          closed (atom 0)
          conn (protocol-conn commands closed
                              (fn [command]
                                (case (:type command)
                                  :get-session {:success true :data (session-view-data "s1")}
                                  {:success true :data {:value {}}})))
          ctx {:client {:connect! (fn [a] (reset! auth a) conn)}
               :agents {:create! (fn [& _] (throw (ex-info "direct create used" {})))}
               :sessionRegistry {:adopt! (fn [& _] (throw (ex-info "registry read" {})))
                                 :ensure! (fn [& _] (throw (ex-info "registry read" {})))}}
          config {:provider :test :model "m" :cwd "/p"}
          {:keys [engine client-conn session]}
          (with-redefs [srce/get (fn [c k] (get c k))]
            (layout/connect-session! ctx config nil))]
      (t/is (nil? (:config @auth))
            "the connection carries no full loaded config: the hub derives it")
      (t/is (= (str (fs/cwd)) (:cwd @auth)))
      (t/is (= {} (:create-opts @auth)))
      (t/is (= [{:type :create-session} {:type :get-session :since 0}]
               @commands))
      (t/is (= "s1" (:id session)))
      (t/is (identical? conn client-conn))
      (t/is (identical? conn (:tui-client engine)))
      (t/is (= "s1" (:id @(:session engine))))
      (t/is (= 0 @closed)))))

(deftest test-connect-session-routes-session-choices-through-the-client
  (testing "--session resolves, --continue loads this cwd's newest session or
            creates one, and every choice travels as a protocol command"
    (let [commands (atom [])
          conn (protocol-conn commands (atom 0)
                              (fn [command]
                                (case (:type command)
                                  :list-sessions {:success true
                                                  :data {:sessions
                                                         (filterv
                                                          #(or (nil? (:cwd command))
                                                               (= (:cwd command) (:cwd %)))
                                                          [{:path "/s/other.ednl" :cwd "/elsewhere"}
                                                           {:path "/s/new.ednl" :cwd (str (fs/cwd))}])}}
                                  :get-session {:success true :data (session-view-data "s2")}
                                  {:success true :data {:value {}}})))
          ctx {:client {:connect! (fn [_] conn)}}
          config {:cwd "/p"}]
      (with-redefs [srce/get (fn [c k] (get c k))]
        (layout/connect-session! ctx config {:session "abc"})
        (t/is (= {:type :resolve-session :path "abc"} (first @commands))))
      (reset! commands [])
      (with-redefs [srce/get (fn [c k] (get c k))]
        (layout/connect-session! ctx config {:continue true})
        (t/is (= [:list-sessions :load-session :get-session]
                 (mapv :type @commands)))
        (t/is (= (str (fs/cwd)) (:cwd (first @commands)))
              "the listing is scoped to this cwd")
        (t/is (= "/s/new.ednl" (:path (second @commands)))
              "the newest session for this cwd is loaded")))))

(deftest test-continue-without-a-cwd-session-creates-one
  (let [commands (atom [])
        conn (protocol-conn commands (atom 0)
                            (fn [command]
                              (case (:type command)
                                :list-sessions {:success true :data {:sessions []}}
                                :get-session {:success true :data (session-view-data "s3")}
                                {:success true :data {:value {}}})))
        ctx {:client {:connect! (fn [_] conn)}}]
    (with-redefs [srce/get (fn [c k] (get c k))]
      (layout/connect-session! ctx {} {:continue true}))
    (t/is (= [:list-sessions :create-session :get-session]
             (mapv :type @commands)))))

(deftest test-a-failed-session-command-closes-the-client
  (testing "a refused session command closes the connection and touches no
            hub registry entry"
    (let [closed (atom 0)
          conn (protocol-conn (atom []) closed
                              (fn [_] {:success false :error "nope"}))
          ctx {:client {:connect! (fn [_] conn)}
               :sessionRegistry {:dispose! (fn [& _] (throw (ex-info "registry read" {})))}}]
      (with-redefs [srce/get (fn [c k] (get c k))]
        (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"session failed"
                                (layout/connect-session! ctx {} nil))))
      (t/is (= 1 @closed) "the client attachment is closed"))))

(deftest test-build-layout-unwinds-a-post-connect-failure
  (testing "a failure after the client attached closes the connection,
            detaching the session without disposing the hub's agent"
    (let [closed (atom false)
          pieces {:client-conn {:close! (fn [] (reset! closed true))}}
          impl (ns-resolve 'kmet.ui.tui.interactive.layout 'build-layout*)]
      (t/is (some? impl) "the layout body is resolvable")
      (with-redefs-fn {impl (fn [_ _ _ cleanup]
                              (reset! cleanup pieces)
                              (throw (ex-info "layout failed" {:type :boom})))}
        #(t/is (thrown? clojure.lang.ExceptionInfo
                        (layout/build-layout {} {} nil))))
      (t/is (true? @closed) "the client is closed"))))

(deftest test-a-composition-without-a-client-is-refused
  (let [created (atom nil)
        ctx {:agents {:create! (fn [_ opts] (reset! created opts) {:id "direct"})}}]
    (with-redefs [srce/get (fn [c k] (get c k))]
      (t/is (= :kmet.app/no-client
               (try (layout/connect-session! ctx {} nil)
                    (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
    (t/is (nil? @created) "no local agent is built")))

(deftest test-install-live-session-refreshes-the-shadow-without-hub-registry-ops
  (testing "install-live-session! refreshes the shadow session without
            rekeying a registry or sending detach/attach"
    (let [commands (atom [])
          conn (protocol-conn commands (atom 0)
                              (fn [_] {:success true
                                       :data (session-view-data "new")}))
          engine {:session (atom {:id "old"})
                  :tui-client conn
                  :tui-state (atom {:model "old"})
                  :tui-session (atom {:record :old})}
          cs {:engine engine :session-id (atom "old") :client-conn conn}]
      (session-admin/install-live-session! cs)
      (t/is (every? #(= :get-session (:type %)) @commands)
            "only the session view is fetched; no hub ops")
      (t/is (= "new" (:id @(:session engine))))
      (t/is (nil? @(:tui-state engine)))
      (t/is (= "new" (get-in @(:tui-session engine) [:record :id]))))))

(deftest test-install-live-session-syncs-the-runtime-cwd
  (testing "a switched session's recorded cwd reaches the footer provider and engine shadow"
    (let [cwd (str (fs/normalize (fs/absolutize (fs/cwd))))
          conn (protocol-conn (atom []) (atom 0)
                              (fn [_] {:success true
                                       :data {:session {:id "new" :file "/s/new.ednl" :cwd cwd}
                                              :header {:type :session :id "new" :cwd cwd}
                                              :entries [] :leaf-id nil :count 0}}))
          engine {:session (atom {:id "old"})
                  :cwd (atom "/old")
                  :tui-client conn
                  :tui-state (atom nil)
                  :tui-session (atom nil)}
          footer (fdp/make-footer-data-provider :cwd-atom (atom "/old"))
          cs {:engine engine :session-id (atom "old")
              :client-conn conn :footer-provider footer}]
      (session-admin/install-live-session! cs)
      (t/is (= cwd @(:cwd engine)))
      (t/is (= cwd (fdp/fdp-get-cwd footer))))))

(deftest test-after-session-move-adopts-the-client-move
  (testing "after-session-move! follows the client's move and drops both view
            caches"
    (let [conn (protocol-conn (atom []) (atom 0)
                              (fn [_] {:success true
                                       :data (session-view-data "new")}))
          engine {:session (atom {:id "old"})
                  :tui-client conn
                  :tui-state (atom {:model "old"})
                  :tui-session (atom {:record :old})}
          session-id (atom "old")
          cs {:engine engine :session-id session-id}]
      (session-admin/after-session-move! cs {:session {:id "new"}})
      (t/is (= "new" @session-id))
      (t/is (nil? @(:tui-state engine)))
      (t/is (= "new" (get-in @(:tui-session engine) [:record :id]))))
    (let [session-id (atom "new")
          cs {:engine {:session (atom {:id "new"})} :session-id session-id}]
      (testing "a cancelled move leaves the session id alone"
        (session-admin/after-session-move! cs {:cancelled true})
        (t/is (= "new" @session-id))))))

(deftest test-a-client-ui-request-mounts-a-dialog-and-responds
  (testing "a dialog request delivered to the TUI's event handler is answered
            through the client, with the confirm boolean"
    (let [sent (atom [])
          cs {:client-conn {:send! (fn [command] (swap! sent conj command))}
              :tui {}}
          handler ((var layout/make-agent-event-handler)
                   {:cs-ref (atom cs)})]
      (with-redefs [dock/mount! (fn [_ dlg] (protocols/handle-input dlg "\r"))
                    dock/close-atom! (fn [_ _] nil)
                    tui/tui-request-render (fn [_] nil)]
        (handler {:type :ui-request :id "req-1" :kind :confirm
                  :title "Proceed?" :message "run it"})
        (t/is (= [{:type :respond :id "req-1"
                   :answer {:value true :cancelled false}}]
                 @sent)))
      (testing "output records are not requests"
        (reset! sent [])
        (handler {:type :ui-request :id "out-1" :method :notify :message "hi"})
        (t/is (= [] @sent))))))

(deftest test-a-failed-client-dialog-answers-cancelled
  (testing "a dialog mount failure still answers the waiting client, so the
            request cannot hang after the listener swallowed the exception"
    (let [sent (atom [])
          cs {:client-conn {:send! (fn [command] (swap! sent conj command))}
              :tui {}}]
      (with-redefs [dock/mount! (fn [_ _] (throw (ex-info "mount failed" {})))
                    dock/close-atom! (fn [_ _] nil)
                    tui/tui-request-render (fn [_] nil)]
        (t/is (nil? (interactive-dialogs/answer-client!
                     cs {:type :ui-request :id "req-1" :kind :confirm
                         :title "Proceed?"})))
        (t/is (= [{:type :respond :id "req-1"
                   :answer {:cancelled true :value nil}}]
                 @sent))))))

(deftest test-a-transport-closed-record-surfaces-in-the-tui
  (testing "the socket client's transport-closed record surfaces in the transcript"
    (let [calls (atom [])
          cs {:chat-history ::ch :tui ::tui}
          handler ((var layout/make-agent-event-handler) {:cs-ref (atom cs)})]
      (with-redefs [turn/on-agent-error (fn [_ msg]
                                          (swap! calls conj [:error msg]))
                    chat-history/chat-history-show-status!
                    (fn [_ msg] (swap! calls conj [:status msg]))
                    tui/tui-request-render
                    (fn [_] (swap! calls conj [:render]))]
        (handler {:type :transport-closed :error "gone"})
        (t/is (= [[:error "gone"]
                  [:status "Connection lost — restart to reattach"]
                  [:render]]
                 @calls))))))

(deftest test-a-client-approval-request-mounts-a-dialog-and-responds
  (testing "an approval request record is answered through the client with
            verdict data"
    (let [sent (atom [])
          cs {:client-conn {:send! (fn [command] (swap! sent conj command))}
              :tui {:input-listeners (atom [])}
              :engine {:ctx nil}}
          handler ((var layout/make-agent-event-handler)
                   {:cs-ref (atom cs)})]
      (with-redefs [dock/mount! (fn [_ dlg] (protocols/handle-input dlg "\r"))
                    dock/close-atom! (fn [_ _] nil)
                    tui/tui-request-render (fn [_] nil)]
        (handler {:type :request :id "req-1" :method :ask
                  :tool-name "bash" :args {}})
        (t/is (= [{:type :respond :id "req-1"
                   :answer {:decision :allow}}]
                 @sent)))
      (testing "a request that is not an approval ask is ignored"
        (reset! sent [])
        (handler {:type :request :id "req-2" :method :other})
        (t/is (= [] @sent))))))

(deftest test-a-client-approval-dialog-watches-the-cancel-signal
  (testing "an approval record's dialog polls the attached client's live cancel signal"
    (let [signal (atom false)
          captured (atom nil)
          cs {:client-conn {:send! (fn [_] nil)}
              :tui {:input-listeners (atom [])}
              :engine {:ctx nil
                       :tui-client {:send! (fn [_command]
                                             {:success true
                                              :data {:cancel-signal @signal}})}}}
          handler ((var layout/make-agent-event-handler) {:cs-ref (atom cs)})]
      (with-redefs [interactive-dialogs/mount-client-dialog!
                    (fn [_cs _id _make opts]
                      (reset! captured opts)
                      nil)]
        (handler {:type :request :id "req-3" :method :ask
                  :tool-name "bash" :args {}})
        (let [opts @captured]
          (t/is (fn? (:cancelled? opts)))
          (t/is (= {:decision :deny :reason "the run was cancelled"}
                   (:abandon opts)))
          (t/is (false? ((:cancelled? opts))))
          (reset! signal true)
          (t/is (true? ((:cancelled? opts)))))))))
(deftest test-client-ui-output-and-dismissal-without-blocking
  (testing "output records apply while a dialog is open, and
            request-resolved dismisses it without responding"
    (let [sent (atom [])
          applied (atom [])
          states (atom [])
          closed (atom [])
          cs {:client-conn {:send! (fn [command] (swap! sent conj command))}
              :tui {:input-listeners (atom [])}
              :engine {:ctx nil}
              :extension-ui {:apply-record (fn [r] (swap! applied conj r))
                             :apply-state (fn [r] (swap! states conj r))}}
          handler ((var layout/make-agent-event-handler)
                   {:cs-ref (atom cs)})]
      (with-redefs [dock/mount! (fn [_ _] nil)
                    dock/close-atom! (fn [_ _] (swap! closed conj :closed))
                    tui/tui-request-render (fn [_] nil)]
        (handler {:type :ui-request :id "dlg-1" :kind :confirm
                  :title "Proceed?"})
        (t/is (empty? @sent) "the dialog is mounted, not blocking")
        (handler {:type :ui-request :id "out-1" :method :notify
                  :message "working" :notify-type :info})
        (handler {:type :ui-state :statuses {"build" "ok"}
                  :widgets {} :title "kmet"})
        (t/is (= [{:type :ui-request :id "out-1" :method :notify
                   :message "working" :notify-type :info}]
                 @applied))
        (t/is (= [{:type :ui-state :statuses {"build" "ok"}
                   :widgets {} :title "kmet"}]
                 @states))
        (handler {:type :request-resolved :id "dlg-1" :reason :answered})
        (t/is (= [:closed] @closed) "the open dialog is dismissed")
        (t/is (empty? @sent)
              "a dialog answered elsewhere sends no second respond")))))

(deftest test-a-reset-gap-clears-extension-ui-state
  (let [states (atom [])
        cs {:extension-ui {:apply-state (fn [r] (swap! states conj r))}
            :tui {} :engine {}}
        handler ((var layout/make-agent-event-handler)
                 {:cs-ref (atom cs)})]
    (with-redefs [session-admin/adopt-gap! (fn [_ _] nil)]
      (handler {:type :stream-gap :reset? true :session "new"}))
    (t/is (= [{:statuses {} :widgets {} :title nil}] @states)
          "a stream reset clears extension statuses, widgets and title")))

(deftest test-a-dropped-gap-resyncs-extension-ui-state
  ;; A transport gap (dropped records) pulls the hub's current :ui-state
  ;; snapshot so stateful output lost in the hole converges again.
  (let [states (atom [])
        snapshot {:type :ui-state :statuses {"k" "v"}
                  :widgets {} :title "T"}
        cs {:extension-ui {:apply-state (fn [r] (swap! states conj r))}
            :tui {}
            :engine {:tui-client
                     {:send! (fn [command]
                               (t/is (= :get-ui-state (:type command)))
                               {:type :response :command :get-ui-state
                                :success true
                                :data {:snapshot snapshot}})}}}
        handler ((var layout/make-agent-event-handler)
                 {:cs-ref (atom cs)})]
    (with-redefs [session-admin/adopt-gap! (fn [_ _] nil)]
      (t/is (nil? (handler {:type :stream-gap :dropped 3 :session "s"}))))
    (t/is (= [snapshot] @states)
          "the current snapshot is applied after the dropped gap")))

(deftest test-client-dialog-mount-does-not-block-the-listener
  (let [closed (atom 0)
        sent (atom [])
        cs {:client-conn {:send! (fn [command] (swap! sent conj command))}
            :tui {:input-listeners (atom [])}
            :engine {:ctx nil}}]
    (with-redefs [dock/mount! (fn [_ _] nil)
                  dock/close-atom! (fn [_ _] (swap! closed inc))
                  tui/tui-request-render (fn [_] nil)]
      (t/is (nil? (interactive-dialogs/answer-client!
                   cs {:type :ui-request :id "d1" :kind :confirm
                       :title "Proceed?"})))
      (t/is (zero? @closed) "the dialog stays open after mount returns")
      (t/is (empty? @sent))
      (t/is (true? (interactive-dialogs/resolve-client-request!
                    cs {:type :request-resolved :id "d1"
                        :reason :answered})))
      (t/is (= 1 @closed) "the resolution dismisses the dialog")
      (t/is (empty? @sent)
            "dismissal sends no second response"))))

(defn- with-mounted-dialog
  "Mount REQUEST's interaction dialog through answer-client! with a stubbed
   dock, then call F with the component and captured respond commands."
  [request f]
  (let [sent (atom [])
        mounted (atom nil)
        cs {:client-conn {:send! (fn [command] (swap! sent conj command))}
            :tui {}}]
    (with-redefs [dock/mount! (fn [_ dlg] (reset! mounted dlg))
                  dock/close-atom! (fn [_ _] nil)
                  tui/tui-request-render (fn [_] nil)]
      (interactive-dialogs/answer-client! cs request)
      (f @mounted sent))))

(deftest test-select-interaction-uses-a-list-and-answers-its-value
  (with-mounted-dialog
    {:type :ui-request :id "sel-1" :kind :select :title "Pick one"
     :items [{:id :a :label "Alpha" :value "a"}
             {:id :b :label "Beta" :value "b" :description "second"}]
     :default "b"}
    (fn [dlg sent]
      (t/is (some? dlg))
      (protocols/handle-input dlg "\r")
      (t/is (= [{:type :respond :id "sel-1"
                 :answer {:value "b" :cancelled false}}]
               @sent)))))

(deftest test-input-and-editor-interactions-answer-strings
  (with-mounted-dialog
    {:type :ui-request :id "in-1" :kind :input :title "Name"
     :prefill "Ada"}
    (fn [dlg sent]
      (protocols/handle-input dlg "\r")
      (t/is (= [{:type :respond :id "in-1"
                 :answer {:value "Ada" :cancelled false}}]
               @sent))))
  (with-mounted-dialog
    {:type :ui-request :id "ed-1" :kind :editor :title "Notes"
     :prefill "line one"}
    (fn [dlg sent]
      (t/is (some? dlg))
      (protocols/handle-input dlg "\r")
      (t/is (= [{:type :respond :id "ed-1"
                 :answer {:value "line one" :cancelled false}}]
               @sent)))))

(deftest test-form-interaction-uses-a-settings-list-and-submits-actions
  (with-mounted-dialog
    {:type :ui-request :id "form-1" :kind :form :title "Configure"
     :fields [{:id :name :label "Name" :default "Ada"}
              {:id :level :kind :select :label "Level"
               :options ["low" "high"] :default "high"}
              {:id :enabled :kind :boolean :label "Enabled" :default true}]
     :actions [{:id :save :label "Save"} {:id :cancel :label "Cancel"}]}
    (fn [dlg sent]
      (t/is (some? dlg))
      ;; Move past the three field rows to the Save action and activate it.
      (dotimes [_ 3]
        (protocols/handle-input dlg "\u001b[B"))
      (protocols/handle-input dlg "\r")
      (t/is (= [{:type :respond :id "form-1"
                 :answer {:values {:name "Ada" :level "high"
                                   :enabled true}
                          :action :save}}]
               @sent))))
  (with-mounted-dialog
    {:type :ui-request :id "form-2" :kind :form :title "Cancel me"
     :fields [{:id :name :label "Name"}]}
    (fn [dlg sent]
      (protocols/handle-input dlg "\u001b")
      (t/is (= [{:type :respond :id "form-2"
                 :answer {:cancelled true}}]
               @sent)))))

(deftest test-form-select-field-commits-the-chosen-value
  (with-mounted-dialog
    {:type :ui-request :id "form-3" :kind :form :title "Pick"
     :fields [{:id :level :kind :select :label "Level"
               :options [{:value "l" :label "Low"}
                         {:value "h" :label "High"}]
               :default "l"}]
     :actions [:save]}
    (fn [dlg sent]
      ;; Open the select submenu, move to High, choose it, then submit Save.
      (protocols/handle-input dlg "\r")
      (protocols/handle-input dlg "\u001b[B")
      (protocols/handle-input dlg "\r")
      (protocols/handle-input dlg "\u001b[B")
      (protocols/handle-input dlg "\r")
      (t/is (= [{:type :respond :id "form-3"
                 :answer {:values {:level "h"} :action :save}}]
               @sent)))))

(deftest test-wait-interaction-renders-status-and-answers-continue
  (with-mounted-dialog
    {:type :ui-request :id "wait-1" :kind :wait :title "Waiting"
     :status "running" :user-code "ABCD"}
    (fn [dlg sent]
      (t/is (some? dlg))
      (protocols/handle-input dlg "\r")
      (t/is (= [{:type :respond :id "wait-1"
                 :answer {:value true}}]
               @sent)))))
