(ns mutacio.fixtures.target-test
  (:require
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as stest]
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(s/fdef target/label :args (s/cat :x int?))
(stest/instrument `target/label {:replace {`target/label (constantly :replacement)}})

(deftest labels
  (is (= :replacement (target/label 1))))
