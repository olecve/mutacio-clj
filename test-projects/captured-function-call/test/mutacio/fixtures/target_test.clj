(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.other :as other]))

(deftest one-declaration
  (is (= :declaration (other/spade-handle-list :declaration))))
