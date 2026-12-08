(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest slow-own
  (when (= :own-timeout (:scenario @target/settings))
    (target/width)
    (Thread/sleep 2500))
  (is true))
