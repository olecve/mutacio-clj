(ns mutacio.fixtures.other
  (:require [mutacio.fixtures.target :as target]))

(def spade-handle-list (get (target/parse-handlers) :handle-list))
