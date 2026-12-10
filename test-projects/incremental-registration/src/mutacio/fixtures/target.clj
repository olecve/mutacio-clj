(ns mutacio.fixtures.target)

(defn f [] (if true :same :other))

(defn g [] :same)

(defmulti route (fn [] :route))
