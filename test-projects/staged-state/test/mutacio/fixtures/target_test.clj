(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is use-fixtures]]
   [mutacio.fixtures.target :as target]))

(use-fixtures :once
  (fn [f]
    (when (= :own-fixture-timeout (:scenario @target/settings))
      (Thread/sleep 2300))
    (f)))

(deftest slow-own
  (when (= :own-fixture-timeout (:scenario @target/settings))
    (target/width))
  (when (= :own-timeout (:scenario @target/settings))
    (target/width)
    (Thread/sleep 2500))
  (is true))
