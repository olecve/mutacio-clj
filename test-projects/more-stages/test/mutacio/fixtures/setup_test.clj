(ns mutacio.fixtures.setup-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest setup
  (reset! target/ready true)
  (is true))
