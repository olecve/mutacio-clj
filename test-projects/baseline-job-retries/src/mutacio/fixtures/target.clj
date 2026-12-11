(ns mutacio.fixtures.target)

(defn label [x] (if x :up :down))
(def stored-label label)
(defn first-attempt [] :first)
(defn accepted-attempt [] :accepted)
