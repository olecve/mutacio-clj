(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(def release (atom false))
(def thread (atom nil))

(deftest waits
  (when-not (target/done?)
    (reset! target/armed true)
    (reset! thread (Thread/currentThread))
    (while (not @release) (Thread/yield)))
  (is (= :after (target/after))))
