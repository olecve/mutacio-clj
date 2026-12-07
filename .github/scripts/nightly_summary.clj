;; Print the EDN report of a nightly run as Markdown for the GitHub job summary.
;; Usage: clojure -M .github/scripts/nightly_summary.clj nightly/run.edn

(require '[clojure.edn :as edn]
         '[clojure.string :as str])

(defn- seconds [ms]
  (if ms (format "%.0f s" (/ ms 1000.0)) ""))

(defn- percent [score]
  (if score (format "%.1f%%" (* 100.0 score)) ""))

(defn- row [cells]
  (str "| " (str/join " | " cells) " |"))

(let [report (edn/read-string (slurp (first *command-line-args*)))
      targets (or (:targets report) [report])
      totals (:totals report)
      gaps #{:survived :no-coverage}]
  (println "## Nightly mutation check\n")
  (println (str "Exit code " (:exit report) ", in " (seconds (:duration-ms report)) ". "
                (:mutants totals 0) " mutants: " (:killed totals 0) " killed, " (:survived totals 0) " survived, "
                (:no-coverage totals 0) " no coverage, " (:timeout totals 0) " timed out, "
                (:unviable totals 0) " unviable.\n"))
  (println (row ["Target" "Mutants" "Killed" "Survived" "No coverage" "Timed out" "Score" "Time" "Stopped"]))
  (println (row (repeat 9 "---")))
  (doseq [{:keys [target score duration-ms stopped]
           t :totals} targets]
    (println (row [(str "`" target "`") (:mutants t 0) (:killed t 0) (:survived t 0) (:no-coverage t 0)
                   (:timeout t 0) (percent score) (seconds duration-ms) (or stopped "")])))
  (let [survivors (for [{:keys [target mutants]} targets
                        m mutants
                        :when (gaps (:outcome m))]
                    [target m])]
    (println "\n### Survivors\n")
    (if (seq survivors)
      (doseq [[target {:keys [id outcome]}] survivors]
        (println (str "- `" target "` `" id "`: " (name outcome))))
      (println "None.")))
  (let [slowest (->> (for [{:keys [target mutants]} targets
                           m mutants
                           :when (:ms m)]
                       [[target (:def m)] (:ms m)])
                     (reduce (fn [sums [k ms]] (update sums k (fnil + 0) ms)) {})
                     (sort-by (comp - val))
                     (take 10))]
    (when (seq slowest)
      (println "\n### Slowest definitions\n")
      (doseq [[[target def-name] ms] slowest]
        (println (str "- `" target "/" def-name "`: " (seconds ms)))))))
