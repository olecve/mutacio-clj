(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is use-fixtures]]
   [mutacio.fixtures.target :as target]))

(use-fixtures :once (fn [f] (target/fixture-only) (f)))

(deftest labels
  (is (= :up (target/label 1)))
  (is (= :down (target/label 0))))

(deftest all-labels (labels) (is (= :up (target/label 2))))
