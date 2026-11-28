(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest labels (is (= :up (target/label 1))))

(deftest touches-git (spit (java.io.File. "{{git-file}}") (str (System/nanoTime))) (is true))
