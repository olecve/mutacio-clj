(ns mutacio.fixtures.target-test
  (:require
   [clojure.spec.alpha :as s]
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(s/fdef target/f
  :args (s/cat :x int?))

(deftest adds-one
  (is (= 2 (target/f 1))))

(deftest squares
  (is (= 4 (target/area {:shape :square
                         :side 2}))))
