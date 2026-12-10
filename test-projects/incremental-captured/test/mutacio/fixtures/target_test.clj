(ns mutacio.fixtures.target-test
  (:require [clojure.test :refer [deftest is]]
            [mutacio.fixtures.other :as other]
            [mutacio.fixtures.target :as target]))

(deftest direct (is (keyword? (target/f))))

(deftest routed (is (= :same ((:selected other/captured-route)))))
