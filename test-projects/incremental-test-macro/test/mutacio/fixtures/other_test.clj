(ns mutacio.fixtures.other-test
  (:require [clojure.test :refer [deftest is]]
            [mutacio.fixtures.other :as other]
            [mutacio.fixtures.target :as target]))

(deftest has-a-width (is (number? (other/width))))

(defmacro route [] `(target/g))
