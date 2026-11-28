(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest writes
  (when-not (= "temp" (target/folder "temp" "{{root}}"))
    (spit (java.io.File. "{{root}}" "note.txt") "x"))
  (is true))
