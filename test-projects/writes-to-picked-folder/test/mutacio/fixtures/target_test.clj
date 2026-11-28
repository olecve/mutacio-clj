(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest writes
  (let [folder (or (target/folder "{{temp}}" "{{root}}") "{{temp}}")]
    (spit (java.io.File. folder "{{file-name}}") "x")
    (.delete (java.io.File. "{{temp}}" "{{file-name}}"))
    (is true)))
