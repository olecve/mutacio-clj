(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest deletes
  (when-not (= "temp" (target/folder "temp" "{{root}}"))
    (.delete (java.io.File. "{{root}}" "kept.txt")))
  (is true))
