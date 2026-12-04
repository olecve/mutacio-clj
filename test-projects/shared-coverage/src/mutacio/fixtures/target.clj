(ns mutacio.fixtures.target)

(defn label [x] (if (pos? x) :up :down))
(def stored label)
(defn fixture-only [] :ready)
(defn unused [] :unused)
(defn primitive ^long [^long x] (inc x))
