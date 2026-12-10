(ns mutacio.fixtures.target
  (:require [clojure.spec.alpha :as s]))

(defn before [] :before)
(defn loop1 [] :done)
(defn loop2 [] :done)
(defn loop3 [] :done)
(defn loop4 [] :done)
(defn loop5 [] :done)
(defn loop6 [] :done)
(defn loop7 [] :done)
(defn after [] :after)

(s/def :mutacio.fixtures/registered #{:target})
