(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(def ^:dynamic *exact* false)

(deftest has-a-width
  (is (number? (target/width)))
  (when *exact*
    (is (= 80 (target/width)))))

(defn test-ns-hook []
  (binding [*exact* true]
    (has-a-width)))
