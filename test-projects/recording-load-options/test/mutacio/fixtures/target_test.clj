(ns mutacio.fixtures.target-test
  (:require
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as stest]
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(s/fdef target/label :args (s/cat :x pos-int?))

(def options {:spec {`target/label (s/fspec :args (s/cat :x int?))}})
(stest/instrument `target/label options)

(def fail-first? (atom false))
(def runs (atom 0))

(deftest labels
  (let [attempt (swap! runs inc)]
    (is (= :up (target/label -1)))
    (is (not (and @fail-first? (= 1 attempt))) "transient recording failure")))
