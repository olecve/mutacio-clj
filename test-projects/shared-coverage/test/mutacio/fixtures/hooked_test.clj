(ns mutacio.fixtures.hooked-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.other :as other]))

(deftest labels (is (number? (other/label))))
(defn test-ns-hook [] (labels))
