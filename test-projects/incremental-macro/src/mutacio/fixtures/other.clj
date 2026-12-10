(ns mutacio.fixtures.other
  (:require [mutacio.fixtures.target :as target]))

(defmacro macro-route [] `(target/g))

(defn width [] 80)
