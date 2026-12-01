(ns mutacio.fixtures.helper-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest checks-the-width (is (= 80 (target/width))))
