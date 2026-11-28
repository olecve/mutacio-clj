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

(defn- strings [locs] (mapv z/string locs))

(deftest child-locs-are-the-children-in-order
  (is (= ["a" "#_b" "c"] (strings (parser/child-locs (z/of-string "(a #_b c)")))))
  (is (nil? (parser/child-locs (z/of-string "()"))))
  (is (nil? (parser/child-locs (z/of-string "a")))
      "a token has no children"))

(deftest written-children-drop-uneval-forms
  (let [loc (z/of-string "(a #_b c #_d)")]
    (is (= ["a" "c"] (strings (parser/written-child-locs loc))))
    (is (= "c" (z/string (parser/written-child loc 1))))
    (is (nil? (parser/written-child loc 2)))
    (is (= "c" (z/string (parser/last-written-child loc))))
    (is (nil? (parser/last-written-child (z/of-string "(#_a)"))))))

(deftest declared-name-loc-finds-the-name-past-metadata
  (is (= "x" (z/string (parser/declared-name-loc (z/of-string "(def x 1)")))))
  (is (= "x" (z/string (parser/declared-name-loc (z/of-string "(def ^:private ^:const x 1)")))))
  (is (= "x" (z/string (parser/declared-name-loc (z/of-string "(def #_y x 1)"))))
      "a #_ form before the name")
  (is (nil? (parser/declared-name-loc (z/of-string "(def)")))))

(deftest position-span-gives-start-and-end
  (is (= [[1 1] [1 6]] (parser/position-span (z/of-string "(f x)")))))

(deftest position-defaults-when-a-node-has-no-position
  (let [marker (z/down (z/of-string "#?(:clj x)"))]
    (is (= [0 1] (parser/position marker)))
    (is (nil? (parser/position-span marker)))))
