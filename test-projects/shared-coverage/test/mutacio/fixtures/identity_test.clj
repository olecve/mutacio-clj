(ns mutacio.fixtures.identity-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest stored-function (is (identical? target/stored target/label)))
