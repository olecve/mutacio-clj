(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(def ran (atom false))

(deftest has-a-width
  (reset! ran true)
  (is (number? (target/width))))
