(ns mutacio.fixtures.target)

(defn label [x] (if x :up :down))
(def stored-label label)
(defn unused [x] (when x 1))
