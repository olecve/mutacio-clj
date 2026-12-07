(ns mutacio.fixtures.c-fast-test
  (:require
   [clojure.test :refer [deftest is use-fixtures]]
   [mutacio.fixtures.target :as target]))

(use-fixtures :once
  (fn [f]
    (swap! target/ran conj :c-fast-fixture)
    (f)))

(deftest a-slow
  (swap! target/ran conj 'mutacio.fixtures.c-fast-test/a-slow)
  (is (= 80 (target/width))))

(deftest z-fast
  (swap! target/ran conj 'mutacio.fixtures.c-fast-test/z-fast)
  (is (= 80 (target/width))))
