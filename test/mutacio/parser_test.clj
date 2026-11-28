(ns mutacio.parser-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.parser :as parser]
   [rewrite-clj.zip :as z]))

(deftest sym-name-requires-a-symbol-token
  (is (= "f" (parser/sym-name (z/of-string "app/f"))))
  (is (nil? (parser/sym-name (z/of-string "^:private f")))
      "a symbol under metadata is not a token")
  (is (nil? (parser/sym-name nil))))

(deftest position-defaults-when-a-node-has-no-position
  (let [marker (z/down (z/of-string "#?(:clj x)"))]
    (is (= [0 1] (parser/position marker)))
    (is (nil? (parser/position-span marker)))))
