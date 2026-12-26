(ns kmet.app.test-profiles
  "kmet.app.profiles — the committed composition table: the shipped profiles,
   the minimal bundle and the relationships a profile stack keeps."
  (:require [clojure.test :refer [deftest is testing]]
            [kmet.app.profiles :as profiles]
            [kmet.sklop.core :as sklop]))

(deftest builtin-table-is-complete
  (let [table (profiles/builtin)]
    (is (= #{:tui :print :rpc :rpc-ask :server}
           (set (keys (:profiles table))))
        "the shipped profiles: the single :tui (no :tui-remote), print, rpc,
         the rpc gate and the server; ask-all is a settings policy, not a
         profile")
    (is (not (contains? (:profiles table) :tui-remote))
        "the single :tui profile replaced the remote variant")
    (is (contains? (:bundles table) :bundle/minimal))
    (testing "only logger and world are shared in minimal"
      (let [rows (:rows (sklop/bundle table :bundle/minimal))]
        (is (= #{:logger :world}
               (set (mapv :id (remove :when rows)))))
        (is (every? #(= :local (:when %)) (filter :when rows))
            "every hub/runtime row is :when :local")))
    (is (= [{:id :permissions :plugin 'kmet.app.permissions/permissions
             :config {:policy :ask-all}}]
           (:rows (sklop/bundle table :bundle/gated)))
        "the gate is a bundle, so a profile may stack it and a preset may mount it")
    (testing "the TUI stack is the minimal bundle, minus the seam it replaces"
      ;; Derived from the bundle, not a row-by-row literal: the point is the
      ;; relationship (every minimal row survives, in order, except the one the
      ;; terminal provider replaces), and the generated docs/composition.md is
      ;; where the full list lives.
      (let [minimal (:rows (sklop/bundle table :bundle/minimal))
            rows (:rows (sklop/compose (sklop/layers table :tui)))]
        (is (= (conj (mapv :id minimal)
                     :ui :session-registry :hub-ui :client :client-socket
                     :mode-tui)
               (mapv :id rows))
            (str "every minimal row keeps its place; the terminal provider "
                 "adds the attached-client UI provider, the in-process hub rows "
                 "replace approvals, its two invocation-selected clients are "
                 "added, and the TUI is the mode row"))
        (is (= {:id :mode-tui :plugin 'kmet.ui.tui/plugin :mode true
                :session-lifecycle true}
               (last rows))
            "the mode row opens its own session")
        (is (= {:id :ui :plugin 'kmet.ui.tui/provider-plugin :when :remote}
               (some #(when (= :ui (:id %)) %) rows))
            "the terminal provider mounts only for an attached run")
        (is (= {:id :hub-ui :plugin 'kmet.app.hub/ui :when :local
                :config {:extension-mode :interactive}}
               (some #(when (= :hub-ui (:id %)) %) rows))
            "an in-process run routes dialogs through the session registry")
        (is (= {:id :approvals :plugin 'kmet.app.hub/approvals :when :local}
               (some #(when (= :approvals (:id %)) %) rows))
            "and approvals through the registry's :ask!, in-process only")
        (testing "the in-process hub and socket client are invocation-selected"
          (is (= {:id :session-registry
                  :plugin 'kmet.app.session.registry/plugin :when :local}
                 (some #(when (= :session-registry (:id %)) %) rows)))
          (is (= {:id :client :plugin 'kmet.app.client/plugin :when :local}
                 (some #(when (= :client (:id %)) %) rows)))
          (is (= {:id :client-socket
                  :plugin 'kmet.app.client.socket/plugin
                  :when :remote :defer true}
                 (some #(when (= :client-socket (:id %)) %) rows))
              "the socket client is deferred so the entry supplies --port/--socket/--token"))))
    (is (= {:id :mode-rpc :plugin 'kmet.app.modes.rpc/plugin :mode true}
           (last (:rows (sklop/compose (sklop/layers table :rpc)))))
        "and a profile with a mode row carries it last, marked :mode")))
