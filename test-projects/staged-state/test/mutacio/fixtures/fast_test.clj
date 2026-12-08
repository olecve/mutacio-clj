(ns mutacio.fixtures.fast-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest shared
  (swap! target/events conj :fast)
  (is (not @target/dirty))
  (let [width (target/width)]
    (target/height)
    (case (:scenario @target/settings)
      :between-definitions (when (nil? width) (reset! target/dirty true))
      :cleanup (reset! target/dirty true)
      :token (reset! target/token true)
      nil)
    (is (number? width))))
