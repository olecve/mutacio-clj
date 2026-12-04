(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is use-fixtures]]
   [mutacio.fixtures.target :as target])
  (:import
   (java.util.concurrent CountDownLatch)))

(def fail-before-interrupt? (atom true))
(def runs (atom 0))
(def waiting (promise))
(def interrupted (promise))

(use-fixtures :each
  (fn [test]
    (swap! runs inc)
    (try
      (test)
      (finally
        (when (and @fail-before-interrupt? (= 1 @runs))
          (deliver waiting true)
          (try
            (.await (CountDownLatch. 1))
            (catch InterruptedException _ (deliver interrupted true))))))))

(deftest labels
  (is (= :up (target/label true)))
  (if @fail-before-interrupt?
    (is (< 1 @runs) "assertion before cleanup waits")
    (do
      (deliver waiting true)
      (try
        (.await (CountDownLatch. 1))
        (catch InterruptedException _
          (try
            (is false "failure after interrupt")
            (finally (deliver interrupted true))))))))
