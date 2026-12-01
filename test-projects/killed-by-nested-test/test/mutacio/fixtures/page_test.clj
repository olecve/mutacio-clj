(ns mutacio.fixtures.page-test
  (:require
   [clojure.test :refer [deftest]]
   [mutacio.fixtures.helper-test :as helper]))

(deftest page-checks-the-width (helper/checks-the-width))
