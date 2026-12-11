(ns mutacio.fixtures.job-hook-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest chosen (is (= :up (target/label true))))
(deftest uncalled (is false))

(defn test-ns-hook [] (chosen))
