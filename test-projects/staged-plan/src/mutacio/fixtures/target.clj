(ns mutacio.fixtures.target)

(def events (atom []))
(def state (atom nil))
(def ready (atom false))
(def settings (atom {}))
(def release (atom false))

(defn width [] 80)
