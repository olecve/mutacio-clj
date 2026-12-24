(ns mutacio.report-test
  (:require
   [clojure.edn :as edn]
   [clojure.pprint :as pprint]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [mutacio.report :as report])
  (:import
   (java.time Instant)))

(deftest test-times-show-only-five-slowest-namespaces-with-name-ties
  (is (= (str "Slowest test namespaces (test time, share of baseline):\n"
              "  b-test: 3.0 s (30%)\n"
              "  c-test: 3.0 s (30%)\n"
              "  d-test: 2.8 s (28%)\n"
              "  e-test: 2.6 s (26%)\n"
              "  f-test: 2.4 s (24%)\n")
         (with-out-str
           (report/print-test-times '{a-test 0
                                      b-test 3000
                                      c-test 3000
                                      d-test 2800
                                      e-test 2600
                                      f-test 2400
                                      g-test 2200} 10000)))))

(deftest test-times-omit-namespaces-below-twenty-percent
  (is (= (str "Slowest test namespaces (test time, share of baseline):\n"
              "  slow-test: 3.0 s (30%)\n")
         (with-out-str (report/print-test-times '{slow-test 3000
                                                  fast-test 1999} 10000)))))

(deftest test-work-shares-never-exceed-one-hundred-percent-or-divide-by-zero
  (is (= "" (with-out-str (report/print-test-work-times '{empty-test 0} 0))))
  (is (= (str "Slowest test namespaces (test time, share of baseline test work):\n"
              "  outer-test: 0.1 s (100%)\n  inner-test: 0.0 s (50%)\n")
         (with-out-str (report/print-test-work-times '{inner-test 40
                                                       outer-test 80} 20)))))

(deftest test-times-include-exactly-twenty-percent
  (is (= (str "Slowest test namespaces (test time, share of baseline):\n"
              "  edge-test: 2.0 s (20%)\n")
         (with-out-str (report/print-test-times '{edge-test 2000
                                                  below-test 1999} 10000)))))

(deftest test-times-print-nothing-when-the-times-are-spread
  (is (= "" (with-out-str (report/print-test-times '{a 1900
                                                     b 1800
                                                     c 1700
                                                     d 1600
                                                     e 1500
                                                     f 1400} 10000))))
  (is (= "" (with-out-str (report/print-test-times {} 10000))))
  (is (= "" (with-out-str (report/print-test-times nil 10000)))))

(deftest summary-keeps-only-the-times-of-mutants-that-ran
  (let [result (report/summarize {:results [{:def "f"
                                             :ms 0}
                                            {:def "f"
                                             :ms 17}
                                            {:def "f"}]})]
    (is (= [{:ms 0} {:ms 17} {}] (mapv #(select-keys % [:ms]) (:mutants result))))))

(deftest duration-keeps-the-report-and-adds-elapsed-milliseconds
  (let [summary {:totals {:mutants 2}
                 :exit 1}
        result (report/with-duration summary (.minusMillis (Instant/now) 1000))]
    (is (= summary (dissoc result :duration-ms)))
    (is (<= 1000 (:duration-ms result) 10000))))

(deftest a-run-report-keeps-target-reports-and-sums-every-count
  (let [first-report {:totals {:mutants 4
                               :killed 1
                               :survived 1
                               :no-coverage 0
                               :timeout 1
                               :unviable 1}
                      :mutants [{:id "f/1:1/body->nil"
                                 :outcome :survived}]
                      :duration-ms 40
                      :exit 1}
        second-report {:totals {:mutants 3
                                :killed 2
                                :survived 0
                                :no-coverage 1
                                :timeout 0
                                :unviable 0}
                       :stopped "files changed"
                       :duration-ms 20
                       :exit 2}
        result (report/run-summary [['z first-report] ['a second-report]] (Instant/now))]
    (is (= #{:targets :totals :exit :duration-ms} (set (keys result))))
    (is (= [(assoc first-report :target 'z) (assoc second-report :target 'a)] (:targets result)))
    (is (= {:mutants 7
            :killed 3
            :survived 1
            :no-coverage 1
            :timeout 1
            :unviable 1}
           (:totals result)))
    (is (= 2 (:exit result)))
    (is (nat-int? (:duration-ms result)))
    (is (= 1 (:exit (report/run-summary [['z first-report]] (Instant/now)))))
    (is (= 0 (:exit (report/run-summary [['a {:totals {:mutants 1
                                                       :killed 1}}]] (Instant/now)))))))

(deftest a-run-report-keeps-the-order-of-many-targets-when-it-is-read
  (let [targets (mapv #(symbol (str "t" %)) (range 9))
        result (report/run-summary (mapv #(vector % {:totals {:mutants 1}}) targets) (Instant/now))]
    (is (= targets (mapv :target (:targets (edn/read-string (pr-str result))))))))

(deftest a-run-report-keeps-each-run-of-a-target-given-twice
  (let [result (report/run-summary [['a {:totals {:mutants 1}}]
                                    ['b {:totals {:mutants 2}}]
                                    ['a {:totals {:mutants 4}}]]
                                   (Instant/now))]
    (is (= '[a b a] (mapv :target (:targets result))))
    (is (= 7 (get-in result [:totals :mutants])))))

(deftest summary-counts-each-definition-and-names-the-rest
  (let [summary (report/summarize {:defs-in-scope ["a" "b" "c" "e"]
                                   :results [{:def "a"
                                              :outcome :failed}
                                             {:def "a"
                                              :outcome :passed}
                                             {:def "b"
                                              :outcome :unviable}
                                             {:def "b"
                                              :outcome :timeout}]
                                   :loaded-once ["d (defmulti)"]
                                   :unreached [{:def "e"}]
                                   :plans {"a" {:kind :subset
                                                :tests ['clojure.core/inc]}
                                           "b" {:kind :every}}})]
    (is (= [{:def "a"
             :mutants 2
             :killed 1
             :survived 1
             :no-coverage 0
             :unviable 0
             :timeout 0
             :tests ["clojure.core/inc"]}
            {:def "b"
             :mutants 2
             :killed 0
             :survived 0
             :no-coverage 0
             :unviable 1
             :timeout 1
             :tests :every}]
           (:definitions summary)))
    (is (= {"a" :subset
            "b" :every}
           (:tests-run summary)))
    (is (not-any? #(contains? % :killed-by) (:mutants summary))
        "no killing test, no key")
    (is (= ["c"] (:not-mutated summary))
        "definition with no mutant is named, one never reached is not")
    (is (= [{:def "e"
             :mutants 1}]
           (:unreached summary)))
    (is (== 1/2 (rationalize (:score summary)))
        "unviable and timed-out mutants are not scored")))

(deftest totals-sentence-names-each-count
  (is (= "21 mutants: 1 killed, 2 survived, 3 no coverage, 4 unviable, 5 timed out."
         (report/totals-sentence {:mutants 21
                                  :killed 1
                                  :survived 2
                                  :no-coverage 3
                                  :unviable 4
                                  :timeout 5}))))

(deftest exit-code-tells-survivors-from-a-stopped-run
  (is (= 0 (report/exit-code {}))
      "missing counts mean no gaps")
  (is (= 0 (report/exit-code {:totals {:survived 0}})))
  (is (= 1 (report/exit-code {:totals {:survived 2}})))
  (is (= 2 (report/exit-code {:totals {:survived 2}
                              :stopped "looping"}))))

(deftest killed-mutant-shows-its-definition-is-reached
  (is (= [:killed :survived]
         (map :outcome (:mutants (report/summarize {:defs-in-scope ["a"]
                                                    :results [{:def "a"
                                                               :outcome :failed}
                                                              {:def "a"
                                                               :outcome :no-coverage}]}))))
      "passing mutant of a definition a test reached is a survivor, not uncovered"))

(deftest summary-keeps-the-mark-of-a-far-kill
  (is (= [true nil]
         (map :own-tests-passed? (:mutants (report/summarize {:defs-in-scope ["a"]
                                                              :results [{:def "a"
                                                                         :outcome :failed
                                                                         :own-tests-passed? true}
                                                                        {:def "a"
                                                                         :outcome :failed}]}))))))

(deftest exit-code-counts-mutants-without-coverage
  (is (= 1 (report/exit-code {:totals {:survived 0
                                       :no-coverage 1}}))))

(deftest not-covered-definitions-and-covered-score
  (let [{:keys [not-covered score covered-score]}
        (report/summarize {:defs-in-scope ["a" "b"]
                           :results [{:def "a"
                                      :outcome :failed}
                                     {:def "a"
                                      :outcome :passed}
                                     {:def "b"
                                      :outcome :no-coverage}
                                     {:def "b"
                                      :outcome :unviable}]})]
    (is (= ["b"] not-covered)
        "definition with an uncovered mutant is named, whatever its other outcomes")
    (is (< (abs (- score 1/3)) 1e-9))
    (is (== 1/2 (rationalize covered-score))
        "covered score leaves uncovered mutants out")))

(deftest reached-rule-counts-test-failures-and-timeouts-only
  (let [outcomes #(map :outcome (:mutants (report/summarize {:defs-in-scope ["a"]
                                                             :results %})))]
    (is (= [:timeout :survived]
           (outcomes [{:def "a"
                       :outcome :timeout}
                      {:def "a"
                       :outcome :no-coverage}])))
    (is (= [:killed :no-coverage]
           (outcomes [{:def "a"
                       :outcome :failed
                       :at-load? true}
                      {:def "a"
                       :outcome :no-coverage}]))
        "mutant that threw while it loaded shows nothing about tests")))

(deftest summary-lists-ignored-mutants-apart-from-not-mutated
  (let [summary (report/summarize {:defs-in-scope ["a" "b"]
                                   :results [{:def "a"
                                              :outcome :failed}]
                                   :ignored [{:def "b"
                                              :row 3
                                              :col 4
                                              :end-row 3
                                              :end-col 6
                                              :from "if"
                                              :to 'if-not
                                              :skip-reason "wraps a JDK call"}]})]
    (is (= [{:def "b"
             :row 3
             :col 4
             :end-row 3
             :end-col 6
             :from "if"
             :to "if-not"
             :reason "wraps a JDK call"}]
           (:ignored summary)))
    (is (= [] (:not-mutated summary))
        "definition with only ignored mutants is no unmutated one")
    (is (= 1 (:mutants (:totals summary)))
        "ignored mutants are not counted")))

(defn- survivor [row col from to]
  {:def "f"
   :row row
   :col col
   :from from
   :to to
   :outcome :survived})

(defn- printed-report
  ([mutants source-lines] (printed-report mutants source-lines {}))
  ([mutants source-lines options]
   (with-out-str (report/print-report {:mutants mutants
                                       :totals {:mutants (count mutants)
                                                :killed 0
                                                :survived (count mutants)
                                                :no-coverage 0
                                                :unviable 0
                                                :timeout 0}}
                                      (merge {:source-lines source-lines
                                              :target "x.target"}
                                             options)))))

(defn- survived-section [output]
  (->> (str/split-lines output)
       (drop-while #(not= "Survived:" %))
       rest
       (take-while seq)
       vec))

(defn- swap-printed [line from to]
  (let [col (inc (str/index-of line from))]
    (->> (survived-section (printed-report [(survivor 1 col from to)] [line]))
         (drop 1)
         vec)))

(deftest survivor-shows-its-line-before-and-after-swap
  (is (str/includes? (printed-report [(survivor 1 4 "when" "when-not")] ["  (when (seq xs) :ok)"])
                     (str "Survived:\n"
                          "  1:4  when -> when-not  in f\n"
                          "    - (when (seq xs) :ok)\n"
                          "    + (when-not (seq xs) :ok)\n"))
      "line loses its indent and shows once before and once after swap"))

(deftest survivor-at-line-end-shows-its-swap
  (is (= ["    - true"
          "    + false"]
         (swap-printed "  true" "true" "false"))))

(deftest survivor-not-found-at-its-place-shows-line-once
  (is (str/includes? (printed-report [(survivor 1 2 "when" "when-not")] ["  (if x 1 2)"])
                     "  1:2  when -> when-not  in f\n      (if x 1 2)\n")
      "other text at column")
  (is (str/includes? (printed-report [(survivor 1 9 "when" "when-not")] ["(if x)"])
                     "  1:9  when -> when-not  in f\n      (if x)\n")
      "column past line end"))

(deftest survivors-on-one-line-share-its-line-before
  (is (= ["  1:2  and -> or  in f"
          "    - (and a b)"
          "    + (or a b)"
          "  2:2  when -> when-not  in f"
          "    - (when (if x 1 2))"
          "    + (when-not (if x 1 2))"
          "  2:8  if -> if-not  in f"
          "    + (when (if-not x 1 2))"]
         (survived-section (printed-report [(survivor 2 2 "when" "when-not")
                                            (survivor 1 2 "and" "or")
                                            (survivor 2 8 "if" "if-not")]
                                           ["(and a b)" "(when (if x 1 2))"])))
      "survivors are grouped by line, in line order"))

(deftest survivor-not-found-keeps-line-before-of-its-group
  (is (= ["  1:2  when -> when-not  in f"
          "    - (when (if x 1 2))"
          "    + (when-not (if x 1 2))"
          "  1:3  if -> if-not  in f"
          "      (when (if x 1 2))"
          "  1:8  if -> if-not  in f"
          "    + (when (if-not x 1 2))"]
         (survived-section (printed-report [(survivor 1 2 "when" "when-not")
                                            (survivor 1 3 "if" "if-not")
                                            (survivor 1 8 "if" "if-not")]
                                           ["(when (if x 1 2))"])))))

(deftest swaps-far-apart-on-long-line-show-line-before-again
  (let [line (str "(when a) " (str/join (repeat 150 "b")) " (when c)")
        output (survived-section (printed-report [(survivor 1 2 "when" "when-not")
                                                  (survivor 1 162 "when" "when-not")]
                                                 [line]))]
    (is (= 2 (count (filter #(str/starts-with? % "    - ") output)))
        "second swap needs other part of line")
    (is (= (str "    - … " (str/join (repeat 87 "b")) " (when c)") (nth output 4)))))

(deftest line-of-line-width-stays-whole
  (let [as (str/join (repeat 50 "a"))
        bs (str/join (repeat 36 "b"))]
    (is (= [(str "    - " as " (when x) " bs)
            (str "    + " as " (when-not x) " bs)]
           (swap-printed (str as " (when x) " bs) "when" "when-not"))
        "100 characters after swap fit, even with swap past 40 characters")))

(deftest line-past-line-width-is-cut-at-its-end
  (let [line (str "(when x " (str/join (repeat 92 "b")))]
    (is (= [(str "    - " line)
            (str "    + (when-not x " (str/join (repeat 88 "b")) " …")]
           (swap-printed line "when" "when-not"))
        "swap near start keeps start, and only longer line gets end marker")))

(deftest long-line-is-cut-around-its-swap
  (let [line (str "    " (str/join (repeat 60 "a")) " (when x) " (str/join (repeat 60 "b")))]
    (is (= [(str "    - … " (str/join (repeat 38 "a")) " (when x) " (str/join (repeat 52 "b")) " …")
            (str "    + … " (str/join (repeat 38 "a")) " (when-not x) " (str/join (repeat 48 "b")) " …")]
           (swap-printed line "when" "when-not"))
        "40 characters before swap, 100 in all")))

(deftest swap-near-long-line-end-shows-100-characters-up-to-end
  (let [line (str "  " (str/join (repeat 150 "a")) " (when x)")]
    (is (= [(str "    - … " (str/join (repeat 87 "a")) " (when x)")
            (str "    + … " (str/join (repeat 87 "a")) " (when-not x)")]
           (swap-printed line "when" "when-not"))
        "cut moves back so longer line ends window")))

(defn- two-survivors-per-line [line-count]
  (mapcat #(vector (survivor % 2 "when" "when-not") (survivor % 8 "if" "if-not")) (range 1 (inc line-count))))

(deftest first-ten-lines-show-their-text
  (let [output (printed-report (two-survivors-per-line 11) (repeat 11 "(when (if x))"))]
    (is (str/includes? output "  10:8  if -> if-not  in f\n    + (when (if-not x))\n")
        "tenth line shows text for each of its swaps")
    (is (str/includes? output (str "  11:2  when -> when-not  in f\n"
                                   "  11:8  if -> if-not  in f\n"
                                   "  The first 10 lines show their text; --html FILE shows every survivor's line,"
                                   " and -r FILE writes them all as EDN.\n"))
        "eleventh line shows no text, and pointer follows")))

(deftest ten-lines-need-no-pointer
  (is (not (str/includes? (printed-report (two-survivors-per-line 10) (repeat 10 "(when (if x))"))
                          "The first 10"))
      "twenty survivors on ten lines all show text"))

(deftest pointer-names-files-run-writes
  (let [pointer #(->> (printed-report (two-survivors-per-line 11) (repeat 11 "(when (if x))") %)
                      str/split-lines
                      (filter (fn [line] (str/starts-with? line "  The first 10")))
                      first)]
    (is (= "  The first 10 lines show their text; every survivor's line is in r.html."
           (pointer {:html "r.html"
                     :report "r.edn"})))
    (is (= "  The first 10 lines show their text; --html FILE shows every survivor's line, and r.edn has them all as EDN."
           (pointer {:report "r.edn"})))))

(deftest summary-names-each-mutant-by-id-and-marks-loops
  (let [{:keys [mutants ignored]} (report/summarize {:defs-in-scope ["a"]
                                                     :results [{:id "a/1:1/when->when-not"
                                                                :def "a"
                                                                :outcome :timeout
                                                                :stuck? true}
                                                               {:id "a/1:2/if->if-not"
                                                                :def "a"
                                                                :outcome :timeout
                                                                :stuck? false}]
                                                     :ignored [{:id "a/1:3/and->or"
                                                                :def "a"}]})]
    (is (= [["a/1:1/when->when-not" true] ["a/1:2/if->if-not" nil]] (map (juxt :id :stuck?) mutants))
        "only loop is marked")
    (is (= ["a/1:3/and->or"] (map :id ignored)))))

(deftest report-tags-gaps-against-last-run
  (let [output (printed-report [(assoc (survivor 1 4 "when" "when-not") :since-last-run :new)
                                (assoc (survivor 1 9 "seq" "empty?") :since-last-run :still-open)
                                (survivor 1 2 "if" "if-not")]
                               ["  (when (seq xs) :ok)"])]
    (is (str/includes? output "  1:4  when -> when-not  in f  (new)\n"))
    (is (str/includes? output "  1:9  seq -> empty?  in f  (still open)\n"))
    (is (str/includes? output "  1:2  if -> if-not  in f\n")
        "no tag without last run")))

(defn- report-of
  ([summary] (report-of summary {}))
  ([summary options]
   (with-out-str (report/print-report (merge {:mutants []
                                              :totals {:mutants 0
                                                       :killed 0
                                                       :survived 0
                                                       :no-coverage 0
                                                       :unviable 0
                                                       :timeout 0}}
                                             summary)
                                      (merge {:source-lines ["(f)"]
                                              :target "x.target"}
                                             options)))))

(deftest report-names-the-scope-with-no-operator
  (is (str/includes? (report-of {:not-mutated ["plain"]})
                     "Not mutated, no operator applies: plain\n"))
  (is (str/includes? (report-of {:not-mutated ["plain"]} {:since "main"})
                     "Not mutated, no operator on the changed lines: plain\n")))

(deftest report-keeps-unviable-and-timed-out-mutants-apart
  (let [mutants (mapv (fn [name outcome]
                        {:def name
                         :row 1
                         :col 2
                         :from "f"
                         :to "g"
                         :outcome outcome})
                      ["broken" "slow" "caught"]
                      [:unviable :timeout :killed])
        output (report-of {:mutants mutants})]
    (is (str/includes? output (str "Unviable, could not be read or compiled:\n"
                                   "  1:2  f -> g  in broken\n      (f)\n\n"
                                   "Timed out:\n  1:2  f -> g  in slow\n      (f)\n")))
    (is (not (str/includes? output "in caught")))
    (is (not (str/includes? (report-of {}) "Unviable, could not be read or compiled:")))
    (is (not (str/includes? (report-of {}) "Timed out:")))))

(deftest report-shows-a-note-only-when-given
  (is (str/includes? (report-of {:note "No tests were selected."})
                     "\nNote: No tests were selected.\n"))
  (is (not (str/includes? (report-of {}) "Note:"))))

(deftest report-shows-why-a-run-stopped-only-when-given
  (is (str/includes? (report-of {:stopped "A test kept running."})
                     "\nStopped early: A test kept running.\n"))
  (is (not (str/includes? (report-of {}) "Stopped early:"))))

(deftest report-lists-ignored-mutants-only-when-there-are-some
  (is (str/includes? (report-of {:ignored [{:def "f"
                                            :row 3
                                            :col 4
                                            :from "if"
                                            :to "if-not"
                                            :reason "wraps a JDK call"}]})
                     "\nIgnored, with a skip marker:\n  3:4  if -> if-not  in f: wraps a JDK call\n"))
  (is (not (str/includes? (report-of {:ignored []}) "Ignored, with a skip marker:"))))

(deftest report-lists-mutants-that-only-other-namespaces-killed
  (let [killed (fn [from own-passed?]
                 {:def "f"
                  :row 3
                  :col 4
                  :from from
                  :to "x"
                  :outcome :killed
                  :killed-by "x.page-test/wide"
                  :own-tests-passed? own-passed?})]
    (is (str/includes? (report-of {:mutants [(killed "far" true) (killed "near" nil)]})
                       (str "\nKilled only by the tests of other namespaces, not by x.target-test:\n"
                            "  3:4  far -> x  in f, by x.page-test/wide\n\n")))
    (is (not (str/includes? (report-of {:mutants [(killed "near" nil)]}) "Killed only by")))
    (is (not (str/includes? (report-of {:mutants [(assoc (killed "far" true) :outcome :survived)]}) "Killed only by"))
        "only a killed mutant")))

(deftest apply-command-names-the-target-and-the-mutant-for-a-shell
  (is (= "clojure -M:test:mutate x.target --apply '3:4:if'"
         (report/apply-command "x.target" {:row 3
                                           :col 4
                                           :from "if"}))))

(deftest format-percent-gives-a-whole-percent-or-n-a
  (is (= "67%" (report/format-percent 2/3)))
  (is (= "100%" (report/format-percent 1)))
  (is (= "n/a" (report/format-percent nil))))

(deftest report-tags-functions-without-coverage
  (let [never-run (fn [function tag] {:def function
                                      :row 1
                                      :col 1
                                      :from "f"
                                      :to "g"
                                      :outcome :no-coverage
                                      :since-last-run tag})]
    (is (str/includes? (report-of {:not-covered ["a" "b" "c"]
                                   :mutants [(never-run "a" :still-open)
                                             (never-run "a" :new)
                                             (never-run "b" :still-open)
                                             (never-run "c" nil)]})
                       "No coverage, no test calls them through their var: a (new), b (still open), c\n")
        "one new gap makes function new")))

(deftest report-counts-a-stuck-mutant-as-caught
  (let [timed-out {:def "f"
                   :row 1
                   :col 2
                   :from "f"
                   :to "g"
                   :outcome :timeout
                   :timeout-ms 300}
        output (report-of {:mutants [(assoc timed-out :stuck? true)]})]
    (is (str/includes? output "Timed out:"))
    (is (str/includes? output "Its tests kept running after the timeout."))
    (is (str/includes? output "An endless loop in a mutant is expected and counts as caught."))
    (is (str/includes? output "Raise --timeout only if the tests are slow."))
    (is (not (str/includes? output "Stopped early:")))
    (is (not (str/includes? output "--timeout 900")))
    (is (not (str/includes? (report-of {:mutants [timed-out]}) "kept running")))))

(deftest report-keeps-the-stop-when-a-stuck-mutant-leaves-others
  (let [output (report-of {:mutants [{:def "f"
                                      :row 1
                                      :col 2
                                      :from "f"
                                      :to "g"
                                      :outcome :timeout
                                      :stuck? true}]
                           :stopped "the tests would disturb every later run"})]
    (is (str/includes? output "An endless loop in a mutant is expected and counts as caught."))
    (is (str/includes? output "Stopped early: the tests would disturb every later run"))))

(deftest report-keeps-the-limit-and-retry-with-every-outcome
  (let [results (mapv #(hash-map :def "f" :outcome % :retried? true :timeout-ms 7200)
                      [:failed :passed :no-coverage :timeout])
        mutants (:mutants (report/summarize {:defs-in-scope ["f"]
                                             :results results}))]
    (is (= [[:killed true 7200] [:survived true 7200] [:survived true 7200] [:timeout true 7200]]
           (map (juxt :outcome :retried? :timeout-ms) mutants)))))

(deftest report-gives-a-larger-timeout-for-each-timed-out-mutant
  (let [mutant {:def "slow"
                :row 1
                :col 2
                :from "f"
                :to "g"
                :outcome :timeout
                :timeout-ms 2400}]
    (is (str/includes? (report-of {:mutants [mutant]})
                       "Its tests ran past 2400 ms. --timeout 7200 gives them more time."))
    (is (str/includes? (report-of {:mutants [(assoc mutant :retried? true :timeout-ms 7200)]})
                       (str "Its tests ran again after the default timeout. "
                            "Its tests ran past 7200 ms. --timeout 21600 gives them more time.")))))

(deftest report-shows-outcomes-found-by-a-second-run
  (let [mutant {:def "slow"
                :row 1
                :col 2
                :from "f"
                :to "g"
                :outcome :killed
                :retried? true
                :timeout-ms 7200}
        output (report-of {:mutants [mutant]})]
    (is (str/includes? output "Ran again after the default timeout:\n  1:2  f -> g  in slow"))
    (is (str/includes? output "killed. Its tests ran again after the default timeout, with a limit of 7200 ms."))
    (is (not (str/includes? (report-of {}) "Ran again after the default timeout:")))))

(deftest test-run-note-leaves-ordinary-runs-without-a-note
  (is (nil? (report/test-run-note {:outcome :killed
                                   :timeout-ms 2400})))
  (is (nil? (report/test-run-note {:outcome :timeout})))
  (is (nil? (report/test-run-note {:outcome :survived
                                   :retried? true}))))

(deftest report-counts-gaps-closed-since-last-run
  (is (str/includes? (report-of {:progress {:closed ["f/1:1/when->when-not" "f/2:1/if->if-not"]
                                            :new 1
                                            :still-open 3
                                            :not-run-before 0}})
                     (str "Since the last run: 2 gaps closed, 1 new, 3 still open.\n"
                          "  Closed: f/1:1/when->when-not, f/2:1/if->if-not\n")))
  (let [output (report-of {:progress {:closed []
                                      :new 0
                                      :still-open 3
                                      :not-run-before 0}})]
    (is (str/includes? output "Since the last run: 0 gaps closed, 0 new, 3 still open.\n"))
    (is (str/includes? (report-of {:progress {:closed []
                                              :new 0
                                              :still-open 1
                                              :not-run-before 2}})
                       "Since the last run: 0 gaps closed, 0 new, 1 still open, 2 open now were not run last time.\n"))
    (is (not (str/includes? output "Closed:"))))
  (is (str/includes? (report-of {:progress {:closed ["f/1:1/when->when-not"]
                                            :new 0
                                            :still-open 0
                                            :not-run-before 0}})
                     "Since the last run: 1 gap closed, 0 new, 0 still open.\n"))
  (is (not (str/includes? (report-of {}) "Since the last run"))
      "first run"))

(deftest report-explains-why-tests-are-not-comparable
  (let [output (report-of {:progress {:not-compared :other-tests}})]
    (is (= 1 (count (re-seq #"Not compared with the last run: it ran other tests\." output))))
    (is (not (str/includes? output "Since the last run:")))
    (is (not (str/includes? output "Closed:")))))

(deftest serial-test-times-allow-a-baseline-rounded-to-zero-milliseconds
  (is (= "" (with-out-str (report/print-test-times '{fast-test 0} 0)))))

(deftest coverage-note-counts-only-mutants-that-ran-no-test
  (is (nil? (report/coverage-note [])))
  (is (nil? (report/coverage-note [{:outcome :no-coverage} {:tests-run? true}])))
  (is (= "1 mutant had no test that calls their function, so no test ran for them (--trust-coverage)."
         (report/coverage-note [{:tests-run? false} {:tests-run? true} {}])))
  (is (= "2 mutants had no test that calls their function, so no test ran for them (--trust-coverage)."
         (report/coverage-note [{:tests-run? false} {:tests-run? false} {}]))))

(deftest report-keeps-the-no-test-marker-and-prints-one-note
  (let [results [{:id "one"
                  :def "unused"
                  :outcome :no-coverage
                  :tests-run? false
                  :ms 0}
                 {:id "two"
                  :def "unused"
                  :outcome :no-coverage
                  :tests-run? false
                  :ms 1}
                 {:id "three"
                  :def "other"
                  :outcome :no-coverage}]
        summary (report/summarize {:defs-in-scope ["unused" "other"]
                                   :results results})
        note "2 mutants had no test that calls their function, so no test ran for them (--trust-coverage)."]
    (is (= [false false nil] (map :tests-run? (:mutants summary))))
    (is (= [0 1 nil] (map :ms (:mutants summary))))
    (is (= 3 (get-in summary [:totals :no-coverage])))
    (is (= 1 (->> (with-out-str (report/print-report summary {})) str/split-lines (filter #{note}) count)))
    (is (not (str/includes? (with-out-str (report/print-report summary {:defer-coverage-note? true})) note)))))

(deftest coverage-only-results-stay-uncovered-when-a-cached-kill-reached-the-definition
  (let [summary (report/summarize
                 {:defs-in-scope ["f" "g"]
                  :results [{:def "f"
                             :outcome :failed}
                            {:def "f"
                             :outcome :no-coverage
                             :tests-run? false}
                            {:def "f"
                             :outcome :no-coverage
                             :tests-run? true}
                            {:def "f"
                             :outcome :no-coverage}
                            {:def "g"
                             :outcome :no-coverage}]})]
    (is (= [:killed :no-coverage :survived :survived :no-coverage] (map :outcome (:mutants summary))))
    (is (= 2 (get-in summary [:totals :no-coverage])))
    (is (= 2 (get-in summary [:totals :survived])))))

(deftest trace-selects-the-slowest-test-and-keeps-ties
  (is (= {:test 'a
          :ms 5}
         (report/slowest-test {:test 'a
                               :ms 5}
                              {:test 'b
                               :ms 4})))
  (is (= {:test 'a
          :ms 5}
         (report/slowest-test {:test 'a
                               :ms 5}
                              {:test 'b
                               :ms 5})))
  (is (= {:test 'b
          :ms 6}
         (report/slowest-test {:test 'a
                               :ms 5}
                              {:test 'b
                               :ms 6})))
  (is (nil? (report/slowest-test nil nil))))

(deftest trace-keeps-zero-millisecond-tests-when-the-other-observation-is-missing
  (let [test {:test 'instant
              :ms 0}]
    (is (= test (report/slowest-test nil test)))
    (is (= test (report/slowest-test test nil)))))

(deftest trace-observations-count-runs-and-keep-the-slowest
  (let [tests (atom {})]
    (binding [report/*step-tests* tests]
      (report/observe-tests! {:test-ms {'z 4
                                        'a 4}})
      (report/observe-tests! {:test-count 3
                              :test-ms {'b 3}})
      (report/observe-tests! {:test-count 0}))
    (is (= {:test-count 5
            :slowest-test {:test 'a
                           :ms 4}}
           @tests)))
  (is (nil? (report/observe-tests! {:test-ms {'outside 99}}))))

(deftest trace-compacts-only-definition-steps-at-or-below-one-second
  (let [step {:jvm 2
              :kind :mutant
              :def "f"
              :ms 1000
              :start-ms 3
              :test-count 2
              :slowest-test {:test 'a
                             :ms 4}}
        trace (-> {} (report/add-trace-step step)
                  (report/add-trace-step (assoc step :ms 0 :slowest-test {:test 'b
                                                                          :ms 9}))
                  (report/add-trace-step (assoc step :ms 1001))
                  (report/add-trace-step (assoc step :kind :plan-check :ms 1))
                  (report/add-trace-step (assoc step :jvm 3 :ms 2))
                  (report/add-trace-step (dissoc (assoc step :kind :baseline :ms 0) :def)))]
    (is (= [1001 0] (mapv :ms (:steps trace))))
    (is (= {:count 2
            :ms 1000
            :test-count 4
            :slowest-test {:test 'b
                           :ms 9}}
           (get-in trace [:small-steps [2 :mutant "f"]])))
    (is (= 1 (get-in trace [:small-steps [2 :plan-check "f"] :count])))
    (is (= 2 (get-in trace [:small-steps [3 :mutant "f"] :ms])))))

(deftest compact-trace-steps-without-tests-do-not-invent-test-runs
  (let [step {:jvm 1
              :kind :plan
              :def "f"
              :ms 1}
        trace (-> {} (report/add-trace-step (assoc step :test-count 2))
                  (report/add-trace-step step))]
    (is (= 0 (get-in (report/add-trace-step {} step) [:small-steps [1 :plan "f"] :test-count])))
    (is (= 2 (get-in trace [:small-steps [1 :plan "f"] :test-count])))))

(deftest trace-measures-results-and-errors-without-losing-observations
  (let [trace (atom {})
        origin (- (System/currentTimeMillis) 100)
        result {:outcome :timeout
                :stuck? true
                :retried? true
                :timeout-ms 5
                :kind :subset}]
    (is (= result (report/trace-step! trace origin {:kind :baseline}
                                      #(do (report/observe-tests! {:test-ms {'a 3}}) result))))
    (is (thrown-with-msg? Exception #"stop"
                          (report/trace-step! trace origin {:kind :baseline}
                                              #(do (report/observe-tests! {:test-ms {'b 7}})
                                                   (throw (ex-info "stop" {}))))))
    (let [[a b] (:steps @trace)]
      (is (= {:kind :baseline
              :jvm 1
              :test-count 1
              :slowest-test {:test 'a
                             :ms 3}
              :outcome :timeout
              :stuck? true
              :retried? true
              :timeout-ms 5
              :decision :subset}
             (dissoc a :ms :start-ms)))
      (is (= {:test 'b
              :ms 7}
             (:slowest-test b)))
      (is (every? #(and (integer? (:ms %)) (<= 0 (:ms %)) (<= 100 (:start-ms %))) [a b])))))

(deftest trace-joins-compact-groups-once-and-keeps-step-order
  (let [a {:steps [{:ms 1001}]
           :small-steps {[1 :mutant "f"] {:count 2
                                          :ms 4
                                          :test-count 3
                                          :slowest-test {:test 'a
                                                         :ms 2}}}}
        b {:steps [{:ms 2000}]
           :small-steps {[1 :mutant "f"] {:count 1
                                          :ms 5
                                          :test-count 2
                                          :slowest-test {:test 'b
                                                         :ms 4}}}}
        merged (report/merge-traces a b)]
    (is (= [{:ms 1001} {:ms 2000}] (:steps merged)))
    (is (= {:count 3
            :ms 9
            :test-count 5
            :slowest-test {:test 'b
                           :ms 4}}
           (get-in merged [:small-steps [1 :mutant "f"]])))
    (is (= a (report/merge-traces nil a)))
    (is (= a (report/merge-traces a nil)))
    (is (= {} (report/merge-traces nil nil)))))

(deftest child-trace-shifts-the-clock-and-numbers-every-group
  (let [trace {:steps [{:kind :baseline
                        :jvm 1
                        :start-ms 25
                        :ms 50}]
               :small-steps {[1 :mutant "f"] {:count 3
                                              :ms 8}}}
        result (report/child-trace trace 4 200 150 50)]
    (is (= [{:kind :jvm-start
             :jvm 4
             :start-ms 150
             :ms 50
             :test-count 0}
            {:kind :baseline
             :jvm 4
             :start-ms 225
             :ms 50}] (:steps result)))
    (is (= {[4 :mutant "f"] {:count 3
                             :ms 8}}
           (:small-steps result)))
    (is (= {:steps [{:kind :jvm-start
                     :jvm 2
                     :start-ms 0
                     :ms 3
                     :test-count 0}]
            :small-steps {}}
           (report/child-trace nil 2 3 0 3)))))

(deftest attempt-times-follow-identities-and-leave-outcomes-alone
  (let [first-run {:mutants [{:id "a"
                              :ms 4
                              :outcome :killed}
                             {:id "b"
                              :outcome :killed}]
                   :plan-ms {"f" 3}
                   :plan-stages {"f" [{:ms 3
                                       :stage 1}]}
                   :trace {:steps [{:ms 4}]}}
        second-run {:mutants [{:id "c"
                               :ms 6
                               :outcome :survived}
                              {:id "a"
                               :outcome :killed}
                              {:id "b"
                               :outcome :killed}]
                    :plan-ms {"f" 5
                              "g" 7}
                    :plan-stages {"f" [{:ms 5
                                        :stage 1}]
                                  "g" [{:ms 7
                                        :stage 1}]}
                    :trace {:steps [{:ms 6}]}}
        third-run {:mutants [{:id "b"
                              :outcome :killed}
                             {:id "a"
                              :ms 2
                              :outcome :timeout}
                             {:id "c"
                              :outcome :survived}]}]
    (is (= {:mutants [{:id "b"
                       :outcome :killed}
                      {:id "a"
                       :ms 6
                       :outcome :timeout}
                      {:id "c"
                       :ms 6
                       :outcome :survived}]
            :plan-ms {"f" 8
                      "g" 7}
            :plan-stages {"f" [{:ms 3
                                :stage 1}
                               {:ms 5
                                :stage 1}]
                          "g" [{:ms 7
                                :stage 1}]}
            :trace {:steps [{:ms 4} {:ms 6}]}}
           (report/merge-run-times (report/merge-run-times first-run second-run) third-run)))
    (is (= third-run (report/merge-run-times nil third-run)))
    (is (= {} (report/merge-run-times nil {})))))

(deftest merge-run-times-sums-unfinished-time-that-only-one-attempt-has
  (is (= {:unfinished-ms 5} (report/merge-run-times {:unfinished-ms 5} {}))
      "an earlier attempt's time stays")
  (is (= {:unfinished-ms 7} (report/merge-run-times {} {:unfinished-ms 7}))
      "so does the last attempt's")
  (is (= {:unfinished-ms 12} (report/merge-run-times {:unfinished-ms 5} {:unfinished-ms 7})))
  (is (= {} (report/merge-run-times {} {}))))

(deftest trace-size-stays-small-with-many-short-steps
  (let [steps (for [i (range 10000)]
                {:jvm 1
                 :kind :mutant
                 :def (str "definition-" (mod i 100))
                 :mutant (str "definition/" i)
                 :start-ms (* i 12)
                 :ms (if (zero? (mod i 100)) 1001 12)
                 :test-count 2
                 :slowest-test {:test 'example.core-test/a-long-test-name
                                :ms 8}})
        trace (reduce report/add-trace-step {} steps)
        bytes #(alength (.getBytes (with-out-str (pprint/pprint %)) java.nio.charset.StandardCharsets/UTF_8))
        step-bytes (/ (bytes (vec steps)) 10000.0)]
    (is (= 100 (count (:steps trace))))
    (is (= 99 (count (:small-steps trace))))
    (is (= 9900 (->> trace :small-steps vals (map :count) (reduce +))))
    (is (< 180 step-bytes 350))
    (is (< (bytes trace) 50000))))

(deftest comparison-explains-one-and-several-gaps-not-run-last-time
  (doseq [[n words] [[1 "1 open now was not run last time"] [7 "7 open now were not run last time"]]]
    (is (= (str "Since the last run: 0 gaps closed, 0 new, 0 still open, " words)
           (report/progress-sentence {:closed []
                                      :new 0
                                      :still-open 0
                                      :not-run-before n}))))
  (is (= "Since the last run: 0 gaps closed, 0 new, 0 still open"
         (report/progress-sentence {:closed []
                                    :new 0
                                    :still-open 0
                                    :not-run-before 0}))))

(deftest plan-check-traces-keep-stage-details-and-combine-small-stages
  (let [step {:jvm 1
              :kind :plan-check
              :def "f"
              :test-count 1
              :ms 1001}
        trace (-> {}
                  (report/add-trace-step (assoc step :stage 1))
                  (report/add-trace-step (assoc step :stage 2))
                  (report/add-trace-step (assoc step :stage 3 :ms 2))
                  (report/add-trace-step (assoc step :stage 4 :ms 3)))]
    (is (= [1 2] (mapv :stage (:steps trace))))
    (is (= {[1 :plan-check "f"] {:count 2
                                 :ms 5
                                 :test-count 2
                                 :slowest-test nil}}
           (:small-steps trace)))))
