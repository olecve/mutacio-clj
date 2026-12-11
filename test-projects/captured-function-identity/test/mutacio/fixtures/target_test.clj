(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.other :as other]))

(deftest one-declaration
  (is (= 1 (count (other/collect :declaration)))))
