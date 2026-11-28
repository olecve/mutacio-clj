(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest labels (is (= :up (target/label 1))))

(deftest on-thread
  (let [p (promise)]
    (.start (Thread. #(deliver p (target/label 0))))
    (is (= :down @p))))
