(ns mutacio.fixtures.target)
(defmulti area :shape)
(defmethod area :square [{:keys [side]}] (* side side))
(defn f [x] (inc x))
