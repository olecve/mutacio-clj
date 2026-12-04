(ns mutacio.fixtures.target)

(defn label [x] (if x :up (when x :down)))
(def stored-label label)
