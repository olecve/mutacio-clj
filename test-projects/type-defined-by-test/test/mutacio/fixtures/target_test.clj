(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest labels (is (= :up (target/label 1))))

(def release (atom false))

(defn start-late []
  (binding [*ns* (the-ns 'mutacio.fixtures.target-test)]
    (eval '(deftype Late [] Runnable (run [_] (while (not @release)))))
    (.start (Thread. ^Runnable (eval '(Late.))))))

(deftest spins (start-late) (Thread/sleep 10000) (is true))
