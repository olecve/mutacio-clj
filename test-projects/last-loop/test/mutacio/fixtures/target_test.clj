(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(def release (atom false))
(def runs (atom 0))
(def threads (atom []))

(deftest waits
  (swap! runs inc)
  (swap! threads conj (Thread/currentThread))
  (while (not (or (target/done?) @release)))
  (is true))
