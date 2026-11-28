(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest waits (when (target/wait?) (Thread/sleep 1500)) (is true))

(deftest other (is true))
