(ns mutacio.fixtures.target)
(def release (atom false))
(defn spin [] (future (while (not @release))) nil)
