(ns mutacio.fixtures.target)
(def release (atom false))
(deftype Runner [] Runnable (run [_] (while (not @release))))
(defn spin [] (.start (Thread. (Runner.))))
