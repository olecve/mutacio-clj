(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest logs (spit (java.io.File. "{{logs}}" "log.txt") (str (target/up? 1))) (is true))
