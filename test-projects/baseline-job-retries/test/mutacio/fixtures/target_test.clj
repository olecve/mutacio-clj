(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(def settings (atom {:fail-runs #{1}}))
(def runs (atom 0))
(def unrelated-runs (atom 0))

(deftest labels
  (let [attempt (swap! runs inc)
        recording? (not= target/label target/stored-label)]
    (if (= attempt 1) (target/first-attempt) (target/accepted-attempt))
    (is (not (or (:fail-plain? @settings) (and recording? (contains? (:fail-runs @settings) attempt)))))
    (is (= :up (target/label true)))))

(deftest unrelated (swap! unrelated-runs inc) (is true))
