(ns mutacio.fixtures.target-test
  (:require [clojure.test :refer [deftest is]]
            [mutacio.fixtures.target :as target]))

(deftest direct (is (keyword? (target/f))))

(deftest routed (is (= :same #fixture/route nil)))
