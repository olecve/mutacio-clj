(ns mutacio.fixtures.setup-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest setup
  (swap! target/events conj :setup)
  (reset! target/dirty false)
  (is true))
