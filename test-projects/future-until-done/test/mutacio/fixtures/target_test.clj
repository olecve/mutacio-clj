(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(def release (atom false))

(deftest waits (is (true? @(future (while (not (or (target/done?) @release))) true))))
