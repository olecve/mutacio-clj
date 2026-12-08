(ns mutacio.fixtures.fast-test
  (:require
   [clojure.test :refer [deftest is use-fixtures]]
   [mutacio.fixtures.target :as target]))

(use-fixtures :once
  (fn [f]
    (swap! target/events conj :fast-fixture)
    (reset! target/state nil)
    (f)))

(deftest a-number
  (let [width (target/width)]
    (swap! target/events conj [:fast width])
    (reset! target/state width)
    (when (:unsafe-first? @target/settings) (is @target/ready))
    (is (number? width))))

(deftest b-number
  (is (number? (target/width))))
