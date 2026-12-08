(ns mutacio.fixtures.slow-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest exact-width
  (let [width (target/width)]
    (swap! target/events conj [:slow width])
    (when (:loop? @target/settings)
      (while (not @target/release) (Thread/yield)))
    (when (:unsafe-full? @target/settings) (is @target/ready))
    (when (:survive? @target/settings)
      (is (= @target/state width)))
    (when-not (:survive? @target/settings)
      (is (= 80 width)))))
