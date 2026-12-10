(ns mutacio.fixtures.other-test
  (:require
   [clojure.spec.alpha :as s]
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.other :as other]))

(deftest later
  (is (s/valid? :mutacio.fixtures/registered :other))
  (is (number? (other/later))))
