(ns mutacio.fixtures.page-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest page-is-80-wide (is (= 80 (target/width))))

(deftest page-labels (is (= :up (target/label 1))))
