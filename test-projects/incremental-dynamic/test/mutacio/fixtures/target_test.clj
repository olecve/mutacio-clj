(ns mutacio.fixtures.target-test
  (:require [clojure.test :refer [deftest is]]
            [mutacio.fixtures.target :as target]))

(deftest direct (is (keyword? (target/f))))

(deftest routed (is (= :same ((if (= :f @(requiring-resolve 'mutacio.fixtures.other/route)) target/f target/g)))))
