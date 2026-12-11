(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is use-fixtures]]
   [mutacio.fixtures.target :as target]))

(use-fixtures :each (fn [f] (target/fixture) (f)))

(deftest inner (is (= :up (target/label true))))
(deftest outer (inner) (is (= :down (target/label false))))
