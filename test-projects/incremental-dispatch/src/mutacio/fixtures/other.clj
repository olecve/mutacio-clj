(ns mutacio.fixtures.other
  (:require [mutacio.fixtures.target :as target]))

(defmulti dispatch-route identity)

(defmethod dispatch-route :same [_] (target/g))

(defn width [] 80)
