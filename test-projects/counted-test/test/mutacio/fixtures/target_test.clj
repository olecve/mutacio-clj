(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest labels (is (= :up (target/label 1))))

(def runs (atom 0))

(deftest counted (swap! runs inc) (is (keyword? (target/label 1))))
