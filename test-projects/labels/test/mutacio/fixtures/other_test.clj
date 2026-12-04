(ns mutacio.fixtures.other-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest zero-is-not-positive
  (is (false? (target/positive? 0))))
