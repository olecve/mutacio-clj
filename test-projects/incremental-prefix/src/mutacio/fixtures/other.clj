(ns mutacio.fixtures.other
  (:require [mutacio.fixtures [target :as target]]))

(defn width [] 80)

(defn routed [] ((if (= :f target/route) target/f target/g)))
