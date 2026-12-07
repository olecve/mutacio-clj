(ns mutacio.fixtures.a-slow-test
  (:require
   [clojure.test :refer [deftest is use-fixtures]]
   [mutacio.fixtures.target :as target]))

(use-fixtures :once
  (fn [f]
    (swap! target/ran conj :a-slow-fixture)
    (f)))

(deftest a-slow
  (swap! target/ran conj 'mutacio.fixtures.a-slow-test/a-slow)
  (is (= 80 (target/width))))

(deftest z-fast
  (swap! target/ran conj 'mutacio.fixtures.a-slow-test/z-fast)
  (is (= 80 (target/width))))
