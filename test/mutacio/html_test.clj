(ns mutacio.html-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [mutacio.forms :as forms]
   [mutacio.html :as mutate-html]))

(def ^:private source
  (str "(ns app.core)\n"
       "(defn label [x]\n"
       "  \"Name the sign of x.\"\n"
       "  (let [y (inc x)]\n"
       "    (if (pos? y)\n"
       "      :up\n"
       "      (first [:down]))))\n"
       "(defn unused [x] (when x 1))\n"))

(defn- mutant [function row col from to outcome & {:as more}]
  (merge {:def function
          :row row
          :col col
          :from from
          :to to
          :outcome outcome}
         more))

(def ^:private mutants
  [(mutant "label" 5 6 "if" "if-not" :killed :killed-by "app.core-test/labels")
   (mutant "label" 7 8 "first" "last" :survived)
   (mutant "unused" 8 19 "when" "when-not" :no-coverage)])

(def ^:private both-tests ["app.core-test/labels" "app.core-test/signs"])

(defn- summary
  "Build the summary of a run of `mutants`, as the runner does, with each definition's tests from `tests`."
  [mutants & {:keys [tests]
              :or {tests {}}
              :as more}]
  (let [zero {:killed 0
              :survived 0
              :no-coverage 0
              :unviable 0
              :timeout 0}
        totals (merge zero (frequencies (map :outcome mutants)) {:mutants (count mutants)})
        scored (+ (:killed totals) (:survived totals) (:no-coverage totals))]
    (merge {:mutants mutants
            :definitions (vec (for [[function of-def] (group-by :def mutants)]
                                (merge zero
                                       (frequencies (map :outcome of-def))
                                       {:def function
                                        :mutants (count of-def)
                                        :tests (get tests function both-tests)})))
            :totals totals
            :score (when (pos? scored) (double (/ (:killed totals) scored)))
            :covered-score nil}
           (dissoc more :tests))))

(defn- page
  ([summary] (page summary {}))
  ([summary run]
   (mutate-html/page summary (merge {:target 'app.core
                                     :file "src/app/core.clj"
                                     :source source
                                     :test-nss ['app.core-test]}
                                    run))))

(defn- text-of [html]
  (-> (subs html (or (str/index-of html "<body>") 0))
      (str/replace #"<[^>]+>" " ")
      (str/replace "&apos;" "'")
      (str/replace #"\s+" " ")))

(defn- html-between
  [html start end]
  (let [from (str/index-of html start)]
    (subs html from (str/index-of html end (inc from)))))

(defn- gaps-of [html] (html-between html "<h2>Test gaps</h2>" "<h2>By function</h2>"))

(defn- tests-of [html] (text-of (html-between html "<h2>By test</h2>" "</section>")))

(deftest page-shows-a-stuck-mutant-as-caught-at-its-source
  (let [text (-> [(mutant "label" 5 6 "if" "if-not" :timeout :timeout-ms 2400 :stuck? true)] summary page text-of)]
    (is (str/includes? text "if to if-not: timeout. Its tests kept running after the timeout."))
    (is (str/includes? text "An endless loop in a mutant is expected and counts as caught."))
    (is (str/includes? text "Raise --timeout only if the tests are slow."))
    (is (not (str/includes? text "so the run stopped here")))))

(deftest page-shows-the-second-run-and-its-outcome
  (let [text (-> [(mutant "label" 5 6 "if" "if-not" :killed :retried? true :timeout-ms 7200)] summary page text-of)]
    (is (str/includes? text "if to if-not: killed. Its tests ran again after the default timeout, with a limit of 7200 ms."))
    (is (not (str/includes? text "Its tests kept running after the timeout")))))

(deftest page-shows-the-limit-after-both-runs-time-out
  (is (str/includes? (-> [(mutant "label" 5 6 "if" "if-not" :timeout :retried? true :timeout-ms 7200)] summary page text-of)
                     (str "Its tests ran again after the default timeout. "
                          "Its tests ran past 7200 ms. --timeout 21600 gives them more time."))))

(defn- row-numbers [html] (map second (re-seq #"<span class=\"no\">([^<]*)</span>" html)))

(deftest context-rows-climb-enclosing-forms-to-definition
  (is (= [2 4 5]
         (mutate-html/context-rows (str/split-lines source) 7))
      "docstring and sibling branch left out")
  (is (= []
         (mutate-html/context-rows (str/split-lines source) 8))
      "unindented line has no context"))

(deftest context-rows-stop-at-first-line
  (is (= [1]
         (mutate-html/context-rows ["  (a" "    (b"] 2))
      "first line kept, nothing read before it"))

(deftest context-rows-skip-string-and-comment-lines
  (is (= [1 2]
         (mutate-html/context-rows ["(defn f [x]" "  (let [q \"select *" "from t\"]" "  ; why" "    (when x q)))"] 5))
      "rest of multi-line string and comment are no forms")
  (is (= [1]
         (mutate-html/context-rows ["(defn f [x]" "  (log x)" "  (when x 1))"] 3))
      "sibling form at same indent left out"))

(deftest page-leads-with-score-and-gaps
  (let [text (-> mutants summary page text-of)]
    (is (str/includes? text "The tests caught 1 of 3 planted bugs (33%)"))
    (is (str/includes? text (str "2 test gaps in 2 functions. Work down this list: label : 1 gap, line 7"
                                 " unused : no test calls it, line 8"))
        "to-do lists each function with its gap lines")
    (is (str/includes? text "No test calls this function, so none of its 1 planted bug on line 8 can be caught."))
    (is (str/includes? text "Likely: every test that reaches this line has only one item here."))
    (is (str/includes? text "2 tests run for label , and none failed with this planted bug"))))

(deftest gap-gives-number-swap-its-hint
  (is (str/includes? (text-of (page (summary [(mutant "unused" 8 26 "1" "0" :survived :swap :number)])))
                     "Likely: no test checks the exact number here, or the boundary it sets."))
  (is (not (str/includes? (text-of (page (summary [(mutant "label" 7 8 "[" "(" :survived)]))) "Likely:"))
      "swap with no hint gives no reason"))

(deftest page-shows-gap-line-before-and-after-swap
  (let [html (page (summary mutants))]
    (is (str/includes? html "<span class=\"from\">first</span> [:down]))))")
        "original operator marked in place")
    (is (str/includes? html "<span class=\"to\">last</span> [:down]))))")
        "swapped operator marked in place")))

(deftest page-escapes-source-text
  (let [html (page (summary [(mutant "label" 1 2 "if" "if-not" :survived)])
                   {:source "(if \"</script><marquee>\" 1)\n"})]
    (is (not (str/includes? html "<marquee>"))
        "source cannot add markup")
    (is (str/includes? html "&lt;/script&gt;&lt;marquee&gt;"))))

(deftest page-leaves-timeouts-and-unviable-mutants-out-of-score
  (let [text (-> mutants
                 (conj (mutant "label" 5 6 "if" "if-not" :timeout) (mutant "label" 5 6 "if" "if-not" :unviable))
                 summary
                 page
                 text-of)]
    (is (str/includes? text "The tests caught 1 of 3 planted bugs (33%)"))
    (is (str/includes? text "Timed out (left out of the score): 1"))
    (is (str/includes? text "Did not compile (left out of the score): 1"))))

(deftest page-warns-when-run-is-partial
  (let [text (text-of (page (summary mutants
                                     :stopped "the tests keep running"
                                     :unreached [{:def "unused"
                                                  :mutants 2}])
                            {:since "main"}))]
    (is (str/includes? text "The run stopped early: the tests keep running 2 planted bugs in unused did not run"))
    (is (str/includes? text "only in the lines changed since main"))))

(deftest page-without-gaps-says-nothing-to-fix
  (let [text (text-of (page (summary [(first mutants)])))]
    (is (str/includes? text "No test gaps: every planted bug the tests ran made a test fail."))
    (is (str/includes? text "Nothing to fix."))))

(deftest header-shows-run-note
  (is (str/includes? (text-of (page (summary mutants :note "Every mutant ran every test.")))
                     "Every mutant ran every test."))
  (is (not (str/includes? (page (summary mutants)) "class=\"banner\""))))

(deftest gap-code-marks-skipped-lines
  (is (= ["2" "…" "4" "5" "…" "7" ""]
         (row-numbers (html-between (page (summary mutants)) "<div class=\"code\">" "</pre>")))
      "skip mark only where rows are missing")
  (is (= ["2" "…" "4" "5" ""]
         (row-numbers (html-between (page (summary [(mutant "label" 5 6 "if" "if-not" :survived)]))
                                    "<div class=\"code\">" "</pre>")))
      "no skip mark before row right after its context"))

(deftest gaps-name-three-ways-to-close-one
  (let [gaps (gaps-of (page (summary [(mutant "label" 5 6 "if" "if-not" :survived)])))]
    (doseq [way ["The behavior matters: add or sharpen a test"
                 "The behavior does not matter: make the code simpler, or remove it."
                 (str "The two can never differ: write the code so they cannot, or mark the planted bug with a skip"
                      " marker when the code must stay.")
                 "That no test failed does not tell which one it is. Decide from what the code is for."]]
      (is (str/includes? gaps way) way)))
  (is (str/includes? (gaps-of (page (summary [(mutant "label" 7 8 "first" "last" :survived)])))
                     (str "Write the code so they cannot differ, such as by dropping a check of the size that another"
                          " check already makes. When the check of the size is what keeps the collection to one item,"
                          " keep it, and mark the planted bug with a skip marker."))
      "a swap that may be harmless says how to write it away, and when to keep the check"))

(deftest gap-shows-harmless-tag-only-for-harmless-swaps
  (is (not (str/includes? (gaps-of (page (summary [(mutant "label" 5 6 "if" "if-not" :survived)])))
                          "May be harmless")))
  (is (str/includes? (gaps-of (page (summary [(mutant "label" 7 8 "first" "last" :survived)
                                              (mutant "label" 7 8 "[" "(" :survived)])))
                     "May be harmless")
      "one harmless swap on line is enough"))

(deftest gap-names-shared-line-only-for-several-gaps
  (is (not (str/includes? (page (summary mutants)) "on this line went unnoticed")))
  (is (str/includes? (text-of (page (summary [(mutant "label" 5 6 "if" "if-not" :survived)
                                              (mutant "label" 5 10 "pos?" "neg?" :survived)])))
                     "2 planted bugs on this line went unnoticed")))

(deftest function-card-counts-caught-planted-bugs
  (let [text (text-of (page (summary [(mutant "label" 5 6 "if" "if-not" :killed :killed-by "app.core-test/labels")
                                      (mutant "label" 5 10 "pos?" "neg?" :killed :killed-by "app.core-test/labels")
                                      (mutant "label" 6 7 "true" "false" :killed :killed-by "app.core-test/labels")
                                      (mutant "label" 7 8 "first" "last" :survived)
                                      (mutant "label" 4 12 "inc" "dec" :survived)])))]
    (is (str/includes? text "label 2 gaps, 3 of 5 planted bugs caught"))
    (is (str/includes? text "label : 2 gaps, lines 4 to 7"))
    (is (str/includes? text "Closest test to extend: labels (it runs for this function and caught 3 other"))))

(deftest function-card-names-closest-test-among-tests-that-ran
  (is (str/includes? (text-of (page (summary [(mutant "label" 5 6 "if" "if-not" :killed :killed-by "app.core-test/other")
                                              (mutant "label" 5 6 "if" "if-not" :killed :killed-by "app.core-test/other")
                                              (mutant "label" 5 13 "pos?" "neg?" :killed :killed-by "app.core-test/signs")
                                              (mutant "label" 7 8 "first" "last" :survived)])))
                     "Closest test to extend: signs (it runs for this function and caught 1 other planted bug"))
  (is (str/includes? (text-of (page (summary [(mutant "label" 5 6 "if" "if-not" :killed :killed-by "app.core-test/signs")
                                              (mutant "label" 5 10 "pos?" "neg?" :killed :killed-by "app.core-test/labels")
                                              (mutant "label" 4 12 "inc" "dec" :killed :killed-by "app.core-test/labels")
                                              (mutant "label" 7 8 "first" "last" :survived)])))
                     "Closest test to extend: labels")
      "test that caught most wins"))

(deftest function-table-folds-functions-without-gaps
  (let [html (-> mutants
                 (conj (mutant "other" 2 2 "if" "if-not" :killed :killed-by "app.core-test/labels"))
                 summary
                 page)]
    (is (str/includes? (html-between html "<tbody>" "</tbody>") "label"))
    (is (not (str/includes? (html-between html "<tbody>" "</tbody>") "other")))
    (is (str/includes? (text-of (html-between html "<details class=\"more\">" "</details>"))
                       "1 more function with no gaps, 1 planted bug in all other")))
  (is (not (str/includes? (-> mutants rest summary page) "more function"))
      "nothing to fold"))

(deftest test-table-folds-tests-that-reach-no-gap
  (let [html (page (summary [(mutant "label" 5 6 "if" "if-not" :killed :killed-by "app.core-test/labels")
                             (mutant "other" 2 2 "if" "if-not" :killed :killed-by "app.core-test/signs")
                             (mutant "other" 2 6 "when" "when-not" :survived)
                             (mutant "other" 2 9 "and" "or" :survived)]
                            :tests {"label" ["app.core-test/labels"]
                                    "other" ["app.core-test/signs"]}))]
    (is (str/includes? (tests-of html) "signs 3 2 1 more test that reaches no gap labels 1 0"))
    (is (str/includes? html "<td class=\"num zero\">0</td>")))
  (let [html (page (summary mutants))]
    (is (not (str/includes? (tests-of html) "more test")))
    (is (not (str/includes? html "num zero")))))

(deftest test-table-breaks-gap-ties-by-reach
  (is (str/includes? (tests-of (page (summary [(mutant "label" 7 8 "first" "last" :survived)
                                               (mutant "other" 2 2 "if" "if-not" :killed :killed-by "app.core-test/signs")]
                                              :tests {"other" ["app.core-test/signs"]})))
                     "signs 2 1 labels 1 1")
      "same gaps, more reaches first"))

(deftest test-table-counts-only-tests-that-ran
  (is (str/includes? (tests-of (page (summary [(mutant "label" 7 8 "first" "last" :survived)
                                               (mutant "label" 5 6 "if" "if-not" :unviable)
                                               (mutant "label" 4 12 "inc" "dec" :killed :at-load? true)
                                               (mutant "label" 6 7 "true" "false" :timeout)
                                               (mutant "label" 5 10 "pos?" "neg?" :killed :killed-by "app.core-test/signs")]
                                              :tests {"label" ["app.core-test/labels"]})))
                     "labels 1 1 1 more test that reaches no gap signs 1 0")
      "caught planted bug reaches only its killing test; unviable, load kill and timeout reach none"))

(deftest source-view-marks-each-line
  (let [html (-> mutants (conj (mutant "label" 4 12 "inc" "dec" :timeout)) summary page)
        source-view (html-between html "<details class=\"fold\" id=\"source\">" "</details>")
        line (fn [kind row marker]
               (str "<span class=\"ln " kind "\" id=\"L" row "\"><span class=\"no\">" row "</span><span class=\"mk\" title=\""
                    marker))]
    (is (str/includes? source-view "<input checked=\"checked\" id=\"show-all\" name=\"show\" type=\"radio\" />")
        "all lines shown first")
    (is (not (re-find #"checked=\"checked\" id=\"show-(marked|gaps|caught)\"" source-view)))
    (is (str/includes? source-view "<span class=\"ln\" id=\"L1\">"))
    (is (str/includes? source-view (line "other" 4 "0 of 1 planted bugs caught\">left out")))
    (is (str/includes? source-view (line "caught" 5 "1 of 1 planted bugs caught\">1 caught")))
    (is (str/includes? source-view (line "missed" 7 "0 of 1 planted bugs caught\">1 gap")))
    (is (str/includes? source-view "first to last: not caught"))
    (is (str/includes? source-view "when to when-not: never run"))
    (is (re-find #"<span class=\"mk\"></span>\(ns app.core\)" source-view)
        "unmarked line has empty marker")))

(deftest numbers-table-shows-counts-that-apply
  (let [numbers (text-of (html-between (page (summary [(first mutants)])) "<summary>All numbers" "</details>"))]
    (is (str/includes? numbers (str "Caught: a test failed 1 Planted bugs 1"
                                    " Score: caught, of all that the tests ran or should have run 100%")))
    (is (not (str/includes? numbers "Not caught")))
    (is (not (str/includes? numbers "Covered score"))))
  (let [numbers (text-of (html-between (page (summary [(last mutants)] :score nil)) "<summary>All numbers" "</details>"))]
    (is (str/includes? numbers (str "Score: caught, of all that the tests ran or should have run n/a"
                                    " Covered score: leaves out never run n/a")))))

(deftest context-rows-skip-string-lines-that-look-like-forms
  (is (= [1 2]
         (mutate-html/context-rows ["(defn f [x]" "  (let [q \"select" "(case when" "from t\"]" "    (when x q)))"] 5))
      "line inside open string is no form"))

(deftest every-swap-has-hint
  (is (= #{}
         (->> forms/swaps
              (map (fn [[from to]] #{(str from) (str to)}))
              (remove mutate-html/hints)
              set))))

(deftest gap-shows-each-planted-bug-on-own-line
  (let [code (html-between (page (summary [(mutant "label" 5 6 "if" "if-not" :survived)
                                           (mutant "label" 5 10 "pos?" "neg?" :survived)]))
                           "<div class=\"code\">" "</pre>")]
    (is (str/includes? code "(<span class=\"to\">if-not</span> (pos? y)"))
    (is (str/includes? code "(if (<span class=\"to\">neg?</span> y)"))))

(deftest function-without-scored-planted-bugs-shows-no-share
  (is (str/includes? (-> mutants (conj (mutant "other" 2 2 "if" "if-not" :timeout)) summary page text-of)
                     "1 more function with no gaps, 1 planted bug in all other 1 0 0 n/a")))

(deftest function-that-ran-every-test-lists-them-all
  (is (str/includes? (text-of (page (summary [(mutant "label" 7 8 "first" "last" :survived)]
                                             :tests {"label" :every})
                                    {:test-names ["app.core-test/labels" "app.core-test/signs" "app.core-test/more"]}))
                     "3 tests run for label")))

(deftest context-rows-read-escaped-quotes-and-comments
  (is (= [1 3]
         (mutate-html/context-rows ["(defn f [x]" "  (str \"a \\\" b\")" "  (do" "    (when x 1)))"] 4))
      "escaped quote keeps string closed")
  (is (= [1 3]
         (mutate-html/context-rows ["(defn f [x]" "  ; say \"hi" "  (do" "    (when x 1)))"] 4))
      "quote in comment opens no string"))

(deftest context-rows-read-strings-that-start-in-column-one
  (is (= []
         (mutate-html/context-rows ["\"open" "(inside" "  (still-inside"] 3))
      "a quote in column one opens a string"))

(deftest context-rows-read-a-quote-after-an-escaped-backslash
  (is (= [1 3]
         (mutate-html/context-rows ["(defn f []" "  \"a\\\\\"" "  (do" "    (inc 1)))"] 4))
      "an escaped backslash leaves the closing quote unescaped"))

(deftest context-rows-read-a-semicolon-inside-a-string
  (is (= [1]
         (mutate-html/context-rows ["(defn f []" "  \";" "  (inside" "    (still-inside"] 4))
      "a semicolon inside a string does not start a comment"))

(deftest page-keeps-namespace-when-tests-come-from-several
  (let [text (text-of (page (summary [(mutant "label" 5 6 "if" "if-not" :killed :killed-by "other-test/helper")
                                      (mutant "label" 7 8 "first" "last" :survived)]
                                     :tests {"label" ["app.core-test/labels" "other-test/helper"]})))]
    (is (str/includes? text "Closest test to extend: other-test/helper"))
    (is (str/includes? text "app.core-test/labels"))))

(deftest source-line-with-caught-and-missed-planted-bugs-has-both-classes
  (is (str/includes? (page (summary [(mutant "label" 5 6 "if" "if-not" :killed :killed-by "app.core-test/labels")
                                     (mutant "label" 5 10 "pos?" "neg?" :survived)]))
                     "<span class=\"ln missed caught\" id=\"L5\">")))

(deftest page-without-planted-bugs-says-nothing-was-in-scope
  (let [text (text-of (page (summary [])))]
    (is (str/includes? text "No planted bugs: nothing in scope could be changed."))
    (is (not (str/includes? text "No test gaps")))))

(deftest share-bar-sizes-on-scored-planted-bugs
  (is (str/includes? (page (summary [(mutant "label" 5 6 "if" "if-not" :killed :killed-by "app.core-test/labels")
                                     (mutant "label" 5 10 "pos?" "neg?" :timeout)
                                     (mutant "label" 7 8 "first" "last" :survived)]))
                     "<b>50%</b><div aria-hidden=\"true\" class=\"bar\"><i class=\"c\" style=\"width:50.0%\">"))
  (is (str/includes? (-> mutants (conj (mutant "other" 2 2 "if" "if-not" :timeout)) summary page)
                     "<b>n/a</b><div aria-hidden=\"true\" class=\"bar\"><i class=\"c\" style=\"width:0%\">")
      "nothing scored, empty bar"))

(deftest page-lists-ignored-planted-bugs-with-reasons
  (let [html (page (summary mutants
                            :ignored [{:def "label"
                                       :row 4
                                       :col 12
                                       :from "inc"
                                       :to "dec"
                                       :reason "only the sign matters"}]))]
    (is (str/includes? (text-of html) "Ignored with a skip marker (left out of the score): 1"))
    (is (str/includes? (text-of (html-between html "<summary>Ignored with a skip marker" "</details>"))
                       "Ignored with a skip marker: 1 line 4 inc to dec label only the sign matters"))
    (is (str/includes? html (str "<span class=\"ln ignored\" id=\"L4\"><span class=\"no\">4</span>"
                                 "<span class=\"mk\" title=\"1 ignored\">ignored</span>"))
        "line with only ignored planted bugs")
    (is (str/includes? html "inc to dec: ignored, only the sign matters")))
  (is (not (str/includes? (page (summary mutants)) "Ignored with a skip marker"))
      "nothing ignored, no list")
  (is (str/includes? (text-of (page (summary [] :ignored [{:def "label"
                                                           :row 4
                                                           :col 12
                                                           :from "inc"
                                                           :to "dec"
                                                           :reason "r"}])))
                     "No planted bugs ran: a skip marker left out every one in scope.")))

(deftest source-line-with-ignored-and-timed-out-planted-bugs-is-left-out
  (is (str/includes? (page (summary [(mutant "label" 4 12 "inc" "dec" :timeout)]
                                    :ignored [{:def "label"
                                               :row 4
                                               :col 4
                                               :from "let"
                                               :to "if"
                                               :reason "r"}]))
                     "title=\"0 of 1 planted bugs caught; 1 ignored\">left out</span>")))

(deftest gap-shows-command-that-applies-each-planted-bug
  (let [text (-> mutants summary page gaps-of text-of)]
    (is (str/includes? text (str "Watch a new test fail on it Write the planted bug into the file, run the tests,"
                                 " then put the code back with clojure -M:test:mutate --restore")))
    (is (str/includes? text "clojure -M:test:mutate app.core --apply '7:8:first'")))
  (is (str/includes? (text-of (page (summary [(mutant "label" 5 6 "if" "if-not" :survived)
                                              (mutant "label" 5 10 "pos?" "neg?" :survived)])))
                     "--apply '5:6:if' clojure -M:test:mutate app.core --apply '5:10:pos?'")))

(deftest body-gap-shows-nil-in-place-of-body-and-its-hint
  (let [gaps (gaps-of (page (summary [(mutant "label" 4 3 "body" "nil" :survived :swap :body :end-row 7 :end-col 24)
                                      (mutant "label" 5 6 "if" "if-not" :killed)])))]
    (is (str/includes? gaps "<span class=\"from\">(let [y (inc x)]</span>")
        "body going on below marks rest of line")
    (is (str/includes? gaps "<span class=\"to\">nil</span>\n")
        "rest of line gives way to nil")
    (is (str/includes? gaps "Likely: no test checks what this function returns or does."))))

(deftest one-line-body-gap-marks-body-alone
  (let [code (html-between (page (summary [(mutant "unused" 8 18 "body" "nil" :survived :swap :body :end-row 8 :end-col 28)
                                           (mutant "unused" 8 19 "when" "when-not" :survived)]))
                           "<div class=\"code\">" "</pre>")]
    (is (str/includes? code "(defn unused [x] <span class=\"from\">(when x 1)</span>)\n")
        "operator inside marked body is not marked again")
    (is (str/includes? code "(defn unused [x] <span class=\"to\">nil</span>)\n"))
    (is (str/includes? code "(defn unused [x] (<span class=\"to\">when-not</span> x 1))\n"))))

(deftest body-at-start-of-unindented-line-is-marked
  (is (str/includes? (html-between (page (summary [(mutant "flat" 3 1 "body" "nil" :survived :swap :body :end-row 3 :end-col 8)])
                                         {:source "(ns app.core)\n(defn flat [x]\n(inc x))\n"})
                                   "<div class=\"code\">" "</pre>")
                     "<span class=\"from\">(inc x)</span>)\n")))

(deftest page-tags-gaps-against-last-run
  (let [html (page (summary [(mutant "label" 5 6 "if" "if-not" :survived :since-last-run :new)
                             (mutant "label" 5 10 "pos?" "neg?" :survived :since-last-run :still-open)
                             (mutant "unused" 8 19 "when" "when-not" :no-coverage :since-last-run :new)]
                            :progress {:closed ["label/7:8/first->last"]
                                       :new 2
                                       :still-open 1
                                       :not-run-before 0}))
        text (text-of html)]
    (is (str/includes? text "if to if-not New since the last run , pos? to neg? Still open line 5")
        "each swap tagged")
    (is (str/includes? text "unused never run New since the last run"))
    (is (str/includes? text "label : 2 gaps, line 5 (new)"))
    (is (str/includes? text "Since the last run: 1 gap closed, 2 new, 1 still open. Closed: label/7:8/first-&gt;last ."))))

(deftest page-tags-nothing-without-last-run
  (let [text (-> mutants summary page text-of)]
    (is (not (str/includes? text "(new)")))
    (is (not (str/includes? text "New since")))
    (is (not (str/includes? text "Since the last run")))))

(deftest page-lists-no-closed-gaps-when-none-closed
  (let [text (text-of (page (summary [(mutant "label" 5 6 "if" "if-not" :survived :since-last-run :still-open)
                                      (mutant "unused" 8 19 "when" "when-not" :no-coverage :since-last-run :still-open)]
                                     :progress {:closed []
                                                :new 0
                                                :still-open 2
                                                :not-run-before 0})))]
    (is (str/includes? text "Since the last run: 0 gaps closed, 0 new, 2 still open."))
    (is (str/includes? (text-of (page (summary [(first mutants)]
                                               :progress {:closed []
                                                          :new 0
                                                          :still-open 0
                                                          :not-run-before 3})))
                       "Since the last run: 0 gaps closed, 0 new, 0 still open, 3 open now were not run last time."))
    (is (str/includes? text "label : 1 gap, line 5 unused"))
    (is (not (str/includes? text "(new)")))
    (is (not (str/includes? text "never run New")))))

(deftest never-run-card-shows-still-open-tag
  (let [html (page (summary [(mutant "unused" 8 19 "when" "when-not" :no-coverage :since-last-run :still-open)]
                            :progress {:closed []
                                       :new 0
                                       :still-open 1
                                       :not-run-before 0}))]
    (is (str/includes? (text-of html) "unused never run Still open"))))

(deftest page-lists-mutants-that-only-other-namespaces-caught
  (let [html (page (summary [(mutant "label" 5 6 "if" "if-not" :killed :killed-by "app.page-test/wide"
                                     :own-tests-passed? true)
                             (mutant "label" 7 8 "first" "last" :killed :killed-by "app.core-test/labels")])
                   {:target "app.core"})
        text (text-of html)]
    (is (str/includes? text "Caught only by the tests of other namespaces: 1"))
    (is (str/includes? text "The tests of app.core-test pass with these planted bugs."))
    (is (str/includes? html "<td><a href=\"#L5\">line 5</a></td><td><code>if</code> to <code>if-not</code></td>"))
    (is (str/includes? text "by app.page-test/wide"))
    (is (not (str/includes? text "by app.core-test/labels"))
        "a mutant its own tests caught is not listed"))
  (is (not (str/includes? (page (summary mutants)) "Caught only by the tests of other namespaces"))))

(deftest page-explains-why-tests-are-not-comparable
  (let [text (text-of (page (summary mutants :progress {:not-compared :other-tests})))]
    (is (= 1 (count (re-seq #"Not compared with the last run: it ran other tests\." text))))
    (is (not (str/includes? text "Since the last run:")))))

(deftest function-table-sums-only-mutants-that-ran
  (let [html (page (summary [(mutant "label" 5 6 "if" "if-not" :survived :ms 13)
                             (mutant "label" 7 8 "first" "last" :killed :ms 29)
                             (mutant "label" 5 6 "if" "if-not" :survived)
                             (mutant "unused" 8 19 "when" "when-not" :killed)]))
        table (html-between html "<h2>By function</h2>" "<h2>By test</h2>")]
    (is (str/includes? table "<th class=\"num\">Time (ms)</th>"))
    (is (str/includes? table "<td class=\"num\">42</td>"))
    (is (str/includes? table (str "<code>unused</code></td><td class=\"num\">1</td>"
                                  "<td class=\"num\">1</td><td class=\"num\">0</td><td class=\"num\"></td>")))))

(deftest function-table-shows-zero-for-a-mutant-that-ran
  (is (str/includes? (page (summary [(mutant "label" 5 6 "if" "if-not" :survived :ms 0)]))
                     (str "<td class=\"num\">1</td><td class=\"num\">0</td>"
                          "<td class=\"num\">1</td><td class=\"num\">0</td>"))))

(deftest page-lists-the-test-namespace-times
  (let [html (page (summary mutants :test-namespace-ms '{z-test 1234.6
                                                         a-test 0}))]
    (is (str/includes? html "<h3>Test namespace times</h3>"))
    (is (str/includes? html "<li><code>a-test</code>: 0 ms</li>"))
    (is (str/includes? html "<li><code>z-test</code>: 1235 ms</li>"))
    (is (< (.indexOf html "<code>z-test</code>") (.indexOf html "<code>a-test</code>"))
        "slowest first"))
  (is (not (str/includes? (page (summary mutants)) "Test namespace times")))
  (is (not (str/includes? (page (summary mutants :test-namespace-ms {})) "Test namespace times"))))

(deftest page-explains-once-how-many-mutants-ran-no-tests
  (let [note "2 mutants had no test that calls their function, so no test ran for them (--trust-coverage)."
        skipped (mapv #(assoc % :tests-run? false) (rest mutants))
        html (page (summary skipped))]
    (is (str/includes? html (str "<p class=\"banner\">" note "</p>")))
    (is (= 1 (count (re-seq #"2 mutants had no test that calls their function" html))))
    (is (not (str/includes? (page (summary mutants)) "--trust-coverage")))))
