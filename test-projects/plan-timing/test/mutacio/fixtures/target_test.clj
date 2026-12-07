(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest signs
  (is (target/positive? 1))
  (is (not (target/positive? 0)))
  (is (not (target/positive? -1)))
  (is (target/negative? -1))
  (is (not (target/negative? 0)))
  (is (not (target/negative? 1)))
  (Thread/sleep 100))

(deftest unrelated (is true))
