(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest labels
  (is (= :up (target/label 1)))
  (is (= :down (target/label 0))))

(deftest has-a-width (is (number? (target/width))))
