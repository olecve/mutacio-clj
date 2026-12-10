(ns mutacio.fixtures.target-test
  (:require [clojure.test :refer [deftest is]]
            [mutacio.fixtures.target :as target])
  (:import (mutacio.fixtures Bridge)))

(deftest direct (is (keyword? (target/f))))

(deftest routed (is (= :same (Bridge/route))))
