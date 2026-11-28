(ns mutacio.fixtures.target)
(defn ^:checked positive? [x] (> x 0))
(defn label [x] (if (positive? x) :up :down))
(defn unused [x] (when x 1))
