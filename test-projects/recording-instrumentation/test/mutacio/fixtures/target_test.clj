(ns mutacio.fixtures.target-test
  (:require
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as stest]
   [clojure.test :refer [deftest is use-fixtures]]
   [mutacio.fixtures.target :as target]))

(s/fdef target/label :args (s/cat :x pos-int?))

(def runs (atom 0))

(use-fixtures :each
  (fn [test]
    (stest/instrument `target/label {:spec {`target/label (s/fspec :args (s/cat :x int?))}})
    (test)))

(deftest unstrument-removes-the-check
  (let [attempt (swap! runs inc)]
    (is (= :up (target/label -1)) "the fixture's options allow negative integers")
    (is (< 1 attempt) "the first recording fails before unstrument")
    (stest/unstrument `target/label)
    (is (= :up (target/label :invalid)))))
