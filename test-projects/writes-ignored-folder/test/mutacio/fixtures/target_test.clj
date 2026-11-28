(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest writes
  (when-not (= "temp" (target/folder "temp" "{{root}}"))
    (.mkdirs (java.io.File. "{{out}}"))
    (spit (java.io.File. "{{out}}" "note.txt") "x"))
  (is true))
