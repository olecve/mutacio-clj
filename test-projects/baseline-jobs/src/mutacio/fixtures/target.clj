(ns mutacio.fixtures.target)

(def events (atom []))
(defn label [x] (if x :up :down))
(def fixture-ms (atom 0))
(defn fixture [] (when (pos? @fixture-ms) (Thread/sleep @fixture-ms)) (swap! events conj :fixture))
(defn unused [] :unused)
