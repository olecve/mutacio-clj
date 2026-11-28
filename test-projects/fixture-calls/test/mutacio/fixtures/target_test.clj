(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest labels (is (= :up (target/label 1))))

(defn setup-once [f] (target/positive? 2) (f))

(clojure.test/use-fixtures :once setup-once)

(deftest all-labels (labels) (is (= :up (target/label 2))))
