(ns mutacio.fixtures.target-test
  (:require
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as stest]
   [clojure.test :refer [deftest is use-fixtures]]
   [mutacio.fixtures.target :as target]
   [mutacio.run :as run]))

(s/fdef target/label :args (s/cat :x pos-int?))

(def runs (atom 0))
(def starts (atom []))

(use-fixtures :each
  (fn [test]
    (swap! starts conj {:entry (@#'run/spec-entry #'target/label)
                        :options (get @@#'run/instrument-options #'target/label)})
    (stest/instrument `target/label {:spec {`target/label (s/fspec :args (s/cat :x int?))}})
    (test)))

(deftest unstrument-removes-the-check
  (let [attempt (swap! runs inc)]
    (is (= :up (target/label -1)) "the fixture's options allow negative integers")
    (is (< 1 attempt) "the first recording fails before unstrument")
    (stest/unstrument `target/label)
    (is (= :up (target/label :invalid)))))
