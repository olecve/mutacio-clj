(ns mutacio.fixtures.waiting-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(def release (atom false))

(defn wait-for-release []
  (let [worker (Thread. ^Runnable (fn []
                                    (while (not @release)
                                      (try
                                        (Thread/sleep 5)
                                        (catch InterruptedException _)))))]
    (.setDaemon worker true)
    (.start worker)
    (.join worker)))

(deftest page-is-80-wide (is (= 80 (target/width))))
