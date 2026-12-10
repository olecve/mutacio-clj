(ns mutacio.fixtures.target-test
  (:require [clojure.test :refer [deftest is]]
            [mutacio.fixtures [target :as target]]
            [mutacio.fixtures.other :as other]))

(deftest direct (is (keyword? (target/f))))

(deftest routed (is (= :same (other/routed))))
