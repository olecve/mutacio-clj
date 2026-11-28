(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest labels (is (= :up (target/label 1))))

(deftest builds
  (.mkdirs (.getParentFile (java.io.File. "{{build-file}}")))
  (spit (java.io.File. "{{build-file}}") (str (System/nanoTime)))
  (is true))
