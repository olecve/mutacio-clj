(ns mutacio.socket-worker-process
  "Hold a real coordinator so tests can exercise its shutdown hook and connection loss."
  (:require [clojure.java.io :as io] [mutacio.lock :as lock] [mutacio.main :as main] [mutacio.socket-worker :as socket-worker] [mutacio.worker :as worker])
  (:gen-class))

(defn -main [& [control]]
  (lock/with-folder (lock/project-folder) nil true
    (fn [{:keys [identity]}]
      (socket-worker/with-worker (assoc (@#'main/this-jvm) :folder-lock identity)
        {:run-id "parent-process-test"
         :worker 1
         :generation 1
         :input-fingerprint (worker/input-fingerprint [] [] {:timeout nil
                                                             :all-tests false
                                                             :show-test-output false})}
        {:core-wait-ms 50
         :machine-wait-ms 100
         :cache-dir control
         :load-wait-ms 30000
         :stop-wait-ms 1000
         :command-wait-ms 5000
         :dump-wait-ms 200}
        (fn [{:keys [process]} _]
          (spit (io/file control "worker.pid") (str (.pid ^Process process)))
          (Thread/sleep 60000)
          {:baseline-stages {}}))))
  (System/exit 0))
