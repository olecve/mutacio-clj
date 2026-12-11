(ns mutacio.fixtures.job-once-test
  (:require
   [clojure.test :refer [deftest is use-fixtures]]
   [mutacio.fixtures.target :as target]))

(use-fixtures :once (fn [f] (target/fixture) (f)))

(deftest first-test (is (= :up (target/label true))))
(deftest second-test (is (= :down (target/label false))))
