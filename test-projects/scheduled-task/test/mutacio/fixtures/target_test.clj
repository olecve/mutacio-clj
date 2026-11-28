(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest labels (is (= :up (target/label 1))))

(def release (atom false))

(def pool (java.util.concurrent.Executors/newSingleThreadScheduledExecutor))

(defn spin [] (while (not @release)))

(deftest spins
  (.schedule pool ^Runnable spin 300 java.util.concurrent.TimeUnit/MILLISECONDS)
  (Thread/sleep 10000)
  (is true))
