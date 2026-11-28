(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest labels (is (= :up (target/label 1))))

(def unrelated-runs (atom 0))

(deftest unrelated (swap! unrelated-runs inc) (is true))
