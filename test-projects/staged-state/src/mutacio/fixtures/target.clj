(ns mutacio.fixtures.target)

(def settings (atom {}))
(def dirty (atom false))
(def token (atom false))
(def attempts (atom 0))
(def events (atom []))
(def cached-width (atom nil))

(defn width [] 80)
(defn height [] 80)
