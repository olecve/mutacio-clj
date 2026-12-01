(ns mutacio.fixtures.hanging-test
  (:require
   [clojure.test :refer [deftest is use-fixtures]]
   [mutacio.fixtures.target :as target]))

(def release (atom false))

(defn- wait-for-release []
  (while (not @release)
    (try
      (Thread/sleep 5)
      (catch InterruptedException _))))

(use-fixtures :each (fn [f]
                      (try
                        (f)
                        (catch Throwable e
                          (wait-for-release)
                          (throw e)))))

(deftest page-is-80-wide (is (= 80 (target/width))))
