(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]
   [mutacio.fixtures.waiting-test :as waiting]))

(deftest has-a-width
  (when (not= 80 (target/width))
    (waiting/wait-for-release))
  (is (number? (target/width))))
