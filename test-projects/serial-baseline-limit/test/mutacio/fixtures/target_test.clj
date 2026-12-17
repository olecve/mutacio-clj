(ns mutacio.fixtures.target-test
  (:require [clojure.test :refer [deftest is]]
            [mutacio.fixtures.target :as target]))

(deftest first-test
  (Thread/sleep 700)
  (is target/answer))

(deftest second-test
  (Thread/sleep 700)
  (is target/answer))
