(ns kmet.app.test-jolt-compat
  "The Jolt find-protocol-method shim must install before sci.core loads."
  (:require [clojure.test :refer [deftest is]]
            [kmet.app.jolt-compat]
            [sci.core :as sci]))

(deftest sci-loads-with-the-host-compat-in-place
  (is (some? sci/eval-string*)))
