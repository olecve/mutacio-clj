(ns mutacio.fixtures.wide-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest is-80-wide (is (= 80 (target/width))))
