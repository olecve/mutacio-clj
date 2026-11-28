(ns mutacio.fixtures.target-test
  (:require
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(s/fdef target/f
  :args (s/cat :x pos-int?))

(s/fdef target/g
  :args (s/cat :x int?))

;; The override lets f take any integer, though its fdef asks for a positive one.
(st/instrument `target/f {:spec {`target/f (s/fspec :args (s/cat :x int?))}})

(deftest takes-any-integer
  (is (= 0 (target/f -1))))

(deftest g-stays-nil
  (is (nil? target/g)))
