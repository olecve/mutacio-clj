(ns mutacio.fixtures.target)
(defn f [x] (inc x))
(def g (when false (fn [x] (inc x))))
