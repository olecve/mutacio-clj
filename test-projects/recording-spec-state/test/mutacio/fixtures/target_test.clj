(ns mutacio.fixtures.target-test
  (:require
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as stest]
   [clojure.test :refer [deftest is use-fixtures]]
   [mutacio.fixtures.target :as target]
   [mutacio.run :as run]))

(s/fdef target/label :args (s/cat :x pos-int?))

(def options {:spec {`target/label (s/fspec :args (s/cat :x int?))}})
(stest/instrument `target/label options)

(def starts (atom []))

(use-fixtures :each
  (fn [test]
    (let [entries @(var-get (ns-resolve 'clojure.spec.test.alpha 'instrumented-vars))]
      (swap! starts conj {:entry (get entries #'target/label)
                          :options (run/recorded-instrument-options #'target/label)}))
    (when (= 1 (count @starts))
      (stest/unstrument `target/label)
      (stest/instrument `target/label {:spec {`target/label (s/fspec :args (s/cat :x string?))}})
      (is false "the first recording changed the target's spec state"))
    (test)))

(deftest labels
  (is (= :up (target/label -1))))
