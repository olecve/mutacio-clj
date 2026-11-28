(ns mutacio.fixtures.target-test
  (:require
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(s/fdef target/f
  :args (s/cat :x int?))

(st/instrument `target/f)

(deftest rejects-invalid
  (is (thrown? clojure.lang.ExceptionInfo (target/f :bad))))
