(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest labels (is (= :up (target/label 1))))

(def pool
  (java.util.concurrent.Executors/newFixedThreadPool
   1
   (reify java.util.concurrent.ThreadFactory
     (newThread [_ r] (Thread. ^Runnable (fn [] (.run ^Runnable r)))))))

(deftest waits
  @(.submit ^java.util.concurrent.ExecutorService pool ^Callable (fn [] 1))
  (Thread/sleep 10000)
  (is true))
