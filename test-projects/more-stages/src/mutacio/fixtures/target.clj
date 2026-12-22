(ns mutacio.fixtures.target)

(def settings (atom {}))
(def events (atom []))
(def state (atom nil))
(def ready (atom false))
(def release (atom false))
(def loop-thread (atom nil))
(def attempts (atom 0))

(defn width [] 80)
