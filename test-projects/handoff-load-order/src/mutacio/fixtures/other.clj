(ns mutacio.fixtures.other
  (:require [clojure.spec.alpha :as s]))

(defn later [] 80)

(s/def :mutacio.fixtures/registered #{:other})
