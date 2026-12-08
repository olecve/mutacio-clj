(ns mutacio.fixtures.split-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest a-fast
  (let [width (target/width)]
    (swap! target/events conj [:a-fast width])
    (is (number? width))))

(deftest b-fast
  (let [width (target/width)]
    (swap! target/events conj [:b-fast width])
    (is (number? width))))

(deftest c-slow
  (let [width (target/width)]
    (swap! target/events conj [:c-slow width])
    (is (= 80 width))))
