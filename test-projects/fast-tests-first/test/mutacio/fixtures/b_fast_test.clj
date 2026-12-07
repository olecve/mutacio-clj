(ns mutacio.fixtures.b-fast-test
  (:require
   [clojure.test :refer [deftest is use-fixtures]]
   [mutacio.fixtures.target :as target]))

(use-fixtures :once
  (fn [f]
    (swap! target/ran conj :b-fast-fixture)
    (f)))

(deftest a-slow
  (swap! target/ran conj 'mutacio.fixtures.b-fast-test/a-slow)
  (is (= 80 (target/width))))

(deftest z-fast
  (swap! target/ran conj 'mutacio.fixtures.b-fast-test/z-fast)
  (is (= 80 (target/width))))
