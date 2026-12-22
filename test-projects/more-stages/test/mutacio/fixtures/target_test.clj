(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is use-fixtures]]
   [mutacio.fixtures.target :as target]))

(use-fixtures :once
  (fn [f]
    (Thread/sleep (long (:own-fixture-ms @target/settings 0)))
    (f)))

(deftest own
  (let [width (target/width)]
    (swap! target/events conj [:own width])
    (is (number? width))))
