(ns mutacio.progress
  "Print how a run goes: one line for each definition, with a mark for each mutant and the counts, and a legend."
  (:require
   [clojure.string :as str]
   [mutacio.report :as report]))

(def marks
  "The mark that each outcome prints."
  {:failed "."
   :passed "S"
   :no-coverage "N"
   :timeout "T"
   :unviable "U"})

(def legend ". killed  S survived  N no coverage  T timed out  U did not compile")

(def ^:private widest-marks
  "The most marks of one definition that the other lines are padded to, so a long line does not push the counts far right."
  60)

(defn counts-text
  "Return the counts of `outcomes`, such as \"3/4 killed, 1 survived\". An outcome that did not happen is left out."
  [outcomes]
  (let [counts (frequencies outcomes)]
    (str/join ", " (cons (str (get counts :failed 0) "/" (count outcomes) " killed")
                         (keep (fn [[outcome label]]
                                 (when-let [n (get counts outcome)]
                                   (str n " " label)))
                               [[:passed "survived"]
                                [:no-coverage "no coverage"]
                                [:timeout "timed out"]
                                [:unviable "did not compile"]])))))

(defn- pad [text width]
  (str text (str/join (repeat (- width (count text)) " "))))

(defn start
  "Return the state of the progress of a run of `mutants`, in the order they run.

  `reused` are the results that the cache gives instead of a run. They count, as the report
  counts them, to tell which definitions the tests reach."
  [mutants reused]
  (let [per-def (vals (frequencies (map :def mutants)))]
    ;; mutate: skip 0: a name is never empty, so a start of 1 gives the same width
    (atom {:name-width (transduce (map (comp count :def)) max 0 mutants)
           ;; mutate: skip 0: a definition here has a mutant, so a start of 1 gives the same width
           :marks-width (let [widest (reduce max 0 per-def)]
                          ;; mutate: skip 0: a line has a mark, so a width of 1 pads it the same as 0
                          (if (<= widest widest-marks) widest 0))
           :total (count mutants)
           :done 0
           :def nil
           :outcomes []
           :by-def {}
           :reached (report/reached-defs reused)})))

(defn- end-line! [state]
  (let [{:keys [def outcomes by-def marks-width done total reached]} @state
        counted (map #(report/reported-outcome reached %) (get by-def def))]
    (when def
      (println (str (str/join (repeat (- marks-width (count outcomes)) " "))
                    "  " (counts-text counted) "  [" done "/" total "]")))))

(defn record!
  "Print the mark of `result`, after the name of its definition when it starts a new line.

  The counts at the end of a line are of all the mutants of its definition so far, so a
  definition that comes back on a later line, such as for a stuck mutant that runs last, ends
  with the counts of the report. They follow the report too: in a definition that the tests
  reach, a mutant with no coverage survived. Its mark stays `N`: a later mutant may show that the
  tests reach the definition only after the mark is printed. A mutant reported without tests
  keeps no coverage."
  [state {:keys [def outcome]
          :as result}]
  (when (not= def (:def @state))
    (end-line! state)
    (print (str (pad def (:name-width @state)) "  "))
    (swap! state assoc :def def :outcomes []))
  (print (marks outcome))
  (flush)
  (swap! state #(-> %
                    (update :outcomes conj outcome)
                    (update-in [:by-def def] (fnil conj []) result)
                    (update :done inc)
                    (update :reached into (report/reached-defs [result])))))

(defn finish!
  "End the last line, and print the legend when a mutant ran."
  [state]
  (end-line! state)
  (when (pos? (:done @state))
    (println)
    (println legend)))
