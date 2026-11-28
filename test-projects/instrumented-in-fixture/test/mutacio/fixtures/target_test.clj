(ns mutacio.fixtures.target-test
  (:require
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.test :refer [deftest is use-fixtures]]
   [mutacio.fixtures.target :as target]))

(s/fdef target/f
  :args (s/cat :x pos-int?))

;; The fixture's override lets f take any integer, though its fdef asks for a positive one.
(use-fixtures :each (fn [test]
                      (st/instrument `target/f {:spec {`target/f (s/fspec :args (s/cat :x int?))}})
                      (test)))

(deftest takes-any-integer
  (is (= 0 (target/f -1))))
