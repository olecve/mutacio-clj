(ns mutacio.fixtures.state-setup-test
  (:require
   [clojure.test :refer [deftest]]
   [mutacio.fixtures.target-test :as target-test]))

(deftest writes-state (reset! target-test/state 1))
