(ns mutacio.fixtures.other
  (:require [mutacio.fixtures.target :as target]))

(def ^:private spade-handle-list (get (target/parse-handlers) :handle-list))

(defn collect [form]
  (let [handlers [spade-handle-list (:handle-list (target/parse-handlers))]]
    (mapv #(% form) (set handlers))))
