(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest arms
  (reset! target/armed true)
  (spit (java.io.File. "{{root}}" "note.txt") "x")
  (is true))
