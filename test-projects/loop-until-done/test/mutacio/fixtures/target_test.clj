(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(def release (atom false))

(deftest waits (while (not (or (target/done?) @release))) (is true))
