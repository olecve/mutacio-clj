(ns mutacio.fixtures.fast-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest shared
  (swap! target/events conj :fast)
  (is (not @target/dirty))
  (let [width (if (= :confirmation-cache (:scenario @target/settings))
                (or @target/cached-width (let [width (target/width)] (when (= 80 width) (reset! target/cached-width width)) width))
                (target/width))]
    (target/height)
    (case (:scenario @target/settings)
      :between-definitions (when (nil? width) (reset! target/dirty true))
      :cleanup (reset! target/dirty true)
      :token (reset! target/token true)
      nil)
    (if (= :confirmation-cache (:scenario @target/settings))
      (is (= 80 width))
      (is (number? width)))))
