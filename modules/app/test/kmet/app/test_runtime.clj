(ns kmet.app.test-runtime
  "kmet.app.runtime — the boot and the submission point.

   The boot's contract is that a composed row list becomes a live ctx or a
   `:kmet.app/boot-failed` naming each row that did not mount; the submission
   point's contract is that a change from another thread is *not applied* until
   the boundary runs (`docs/architecture.md` § Reload and the turn boundary), and that the boundary drains to
   a fixpoint including the kernel's own pass."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [kmet.app.events :as events]
            [kmet.app.packages :as packages]
            [kmet.app.runtime :as runtime]
            [kmet.app.session.lifecycle :as lifecycle]
            [kmet.srce.core :as srce]))

(def events-row
  "The built-in row the app's composition mounts: the event bus."
  {:id :events :plugin 'kmet.app.events/plugin})

(defn- boot-events []
  (runtime/boot {:rows [events-row]}))

(defn- error-type [f]
  (try (f) nil (catch Exception e (:type (ex-data e)))))

(defn- deadline
  "Run THUNK on another thread and wait for it: the submission is what crosses
   threads, so the test must too."
  [thunk]
  (deref (future (thunk)) 2000 ::timeout))

;; ── boot ──────────────────────────────────────────────────────────────────

(deftest boot-mounts-the-composed-rows
  (let [{:keys [ctx fibers rows]} (boot-events)]
    (try
      (is (= 1 rows))
      (is (= 1 (count fibers)))
      (is (= :active (:state @(first fibers))))
      (is (= #{:events} (:provides @(first fibers))))
      (testing "the vocabulary registry is shared with the row's siblings, the app scope"
        (let [handle (srce/get ctx :events)]
          (is (some? handle) "provided into the root's scope, not just the row's subtree")
          (is (some? (srce/get (:ctx @(first fibers)) :events))
              "a child ctx (the row's own mount) sees it too")
          (is (= :boundary (:mode (events/declaration ctx :turn-end)))
              "the row's own declaration is registered at the app scope")
          (let [heard (atom [])]
            (events/on! ctx :turn-start (fn [e] (swap! heard conj (:n e))))
            (events/emit! ctx {:type :turn-start :n 1})
            (is (= [1] @heard) "emit reaches the app scope's listener"))))
      (finally (runtime/shutdown! {:ctx ctx})))
    ;; count=, not empty?: a failing assertion pr-strs its arguments, and a ctx
    ;; is cyclic (it holds the kernel, the runtimes and their fibers).
    (is (= 0 (count (srce/children ctx))) "a shutdown leaves no fiber behind")
    (is (= 0 (count (srce/services ctx))))))

(deftest a-plugins-declaration-drives-its-dispatch
  ;; The vocabulary is a registry: a plugin's own `:events` map is declared at
  ;; mount, so `emit!` honours its mode instead of falling back to :emit.
  (let [declarer {:name :declarer
                  :events {:my/thing {:mode :collect-last :domain :app
                                      :doc "a plugin's own event"}}
                  :apply (fn [_ _] nil)}
        {:keys [ctx]} (runtime/boot {:rows [events-row
                                            {:id :declarer :plugin declarer}]})]
    (try
      (is (= :collect-last (:mode (events/declaration ctx :my/thing))))
      (let [seen (atom [])]
        (events/on! ctx :my/thing (fn [_] (swap! seen conj :heard) {:ok true}))
        (is (= {:ok true} (events/emit! ctx {:type :my/thing}))
            "the declared fold runs, so the listener's answer is returned")
        (is (= [:heard] @seen)))
      (finally (runtime/shutdown! {:ctx ctx})))))

(deftest a-disposed-mount-takes-its-declaration-with-it
  ;; The declaration is an effect of the mounting fiber, so a preset's agent —
  ;; or any row disposed alone — does not leave vocabulary behind in the app's
  ;; registry.
  (let [{:keys [ctx]} (runtime/boot {:rows [events-row]})
        child (srce/extend ctx {})
        fiber (srce/plugin! child {:name :child-declarer
                                   :events {:my/child {:mode :emit :domain :app
                                                       :doc "a child's event"}}
                                   :apply (fn [_ _] nil)})]
    (try
      (events/declare-mounted! [fiber])
      (is (some? (events/declaration ctx :my/child)))
      (srce/dispose! fiber)
      (is (nil? (events/declaration ctx :my/child))
          "the vocabulary goes with the mount that added it")
      (finally (runtime/shutdown! {:ctx ctx})))))

(deftest pending-fibers-reports-what-a-removed-provider-leaves-waiting
  ;; A permanent provider removal is never live-recomposed: the kernel keeps
  ;; the dependent `:pending`, and `/reload` reports those rows as
  ;; `:restart-required` instead of leaving an unbounded wait.
  (let [root (srce/root {:name :app})
        provider (srce/plugin!
                  root {:name :provide/foo :provide [:foo]
                        :apply (fn [ctx _]
                                 (srce/provide! ctx :foo 1 {:in (:parent ctx)})
                                 nil)})
        dependent (srce/plugin! root {:name :dep/foo
                                      :inject [:foo]
                                      :apply (fn [_ _] nil)})]
    (try
      (is (= [] (lifecycle/pending-fibers root)))
      (is (= [] (lifecycle/pending-fibers ::not-a-ctx)))
      (srce/dispose! provider)
      (srce/settle! root)
      (is (= [{:name :dep/foo :waiting-for [:foo]}]
             (lifecycle/pending-fibers root))
          "the dependent names the service it waits for")
      (finally
        (srce/dispose! dependent)))))

(deftest boot-refuses-two-plugins-declaring-one-event-differently
  (let [declaring (fn [name mode doc]
                    {:name name
                     :events {:turn-start {:mode mode :domain :loop :doc doc}}
                     :apply (fn [_ _] nil)})
        e (fn [rows]
            (try (runtime/boot {:rows rows}) nil (catch Exception e e)))]
    (is (nil? (e [{:id :a :plugin (declaring :a :emit "same")}
                  {:id :b :plugin (declaring :b :emit "same")}]))
        "two rows may re-declare an event identically")
    (let [err (e [{:id :a :plugin (declaring :a :emit "one")}
                  {:id :b :plugin (declaring :b :collect-last "two")}])]
      (is (= :kmet.app/event-conflict (:type (ex-data err))))
      (is (= [:turn-start] (mapv :event (:conflicts (ex-data err)))))
      (is (= [:a :b] (mapv :plugin (:declarations (first (:conflicts (ex-data err))))))
          "the conflict names both declarations"))))

(deftest boot-reports-a-row-that-could-not-mount
  (testing "a pending fiber names what it waits for"
    (let [e (try (runtime/boot {:rows [{:id :waits
                                        :plugin {:name :waits
                                                 :inject [:nothing-provides-this]
                                                 :apply (fn [_ _] nil)}}]})
                 nil
                 (catch Exception e e))]
      (is (= :kmet.app/boot-failed (:type (ex-data e))))
      (is (= [{:id :waits :state :pending :error nil
               :waiting-for [:nothing-provides-this]}]
             (:fibers (ex-data e))))))

  (testing "a throwing apply is a boot failure, not a run"
    (let [e (try (runtime/boot {:rows [{:id :throws
                                        :plugin {:name :throws
                                                 :apply (fn [_ _] (throw (ex-info "boom" {})))}}]})
                 nil
                 (catch Exception e e))]
      (is (= :kmet.app/boot-failed (:type (ex-data e))))
      (is (= [:throws] (mapv :id (:fibers (ex-data e)))))
      (is (= :failed (:state (first (:fibers (ex-data e))))))))

  (testing "a row whose source does not resolve"
    (is (= :kmet.app/unresolved-source
           (error-type #(runtime/boot {:rows [{:id :missing
                                               :plugin 'kmet.app.test-runtime/no-such-plugin}]}))))
    (is (= :kmet.app/bad-row
           (error-type #(runtime/boot {:rows [{:id :registry :plugin :some/keyword}]})))
        "a keyword that is not an :ext/… id is refused")
    (with-redefs [packages/resolve-configured-packages
                  (constantly {:extensions []})]
      (is (= :kmet.app/unknown-extension
             (error-type #(runtime/boot {:rows [{:id :ext :plugin :ext/unknown}]})))
          "an :ext/… id resolves against the installed extensions, and an unknown one fails"))))

(deftest a-diagnostic-boot-returns-the-failed-rows-instead-of-throwing
  ;; `--dump-state` must render the tree that explains a failure, so the
  ;; failure is data there and an error everywhere else.
  (let [booted (runtime/boot {:rows [{:id :ok
                                      :plugin {:name :ok
                                               :provide [:x]
                                               :apply (fn [c _]
                                                        (srce/provide! c :x 1 {:in (:parent c)}))}}
                                     {:id :waits :plugin {:name :waits
                                                          :inject [:nothing-provides-this]
                                                          :apply (fn [_ _] nil)}}]}
                             {:diagnose? true})]
    (try
      (is (= [{:id :waits :state :pending :error nil
               :waiting-for [:nothing-provides-this]}]
             (:failed booted)))
      (is (= 1 (srce/get (:ctx booted) :x))
          "the rows that could mount did mount")
      (finally (runtime/shutdown! booted))))
  (is (= :kmet.app/boot-failed
         (error-type #(runtime/boot {:rows [{:id :waits
                                             :plugin {:name :waits
                                                      :inject [:nothing-provides-this]
                                                      :apply (fn [_ _] nil)}}]})))
      "a boot that is meant to run still fails hard"))

(deftest boot-holds-back-the-rows-that-declare-it
  ;; A `:defer` row is composed but not mounted: only its owner has what it
  ;; waits for (`:world` waits for the entry's invocation), and a boot that is
  ;; meant to inspect must not read the machine's settings on the way past.
  (let [booted (boot-events)]
    (try
      (is (= [] (:deferred booted)) "a composition with no deferral mounts everything")
      (finally (runtime/shutdown! booted))))
  (let [noop (fn [name] {:name name :apply (fn [_ _] nil)})
        booted (runtime/boot {:rows [{:id :held :defer true :plugin (noop :held)}
                                     {:id :mounted :plugin (noop :mounted)}]})]
    (try
      (is (= [:held] (mapv :id (:deferred booted))))
      (is (= 1 (:rows booted)) "the row is not mounted, so it is not one of the boot's")
      (is (= [:mounted] (mapv (comp :name deref) (:fibers booted))))
      (testing "and its owner mounts it from the deferred list"
        (let [booted (runtime/mount-deferred! booted #(= :held (:id %)) identity)]
          (is (= [] (:deferred booted)))
          (is (= 2 (:rows booted)))
          (is (= [:mounted :held] (mapv (comp :name deref) (:fibers booted)))
              "it mounts after what the boot mounted, in deferred order")))
      (finally (runtime/shutdown! booted)))))

(deftest a-defer-option-holds-back-more-rows-and-never-fewer
  ;; The option adds to the row rule rather than replacing it: a deferred row
  ;; is the caller's to mount, so no boot option mounts it.
  (let [noop (fn [name] {:name name :apply (fn [_ _] nil)})
        rows [{:id :row-defer :defer true :plugin (noop :row-defer)}
              {:id :entry-defer :plugin (noop :entry-defer)}]
        booted (runtime/boot {:rows rows} {:defer #(= :entry-defer (:id %))})]
    (try
      (is (= [:row-defer :entry-defer] (mapv :id (:deferred booted)))
          "the row's own :defer and the caller's predicate both hold")
      (is (= [] (:fibers booted)) "so neither mounted")
      (finally (runtime/shutdown! booted))))
  (let [booted (runtime/boot {:rows [{:id :row-defer :defer true
                                      :plugin {:name :row-defer :apply (fn [_ _] nil)}}]}
                             {:defer (constantly false)})]
    (try
      (is (= [:row-defer] (mapv :id (:deferred booted)))
          "a caller's predicate cannot mount what the row deferred")
      (finally (runtime/shutdown! booted)))))

(deftest a-boot-mounts-the-rows-for-its-role
  (let [noop (fn [name] {:name name :apply (fn [_ _] nil)})
        rows [{:id :always :plugin (noop :always)}
              {:id :local-row :when :local :plugin (noop :local-row)}
              {:id :remote-row :when :remote :defer true :plugin (noop :remote-row)}]
        local (runtime/boot {:rows rows})
        remote (runtime/boot {:rows rows} {:role :remote})]
    (try
      (is (= [:always :local-row] (mapv (comp :name deref) (:fibers local))))
      (is (= [] (:deferred local)) "the remote row is excluded, not deferred")
      (is (= [:remote-row] (mapv :id (:skipped local))))
      (is (= [:always] (mapv (comp :name deref) (:fibers remote))))
      (is (= [:local-row] (mapv :id (:skipped remote))))
      (is (= [:remote-row] (mapv :id (:deferred remote)))
          "a deferred row in the selected role stays deferred for its owner")
      (finally
        (runtime/shutdown! local)
        (runtime/shutdown! remote))))
  (let [e (try
            (runtime/boot {:rows [{:id :bad :when :elsewhere
                                   :plugin {:name :bad :apply (fn [_ _] nil)}}]})
            (catch Exception e e))]
    (is (= :kmet.app/bad-row-role (:type (ex-data e))))
    (is (= :bad (:id (ex-data e)))))
  (is (= :kmet.app/bad-row-role
         (error-type #(runtime/validate-roles!
                       [{:id :ext/probe :plugin :ext/probe :when :remote}])))
      "an extension row is local-only")
  (let [remote (runtime/boot {:rows [{:id :ext/probe :plugin :ext/probe}]}
                             {:role :remote})]
    (try
      (is (= [] (:fibers remote)))
      (is (= [:ext/probe] (mapv :id (:skipped remote)))
          "an attached client skips extension rows")
      (finally (runtime/shutdown! remote)))))

;; ── the submission point ──────────────────────────────────────────────────

(deftest a-submission-from-another-thread-waits-for-the-boundary
  (let [{:keys [ctx]} (boot-events)
        heard (atom [])]
    (try
      (is (runtime/submitting? ctx))
      (is (nil? (deadline #(runtime/submit!
                            ctx (fn [] (events/on! ctx :turn-start
                                                   (fn [e] (swap! heard conj (:n e))))))))
          "submit! returns without running the change")
      (srce/emit! ctx :turn-start {:type :turn-start :n 1})
      (is (= [] @heard) "the hook is not registered yet — the boundary has not run")
      (is (= {:applied 1 :drains 1} (runtime/boundary! ctx)))
      (srce/emit! ctx :turn-start {:type :turn-start :n 2})
      (is (= [2] @heard) "the boundary applied it")
      (is (= {:applied 0 :drains 1} (runtime/boundary! ctx))
          "a boundary with nothing submitted runs the kernel pass and stops")
      (finally (runtime/shutdown! {:ctx ctx})))))

(deftest a-submitted-mount-lands-at-the-boundary
  (let [{:keys [ctx]} (boot-events)]
    (try
      (let [mounted (atom nil)]
        (deadline #(runtime/submit!
                    ctx (fn []
                          (reset! mounted
                                  (srce/plugin! ctx {:name :late
                                                     :provide #{:late}
                                                     :apply (fn [c _]
                                                              (srce/provide! c :late :here
                                                                             {:in (:parent c)}))})))))
        (is (nil? @mounted))
        (runtime/boundary! ctx)
        (is (= :active (:state @@mounted)))
        (is (= :here (srce/get ctx :late)) "the mount's provide crossed the boundary"))
      (finally (runtime/shutdown! {:ctx ctx})))))

(deftest drain-runs-in-order-and-survives-a-throw
  (let [{:keys [ctx]} (boot-events)
        seen (atom [])]
    (try
      (runtime/submit! ctx (fn [] (swap! seen conj :first)))
      (runtime/submit! ctx (fn [] (throw (ex-info "boom" {}))))
      (runtime/submit! ctx (fn [] (swap! seen conj :third)))
      (is (= 3 (runtime/drain! ctx)))
      (is (= [:first :third] @seen) "one throwing change does not stop the rest")
      (is (= 0 (runtime/drain! ctx)))
      (finally (runtime/shutdown! {:ctx ctx})))))

(deftest the-boundary-drains-to-a-fixpoint
  (let [{:keys [ctx]} (boot-events)
        seen (atom [])]
    (try
      (runtime/submit! ctx (fn []
                             (swap! seen conj :first)
                             (runtime/submit! ctx (fn [] (swap! seen conj :nested)))))
      (is (= {:applied 2 :drains 2} (runtime/boundary! ctx)))
      (is (= [:first :nested] @seen) "a submission made while draining runs in the next round")
      (finally (runtime/shutdown! {:ctx ctx})))))

(deftest submitting-outside-a-runtime-is-an-error
  (is (= :kmet.app/no-submissions
         (error-type #(runtime/submit! (srce/root) (fn [] nil))))
      "a dropped change would be silent; the runtime refuses instead")
  (is (false? (runtime/submitting? (srce/root))))
  (is (= :kmet.app/no-submissions
         (error-type #(runtime/boundary! (srce/root))))
      "and a boundary with no queue names the same error"))

(deftest ^:slow one-boundary-runs-at-a-time
  ;; A submitted thunk may mount, and the kernel runs plugin code on one thread
  ;; at a time — so two agents settling at once must not drain at once. The
  ;; check is the ordering, not a clock: the second boundary cannot run its
  ;; thunk while the first holds one open. `started` is what makes it a check
  ;; rather than a race — the first thunk must be inside the boundary before
  ;; the second is even submitted, or one drain would simply take both.
  (let [{:keys [ctx]} (boot-events)
        release (promise)
        started (promise)
        seen (atom [])]
    (try
      (runtime/submit! ctx (fn []
                             (swap! seen conj :first-start)
                             (deliver started true)
                             @release
                             (swap! seen conj :first-end)))
      (let [first-boundary (future (runtime/boundary! ctx))]
        (is (true? (deref started 2000 ::timeout)) "the first thunk is draining")
        (runtime/submit! ctx (fn [] (swap! seen conj :second)))
        (let [second-boundary (future (runtime/boundary! ctx))]
          (Thread/sleep 100)
          (is (= [:first-start] @seen)
              "the second boundary is held out while the first drains")
          (deliver release true)
          @first-boundary
          @second-boundary
          (is (= [:first-start :first-end :second] @seen)
              "and runs once the first is done")))
      (finally (runtime/shutdown! {:ctx ctx})))))

(defn- undoing-row
  "A row whose disposer records ENTERED (when given) and hands back HANDLE
   instead of finishing inline."
  ([handle] (undoing-row handle nil))
  ([handle entered]
   {:id :undoing
    :plugin {:name :probe/undoing
             :apply (fn [ctx _]
                      (srce/effect ctx
                                   (fn []
                                     (fn []
                                       (when entered
                                         (deliver entered true))
                                       handle))
                                   :probe/undoing)
                      nil)}}))

(deftest shutdown-awaits-a-disposer-that-handed-back-work
  (let [handle (promise)
        entered (promise)
        {:keys [ctx]} (runtime/boot {:rows [(undoing-row handle entered)]})
        returned (promise)]
    (future (deliver returned (runtime/shutdown! {:ctx ctx})))
    (is (true? (deref entered 2000 false))
        "shutdown! ran the disposer")
    (is (not (realized? returned))
        "shutdown! waits for the handle the disposer returned")
    (deliver handle :undone)
    (is (nil? (deref returned 2000 ::timeout)) "and returns once the teardown settles")))

(deftest shutdown-does-not-block-past-its-budget
  (let [handle (promise)
        {:keys [ctx]} (runtime/boot {:rows [(undoing-row handle)]})
        logged (atom [])]
    (srce/provide! ctx :logger (fn [level & args] (swap! logged conj (into [level] args))))
    (with-redefs [runtime/teardown-timeout-ms 0]
      (is (nil? (runtime/shutdown! {:ctx ctx}))
          "an undelivered handle expires instead of blocking the exit"))
    (is (= 1 (count (filter #(= :warn (first %)) @logged)))
        "and the expiry is reported, not silent")
    (is (str/includes? (str (first (filter #(= :warn (first %)) @logged)))
                       "teardown-timeout"))))

(defn- async-row
  "A row whose plugin finishes its setup asynchronously: `apply` provides and
   hands back SETUP, so the fiber stays `:starting` until it is delivered."
  [setup]
  {:id :async
   :plugin {:name :probe/async-row
            :apply (fn [ctx _]
                     (srce/provide! ctx :probe/async-row-svc :ready {:in (:parent ctx)})
                     {:srce/setup setup})}})

(deftest boot-waits-for-an-asynchronous-row
  (let [setup (promise)
        deliverer (future (deliver setup :ready))
        {:keys [ctx fibers]} (runtime/boot {:rows [(async-row setup)]})]
    (try
      (is (= :active (:state @(first fibers))) "the boot waited for the setup")
      (is (= :ready (srce/get ctx :probe/async-row-svc))
          "and its name is readable afterwards")
      (finally
        @deliverer
        (runtime/shutdown! {:ctx ctx})))))

(deftest boot-fails-when-a-setup-never-settles
  (with-redefs [runtime/startup-timeout-ms 0]
    (let [e (try (runtime/boot {:rows [(async-row (promise))]})
                 nil
                 (catch Exception e e))]
      (is (= :kmet.app/boot-failed (:type (ex-data e))))
      (is (str/includes? (ex-message e) "setup did not settle")
          "the row is named with what was still running"))))
