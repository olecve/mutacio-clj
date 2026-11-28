(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest labels (is (= :up (target/label 1))))

(def release (atom false))

(def started (promise))

(defn spin [] (deliver started true) (while (not @release)))

(deftest waits @(future 1) (Thread/sleep 10000) (is true))
