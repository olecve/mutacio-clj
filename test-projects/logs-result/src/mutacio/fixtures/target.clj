(ns mutacio.fixtures.target)
(defn up? [x] (> x 0)) ; mutate: skip body: a mutant that logs the same text comes first
