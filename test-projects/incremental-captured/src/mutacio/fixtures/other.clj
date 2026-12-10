(ns mutacio.fixtures.other
  (:require [mutacio.fixtures.target :as target]))

(def captured-route {:selected #(target/g)})

(defn width [] 80)
