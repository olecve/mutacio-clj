(ns mutacio.fixtures.other-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.other :as other]))

(deftest checks-value (is (= :ok (other/value))))
