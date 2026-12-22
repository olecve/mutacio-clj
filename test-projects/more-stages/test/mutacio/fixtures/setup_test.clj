(ns mutacio.fixtures.setup-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest setup
  (when (:fail-check-at @target/settings)
    (reset! target/ready true))
  (is true))
