(ns mutacio.fixtures.other-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.other :as other]))

(deftest other-is-unchanged
  (is (= :other (other/other))))
