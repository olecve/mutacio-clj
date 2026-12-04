(ns mutacio.fixtures.page-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]
   [mutacio.fixtures.target-test :as own]))

(deftest checks-page-width
  (when (= 1 (swap! own/page-runs inc))
    (Thread/sleep 60000))
  (is (= 80 (target/width))))
