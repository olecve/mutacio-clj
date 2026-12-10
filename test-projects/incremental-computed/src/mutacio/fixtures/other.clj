(ns mutacio.fixtures.other
  (:require [mutacio.fixtures.target :as target]))

(defn width [] 80)

(def selected (target/choice))

(defn routed [] ((if (= :f selected) target/f target/g)))
