(ns mutacio.fixtures.target)

(defn f [] (if true :same :other))

(defn g [] :same)

(defn choice [] :g)
