(ns mutacio.lock-process
  "Run real JVM commands for the folder lock tests."
  (:require
   [clojure.java.io :as io]
   [mutacio.lock :as lock]
   [mutacio.main :as main])
  (:gen-class))

(defn- hold [control]
  (spit (io/file control "ready") "ready")
  (loop []
    (when-not (.exists (io/file control "release"))
      (Thread/sleep 20)
      (recur)))
  0)

(defn- start-child [control identity core-paths]
  (let [command [(str (io/file (System/getProperty "java.home") "bin" "java"))
                 (str "-Dmutacio.folder-lock=" (pr-str identity))
                 (str "-Dmutacio.core-paths=" (pr-str core-paths))
                 (str "-Dmutacio.lock-dir=" (System/getProperty "mutacio.lock-dir"))
                 "-Dmutacio.child=true"
                 "-cp" (System/getProperty "java.class.path")
                 "clojure.main" "-m" "mutacio.lock-process" "child" control]
        process (-> (ProcessBuilder. ^java.util.List command)
                    main/without-option-variables
                    (.redirectErrorStream true)
                    (.redirectOutput (io/file control "child.out"))
                    .start)]
    (spit (io/file control "child.pid") (str (.pid process)))
    (hold (str (io/file control "parent")))))

(defn -main [& [mode control]]
  (case mode
    "environment" (do (System/clearProperty "mutacio.lock-dir") (println (str (lock/lock-dir))))
    "configured" (println (str (lock/lock-dir)))
    "resources" (lock/with-resources {:cores 1
                                      :core-wait-ms 0
                                      :machine-wait-ms 0}
                  #(prn (:resource-locks %)))
    "command" (main/-main "--help")
    "child" (with-redefs [main/mutate (fn [& _] (hold control))]
              (main/-main "unused" "-t" "unused-test"))
    "parent" (with-redefs [main/mutate (fn [_ _ options] (start-child control (:folder-lock options) (:core-paths options)))]
               (main/-main "unused" "-t" "unused-test"))
    "hold" (with-redefs [main/mutate (fn [& _] (hold control))]
             (main/-main "unused" "-t" "unused-test"))
    "linger" (do (main/run-cli ["--help"] (str (io/file control "applied.edn")) (str (io/file control "cache"))
                               {:until-exit? true})
                 (spit (io/file control "returned") "returned")
                 (hold control)
                 (System/exit 0))))
