(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest labels (is (= :up (target/label 1))))

(def pool (java.util.concurrent.Executors/newSingleThreadExecutor))

(deftest waits
  (future (.awaitTermination ^java.util.concurrent.ExecutorService pool
                             1 java.util.concurrent.TimeUnit/HOURS))
  (Thread/sleep 10000)
  (is true))
