(ns mutacio.fixtures.other-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.other :as other]))

(deftest labels (is (number? (other/label))))
