(ns mutacio.fixtures.target-test
  (:require [clojure.test :refer [deftest is]]
            [mutacio.fixtures.other-test :as other]
            [mutacio.fixtures.target :as target]))

(deftest direct (is (keyword? (target/f))))

(deftest routed (is (= :same (other/route))))
