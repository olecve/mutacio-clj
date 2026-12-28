(ns mutacio.cache-test
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.java.shell :as shell]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [mutacio.apply :as apply]
   [mutacio.cache :as cache]
   [mutacio.fixtures :as fixtures]
   [mutacio.forms :as forms]
   [mutacio.run :as run]))

(deftest mutant-id-names-definition-place-and-swap
  (is (= "holds-focus?/490:43/remove->filter"
         (cache/mutant-id {:def "holds-focus?"
                           :row 490
                           :col 43
                           :from "remove"
                           :to 'filter})))
  (is (= "f/2:16/body->nil"
         (cache/mutant-id {:def "f"
                           :row 2
                           :col 16
                           :from "body"
                           :to nil}))
      "body mutant")
  (is (= "f/2:16/80->81"
         (cache/mutant-id {:def "f"
                           :row 2
                           :col 16
                           :from "80"
                           :to 81}))
      "number at same place as body mutant"))

(defn- mutants-of [source] (cache/with-ids (:selected (forms/scope source {}))))

(defn- by-swap [source] (into {} (map (juxt #(str (:def %) " " (:from %)) identity)) (mutants-of source)))

(deftest with-id-names-place-by-definition-text-and-offset
  (let [before (by-swap "(ns a)\n(defn f [x] (when x 1))\n(defn g [y] (if y 2 3))\n")
        moved (by-swap "(ns a)\n\n\n(defn f [x] (when x 1))\n(defn g [y] (if y 2 3))\n")
        edited (by-swap "(ns a)\n(defn f [x] (when x 1))\n(defn g [y]\n  ; why\n  (if y 2 3))\n")
        same-offset (by-swap "(ns a)\n(defn f [x] (when x 1))\n(defn g [y] (if y 2 4))\n")
        twice "(ns a)\n(defn f [x] (when x 1))\n(defn f [x] (when x 1))\n"
        under-meta (by-swap "(ns a)\n^:x (defn f [x] (when x 1))\n")]
    (is (= "f/2:14/when->when-not" (:id (before "f when"))))
    (is (= "f/4:14/when->when-not" (:id (moved "f when")))
        "id holds line")
    (is (= (:place (before "f when")) (:place (moved "f when")))
        "moved definition keeps place")
    (is (not= (:place (before "f when")) (:place (before "f 1")))
        "each swap has own place")
    (is (= (:place (before "f when")) (:place (edited "f when")))
        "edit of other definition keeps place")
    (is (not= (:place (before "g if")) (:place (edited "g if")))
        "edited definition gets new place")
    (is (= 2 (->> twice mutants-of (filter #(= "when" (:from %))) (map :id) set count)))
    (is (= 1 (->> twice mutants-of (filter #(= "when" (:from %))) (map :place) set count))
        "each of two same definitions counts from its own start")
    (is (not= (:place (before "g if")) (:place (same-offset "g if")))
        "other text at same offset gives new place")
    (is (= (str (cache/text-hash "^:x (defn f [x] (when x 1))") "/0:17/when->when-not") (:place (under-meta "f when")))
        "place counts from metadata that starts definition, hashes its text")))

(def ^:private key-input
  {:sources "s1"
   :test-nss ['a-test]
   :runner "r1"
   :timeout nil
   :all-tests nil})

(deftest run-key-changes-with-each-input
  (let [base (cache/run-key key-input)]
    (is (= base (cache/run-key key-input)))
    (is (not= (cache/run-key (assoc key-input :test-nss ['a-test 'b-test]))
              (cache/run-key (assoc key-input :test-nss ['b-test 'a-test])))
        "the order of the test namespaces, since a test can change the state that a later one reads")
    (doseq [[input-key value] [[:sources "s2"]
                               [:test-nss ['a-test 'b-test]]
                               [:runner "r2"]
                               [:timeout 100]
                               [:all-tests true]]]
      (is (not= base (cache/run-key (assoc key-input input-key value)))
          (str input-key)))
    (is (= base (cache/run-key (assoc key-input :all-tests false)))
        "no -a and -a off are one option")))

(defn- write-file [dir path text]
  (let [file (io/file dir path)]
    (io/make-parents file)
    (spit file text)))

(def ^:private source-paths
  ["README.md" "deps.edn" "dev/d.clj" "docs/rules.md" "resources/r.css" "src/a.clj" "test/a_test.clj"
   "test-projects/p/x.cljs"])

(deftest sources-hash-covers-every-file-that-tests-may-read
  (fixtures/with-temp-dir
    (fn [dir]
      (doseq [path source-paths]
        (write-file dir path "x"))
      (let [base (cache/sources-hash dir cache/source-roots)]
        (is (re-matches #"[0-9a-f]{64}" base))
        (is (= base (cache/sources-hash dir cache/source-roots)))
        (write-file dir "notes.txt" "x")
        (write-file dir ".mutate-cache/a.edn" "x")
        (is (= base (cache/sources-hash dir cache/source-roots))
            "files outside source roots left out")
        (doseq [path source-paths]
          (write-file dir path "y")
          (is (not= base (cache/sources-hash dir cache/source-roots))
              path)
          (write-file dir path "x"))
        (write-file dir "src/b.clj" "")
        (is (not= base (cache/sources-hash dir cache/source-roots))
            "new empty file counts by its path")))))

(deftest sources-hash-tells-file-name-from-its-text
  (fixtures/with-temp-dir
    (fn [dir]
      (write-file dir "src/ab" "c")
      (let [one (cache/sources-hash dir cache/source-roots)]
        (.delete (io/file dir "src/ab"))
        (write-file dir "src/a" "bc")
        (is (not= one (cache/sources-hash dir cache/source-roots)))))))

(defn- git [dir & args] (apply shell/sh "git" "-C" (str dir) args))

(deftest sources-hash-in-git-counts-only-files-git-sees
  (fixtures/with-temp-dir
    (fn [dir]
      (git dir "init" "-q")
      (write-file dir ".gitignore" "*.tmp\n")
      (write-file dir "src/a.clj" "x")
      (git dir "add" "src/a.clj")
      (let [base (cache/sources-hash dir ["src"])]
        (write-file dir "src/report.tmp" "x")
        (is (= base (cache/sources-hash dir ["src"]))
            "ignored file left out")
        (write-file dir "src/b.clj" "x")
        (is (not= base (cache/sources-hash dir ["src"]))
            "untracked file that git does not ignore counts")
        (.delete (io/file dir "src/b.clj"))
        (.delete (io/file dir "src/a.clj"))
        (is (not= base (cache/sources-hash dir ["src"]))
            "tracked file gone from disk counts as gone")))))

(deftest sources-hash-walks-files-git-does-not-list
  (fixtures/with-temp-dir
    (fn [dir]
      (git dir "init" "-q")
      (write-file dir ".gitignore" "*.tmp\n")
      (write-file dir "src/a.tmp" "x")
      (let [base (cache/sources-hash dir ["src"])]
        (write-file dir "src/a.tmp" "y")
        (is (not= base (cache/sources-hash dir ["src"]))
            "git lists nothing under roots, so every file counts")))))

(deftest sources-hash-outside-git-counts-every-file
  (fixtures/with-temp-dir
    (fn [dir]
      (write-file dir "src/a.clj" "x")
      (let [base (cache/sources-hash dir ["src"])]
        (write-file dir "src/.DS_Store" "x")
        (is (not= base (cache/sources-hash dir ["src"])))))))

(deftest classpath-roots-keep-directories-under-root
  (fixtures/with-temp-dir
    (fn [dir]
      (.mkdirs (io/file dir "src"))
      (.mkdirs (io/file dir "extra" "classes"))
      (spit (io/file dir "lib.jar") "")
      (is (= ["src" "extra/classes"]
             (cache/classpath-roots (str/join java.io.File/pathSeparator
                                              [(io/file dir "src") (io/file dir "extra" "classes") (io/file dir "lib.jar")
                                               (io/file dir "missing") (System/getProperty "java.io.tmpdir")])
                                    dir))
          "jar, missing and outside directories left out")
      (is (= ["."] (cache/classpath-roots (str dir) dir))
          "root itself on classpath is whole project"))))

(deftest sources-hash-keeps-text-inside-its-file
  (fixtures/with-temp-dir
    (fn [dir]
      (write-file dir "src/a" "x\nsrc/b\ny")
      (let [one (cache/sources-hash dir ["src"])]
        (write-file dir "src/a" "x\n")
        (write-file dir "src/b" "y")
        (is (not= one (cache/sources-hash dir ["src"]))
            "text moved into next file changes hash")))))

(deftest runner-version-keeps-text-inside-its-file
  (fixtures/with-temp-dir
    (fn [dir]
      (write-file dir "a.clj" "x\nb.clj\ny")
      (let [one (cache/runner-version (constantly [(io/file dir "a.clj")]))]
        (write-file dir "a.clj" "x\n")
        (write-file dir "b.clj" "y")
        (is (not= one (cache/runner-version (constantly [(io/file dir "a.clj") (io/file dir "b.clj")])))
            "text moved into next file changes hash")
        (is (= (cache/runner-version (constantly [(io/file dir "a.clj")]))
               (cache/runner-version (constantly [(io/file dir "a.clj")]))))))))

(deftest sources-hash-outside-git-skips-git-and-cache-directories
  (fixtures/with-temp-dir
    (fn [dir]
      (write-file dir "src/a.clj" "x")
      (let [base (cache/sources-hash dir ["."])]
        (write-file dir ".git/HEAD" "x")
        (write-file dir ".mutate-cache/a.edn" "x")
        (is (= base (cache/sources-hash dir ["."])))
        (write-file dir "src/b.clj" "x")
        (is (not= base (cache/sources-hash dir ["."])))))))

(deftest project-key-hashes-project-and-names-tests-and-options
  (fixtures/with-temp-dir
    (fn [dir]
      (write-file dir "src/a.clj" "x")
      (let [options {:timeout 5
                     :all-tests true}
            project-key (cache/project-key dir ['b-test 'a-test] options)]
        (is (= {:test-nss ["b-test" "a-test"]
                :runner (cache/runner-version)
                :options {:all-tests true
                          :timeout 5}}
               (dissoc project-key :sources)))
        (is (= (cache/sources-hash dir cache/source-roots) (:sources project-key))
            "no classpath directory lies in temporary directory")
        (write-file dir "src/a.clj" "y")
        (is (not= project-key (cache/project-key dir ['b-test 'a-test] options)))))))

(deftest sources-hash-names-root-it-could-not-read
  (fixtures/with-temp-dir
    (fn [dir]
      (let [unreadable (io/file dir "src" "a.clj")]
        (write-file dir "src/a.clj" "x")
        (.setReadable unreadable false)
        (try
          (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                (re-pattern (str "^reading the sources under " dir " failed: "))
                                (cache/sources-hash dir cache/source-roots)))
          (finally (.setReadable unreadable true)))))))

(deftest runner-files-are-runner-namespaces-without-page
  (let [names (map #(.getName ^java.io.File %) (cache/runner-files))]
    (is (= "main.clj" (first names)))
    (is (= (sort (rest names)) (rest names))
        "runner namespaces in name order")
    (is (every? (set names) ["cache.clj" "run.clj" "parser.clj"]))
    (is (not-any? #{"html.clj" "report.css"} names)
        "page changes no outcome")
    (is (re-matches #"[0-9a-f]{64}" (cache/runner-version)))))

(defn- runner-requires
  "List the `mutacio.` namespaces that the ns form of the source `file` requires."
  [file]
  (let [ns-form (with-open [reader (java.io.PushbackReader. (io/reader file))] (read reader))]
    (->> ns-form
         (filter seq?)
         (filter #(= :require (first %)))
         (mapcat rest)
         (map #(if (sequential? %) (first %) %))
         (filter #(str/starts-with? (str %) "mutacio.")))))

(defn- source-name [ns-sym] (str (-> ns-sym str (str/split #"\.") last (str/replace "-" "_")) ".clj"))

(deftest runner-files-cover-every-namespace-runner-requires
  (let [files (cache/runner-files)
        names (set (map #(.getName ^java.io.File %) files))
        required (->> files (mapcat runner-requires) (map source-name))]
    (is (seq required))
    (is (every? names required)
        "each mutacio namespace a runner file requires is hashed too")))

(deftest runner-version-names-runner-files-it-could-not-read
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^reading the runner files failed: "
                        (cache/runner-version (constantly [(io/file "no-such-runner-file.clj")])))))

(defn- run-key [sources] (cache/run-key (assoc key-input :sources sources)))

(def ^:private old-results
  {"f/1:1/when->when-not" {:outcome :failed
                           :killed-by "a-test/t"
                           :own-tests-passed? true
                           :place "p1"}
   "f/1:2/if->if-not" {:outcome :passed
                       :place "p2"}
   "f/1:3/and->or" {:outcome :no-coverage
                    :place "p3"}
   "f/1:4/=->not=" {:outcome :unviable
                    :place "p4"}
   "f/1:5/<-><=" {:outcome :timeout
                  :place "p5"}
   "f/1:6/>->>=" {:outcome :timeout
                  :stuck? true
                  :place "p6"}})

(defn- mutant
  ([id] {:id id})
  ([id place] {:id id
               :place place}))

(defn- plan-message [store ids] (:message (cache/plan-run store (map mutant ids))))

(def ^:private trust-warning
  (str " --iterate trusts the caught outcomes, though the code changed; a run without it checks them, so run one"
       " before a merge."))

(defn- write-cache [file entry]
  (io/make-parents file)
  (spit file (pr-str entry)))

(defn- read-cache [file] (edn/read-string (slurp file)))

(def ^:private old-last-run {"p1" :killed
                             "p2" :survived})

(defn- with-old-cache
  "Call `f` with a cache file that holds `old-results` under sources `s1`."
  [f]
  (fixtures/with-temp-dir
    (fn [dir]
      (let [file (cache/cache-file (io/file dir "cache") 'a)]
        (write-cache file {:key (run-key "s1")
                           :results old-results
                           :plans {"f" {:kind :every}}
                           :notes {"f" "old note"}
                           :last-run old-last-run})
        (f file)))))

(defn- open [file options] (cache/open! (assoc options :file file)))

(defn- key-of [sources] (constantly (run-key sources)))

(deftest open-keeps-every-outcome-for-same-key
  (with-old-cache
    (fn [file]
      (let [store (open file {:make-key (key-of "s1")})]
        (is (= :resume (:mode store)))
        (is (= old-results (:results @(:entry store))))
        (is (= {"f" {:kind :every}} (cache/cached-plans store)))
        (is (= "old note" (cache/run-note store nil ["f"])))
        (is (= old-last-run (:previous store))
            "progress compares with outcomes last run reported")))))

(deftest open-reuses-nothing-when-sources-changed
  (with-old-cache
    (fn [file]
      (let [store (open file {:make-key (key-of "s2")})]
        (is (= :start-over (:mode store)))
        (is (= {} (:results @(:entry store))))
        (is (= {} (cache/cached-plans store)))
        (is (nil? (cache/run-note store nil ["f"])))
        (is (= old-last-run (:previous store))
            "progress kept across edits")))))

(def ^:private current-places
  {"p1" "f/9:1/when->when-not"
   "p2" "f/9:2/if->if-not"
   "p3" "f/9:3/and->or"
   "p5" "f/9:5/<-><="
   "p6" "f/9:6/>->>="})

(deftest open-with-iterate-keeps-caught-and-unviable-outcomes-by-place
  (with-old-cache
    (fn [file]
      (let [store (open file {:make-key (key-of "s2")
                              :current-places (constantly current-places)
                              :iterate true})]
        (is (= :iterate (:mode store)))
        (is (= {"f/9:1/when->when-not" {:outcome :failed
                                        :place "p1"
                                        :trusted? true}
                "f/9:5/<-><=" {:outcome :timeout
                               :place "p5"
                               :trusted? true}
                "f/9:6/>->>=" {:outcome :timeout
                               :stuck? true
                               :place "p6"
                               :trusted? true}}
               (:results @(:entry store)))
            (str "caught and loop kept under new id, without its killing test and far kill mark; unviable gone from"
                 " target dropped, gaps run again"))
        (is (= {} (cache/cached-plans store))
            "plans of other sources dropped")
        (is (nil? (cache/run-note store nil ["f"])))))))

(deftest open-with-iterate-keeps-unviable-outcome-whose-place-stays
  (with-old-cache
    (fn [file]
      (is (= {:outcome :unviable
              :place "p4"
              :trusted? true}
             (get (:results @(:entry (open file {:make-key (key-of "s2")
                                                 :current-places (constantly {"p4" "f/9:4/=->not="})
                                                 :iterate true})))
                  "f/9:4/=->not="))))))

(deftest plan-run-reuses-trusted-outcomes-only-with-iterate
  (fixtures/with-temp-dir
    (fn [dir]
      (let [file (io/file dir "a.edn")
            ids ["f/1:1/when->when-not" "f/1:2/if->if-not"]]
        (write-cache file {:key (run-key "s1")
                           :results {"f/1:1/when->when-not" {:outcome :failed
                                                             :place "p1"
                                                             :trusted? true}
                                     "f/1:2/if->if-not" {:outcome :failed
                                                         :place "p2"}}})
        (is (= ["f/1:2/if->if-not"]
               (-> (open file {:make-key (key-of "s1")}) (cache/plan-run (map mutant ids)) :reused keys))
            "plain run checks trusted outcome")
        (is (= ids
               (-> (open file {:make-key (key-of "s1")
                               :iterate true})
                   (cache/plan-run (map mutant ids))
                   :reused
                   keys
                   sort))
            "iterate reuses it")
        (is (str/ends-with? (plan-message (open file {:make-key (key-of "s1")
                                                      :iterate true})
                                          ids)
                            trust-warning)
            "one trusted outcome among others is enough to warn")))))

(deftest open-with-iterate-starts-over-when-more-than-sources-changed
  (with-old-cache
    (fn [file]
      (doseq [key-change [{:runner "r2"} {:timeout 100} {:test-nss ['b-test]}]]
        (is (= :start-over (:mode (open file {:make-key (constantly (cache/run-key (merge key-input
                                                                                          {:sources "s2"}
                                                                                          key-change)))
                                              :current-places (constantly current-places)
                                              :iterate true})))
            (str key-change))))))

(deftest open-with-fresh-keeps-nothing-but-progress
  (with-old-cache
    (fn [file]
      (let [store (open file {:make-key (key-of "s1")
                              :fresh true})]
        (is (= :fresh (:mode store)))
        (is (= {} (:results @(:entry store))))
        (is (= old-last-run (:previous store)))))))

(deftest open-warns-and-starts-over-on-unreadable-cache
  (fixtures/with-temp-dir
    (fn [dir]
      (let [file (io/file dir "a.edn")]
        (doseq [[text error] [["{:key" "EOF while reading"] ["[]" "it holds no cache"]
                              ["{:key {} :results []}" "it holds no cache"]
                              ["{:key {} :results {\"f\" :failed}}" "it holds no cache"]
                              ["{:key {} :results {\"f\" {:outcome :won :place \"p\"}}}" "it holds no cache"]
                              ["{:key {} :results {\"f\" {:outcome :failed}}}" "it holds no cache"]
                              ["{:key {} :results {\"a\" {:outcome :failed :place \"p\"} \"f\" {:outcome :failed}}}"
                               "it holds no cache"]
                              ["{:key {} :results {} :notes []}" "it holds no cache"]
                              ["{:key {} :results {} :plans []}" "it holds no cache"]
                              ["{:key {} :results {} :last-run []}" "it holds no cache"]]]
          (spit file text)
          (let [store (atom nil)
                output (with-out-str (reset! store (open file {:make-key (key-of "s1")})))]
            (is (str/starts-with? output (str "Warning: the cache " file " could not be read, so the run does not use"
                                              " it; its first outcome replaces it: "))
                text)
            (is (str/includes? output error)
                text)
            (is (= :start-over (:mode @store))
                text)
            (is (nil? (:old-key @store))
                text)))))))

(deftest open-without-cache-file-says-nothing
  (fixtures/with-temp-dir
    (fn [dir]
      (is (= "" (with-out-str (open (io/file dir "a.edn") {:make-key (key-of "s1")})))))))

(deftest open-without-file-reads-and-writes-nothing
  (let [store (cache/open! {:make-key #(throw (ex-info "never called" {}))})]
    (is (= :start-over (:mode store)))
    (is (nil? (:previous store)))
    (cache/record! store {:id "f/1:1/when->when-not"
                          :outcome :failed}
                   {}
                   nil)
    (cache/finish! store {"p" :killed} {})
    (is (= {"f/1:1/when->when-not" {:outcome :failed
                                    :place nil}}
           (:results @(:entry store)))
        "outcome kept in memory only")))

(deftest open-goes-on-without-cache-when-key-fails
  (with-old-cache
    (fn [file]
      (let [before (slurp file)
            output (with-out-str
                     (let [store (open file {:make-key #(throw (ex-info "reading the runner files failed: gone" {}))})]
                       (is (nil? @(:file store)))
                       (is (nil? (:previous store)))
                       (cache/record! store (mutant "f/1") {} nil)
                       (cache/finish! store {} {})))]
        (is (= (str "Warning: the cache key could not be made, so the run does not use the cache: reading the"
                    " runner files failed: gone\n")
               output))
        (is (= before (slurp file)))))))

(deftest plan-run-splits-reused-from-mutants-to-run
  (with-old-cache
    (fn [file]
      (let [store (open file {:make-key (key-of "s1")})
            {:keys [reused to-run]} (cache/plan-run store (map mutant ["f/1:1/when->when-not" "f/9:9/new->old"]))]
        (is (= ["f/1:1/when->when-not"] (keys reused)))
        (is (= [(mutant "f/9:9/new->old")] to-run))
        (is (= "Reused the last run's outcome for 1 of 2 mutants; running the rest."
               (plan-message store ["f/1:1/when->when-not" "f/9:9/new->old"])))
        (is (= "All 3 mutants come from the last run, so no test runs."
               (plan-message store ["f/1:1/when->when-not" "f/1:2/if->if-not" "f/1:5/<-><="]))
            "plain timeout reused")
        (is (nil? (plan-message store ["f/9:9/new->old"]))
            "nothing reused, nothing to say")))))

(deftest plan-run-reuses-a-past-stuck-timeout
  (with-old-cache
    (fn [file]
      (let [{:keys [reused to-run]} (cache/plan-run (open file {:make-key (key-of "s1")})
                                                    (map mutant ["f/1:1/when->when-not" "f/1:6/>->>="
                                                                 "f/9:9/new->old" "f/9:10/when->when-not"]))]
        (is (= #{"f/1:1/when->when-not" "f/1:6/>->>="} (set (keys reused)))
            "a stuck timeout is caught")
        (is (= ["f/9:9/new->old" "f/9:10/when->when-not"] (map :id to-run)))))))

(deftest plan-run-says-why-it-reuses-nothing
  (with-old-cache
    (fn [file]
      (is (= "Running every mutant, since the sources changed since the last run; --iterate keeps its caught mutants."
             (plan-message (open file {:make-key (key-of "s2")}) ["f/1:1/when->when-not"])))))
  (with-old-cache
    (fn [file]
      (is (= (str "Running every mutant, since the test namespaces and the runner and the options (-a or --timeout)"
                  " changed since the last run.")
             (plan-message (open file {:make-key (constantly (cache/run-key (assoc key-input
                                                                                   :test-nss ['b-test]
                                                                                   :runner "r2"
                                                                                   :all-tests true)))})
                           ["f/1:1/when->when-not"]))
          "hint for --iterate only when only sources changed")))
  (with-old-cache
    (fn [file]
      (is (= "Running every mutant again, as --fresh asks."
             (plan-message (open file {:make-key (key-of "s1")
                                       :fresh true})
                           ["f/1:1/when->when-not"])))))
  (is (nil? (plan-message (cache/open! {}) ["f/1:1/when->when-not"]))
      "first run says nothing"))

(deftest plan-run-with-iterate-counts-and-warns-of-trusted-outcomes
  (with-old-cache
    (fn [file]
      (let [store (open file {:make-key (key-of "s2")
                              :current-places (constantly (assoc current-places "p4" "f/9:4/=->not="))
                              :iterate true})]
        (is (= (str "Reused the last run's outcome for 3 of 4 mutants (2 caught, 1 did not compile), as --iterate"
                    " asks; running the rest." trust-warning)
               (plan-message store ["f/9:1/when->when-not" "f/9:4/=->not=" "f/9:6/>->>=" "f/9:2/if->if-not"])))
        (is (= (str "The 1 mutant comes from the last run, as --iterate asks; the tests run once to find which tests"
                    " reach each definition." trust-warning)
               (plan-message store ["f/9:1/when->when-not"]))
            "all from cache still warns")))))

(deftest plan-run-without-trusted-outcome-gives-no-warning
  (fixtures/with-temp-dir
    (fn [dir]
      (let [file (io/file dir "a.edn")]
        (write-cache file {:key (run-key "s1")
                           :results {"f/1" {:outcome :unviable
                                            :place "p"}}})
        (is (= "The 1 mutant comes from the last run, so no test runs."
               (plan-message (open file {:make-key (key-of "s1")
                                         :iterate true})
                             ["f/1"]))
            "same key resumes, also with --iterate")))))

(deftest stop-note-matches-why-run-stopped
  (is (str/includes? (cache/stop-note :stuck true) "the next run runs the rest"))
  (is (= " The cache keeps the mutants that finished, but the next run stops here again until these tests stop looping."
         (cache/stop-note :plan-stuck true)))
  (is (= " The next run stops here again until these tests stop looping." (cache/stop-note :plan-stuck false))
      "nothing recorded, nothing kept")
  (is (= " The cache keeps the mutants that finished, so the next run runs any unfinished mutants again."
         (cache/stop-note :restore-error true)))
  (is (= " The cache has no outcome of this mutant, so the next run runs it again." (cache/stop-note :files-changed false)))
  (is (nil? (cache/stop-note nil true))))

(deftest a-failed-file-check-says-the-mutant-will-run-again
  (doseq [recorded? [true false]]
    (is (= " The cache has no outcome of this mutant, so the next run runs it again."
           (cache/stop-note :file-check-failed recorded?)))))

(defn- outcome [id place & {:as more}]
  (merge {:id id
          :place place
          :outcome :failed}
         more))

(deftest outcome-cache-records-the-command-outside-its-key
  (fixtures/with-temp-dir
    (fn [root]
      (let [options {:baseline-command "this-command"}
            descriptor (cache/project-cache (io/file root "cache") root 'a '[a-test] options)
            store (cache/open! (assoc descriptor :fresh true))
            file (:file descriptor)]
        (cache/record! store (outcome "f/1" "p1") {} nil)
        (is (= "this-command" (:baseline-command (read-cache file))))
        (is (= (cache/project-key root '[a-test] {})
               (cache/project-key root '[a-test] options)
               (:key (read-cache file))))))))

(deftest later-plain-run-reuses-outcomes-written-with-a-command-id
  (fixtures/with-temp-dir
    (fn [dir]
      (let [file (cache/cache-file dir 'a)
            store (open file {:make-key (key-of "s1")
                              :fresh true
                              :baseline-command "this-command"})]
        (cache/record! store (outcome "f/1" "p1") {} nil)
        (is (= "this-command" (:baseline-command (read-cache file))))
        (let [plain (open file {:make-key (key-of "s1")})
              plan (cache/plan-run plain [(mutant "f/1")])]
          (is (= :resume (:mode plain)))
          (is (= {"f/1" {:outcome :failed
                         :place "p1"}}
                 (:reused plan)))
          (is (empty? (:to-run plan))))))))

(deftest finish-preserves-the-command-of-a-fresh-resume-without-a-new-outcome
  (with-old-cache
    (fn [file]
      (write-cache file (assoc (read-cache file) :baseline-command "this-command"))
      (cache/finish! (open file {:make-key (key-of "s1")
                                 :fresh true
                                 :baseline-command "this-command"}) old-last-run {})
      (is (= "this-command" (:baseline-command (read-cache file))))
      (is (= old-results (:results (read-cache file)))))))

(deftest plain-open-keeps-the-outcomes-command-when-another-command-is-given
  (doseq [old-command [nil "older-command"]]
    (with-old-cache
      (fn [file]
        (when old-command
          (write-cache file (assoc (read-cache file) :baseline-command old-command)))
        (cache/finish! (open file {:make-key (key-of "s1")
                                   :baseline-command "this-command"}) old-last-run {})
        (is (= old-command (:baseline-command (read-cache file))))
        (is (= old-results (:results (read-cache file))))
        (let [fresh (open file {:make-key (key-of "s1")
                                :fresh true
                                :baseline-command "this-command"})]
          (is (= :fresh (:mode fresh)))
          (is (empty? (:results @(:entry fresh)))))))))

(deftest fresh-resumes-outcomes-with-the-same-command-and-key
  (with-old-cache
    (fn [file]
      (write-cache file (assoc (read-cache file) :baseline-command "this-command"))
      (let [store (open file {:make-key (key-of "s1")
                              :fresh true
                              :baseline-command "this-command"})]
        (is (= :resume (:mode store)))
        (is (= old-results (:results @(:entry store))))
        (is (= {"f" {:kind :every}} (cache/cached-plans store)))
        (is (= "old note" (cache/run-note store nil ["f"])))))))

(deftest fresh-keeps-nothing-from-the-same-command-with-another-key
  (with-old-cache
    (fn [file]
      (write-cache file (assoc (read-cache file) :baseline-command "this-command"))
      (let [store (open file {:make-key (key-of "s2")
                              :fresh true
                              :baseline-command "this-command"})]
        (is (= :fresh (:mode store)))
        (is (= {} (:results @(:entry store))))
        (is (= {} (cache/cached-plans store)))
        (is (nil? (cache/run-note store nil ["f"])))))))

(deftest fresh-keeps-nothing-from-another-command
  (with-old-cache
    (fn [file]
      (write-cache file (assoc (read-cache file) :baseline-command "older-command"))
      (let [store (open file {:make-key (key-of "s1")
                              :fresh true
                              :baseline-command "this-command"})]
        (is (= :fresh (:mode store)))
        (is (= {} (:results @(:entry store))))))))

(deftest fresh-keeps-nothing-from-a-cache-without-a-command-id
  (with-old-cache
    (fn [file]
      (let [store (open file {:make-key (key-of "s1")
                              :fresh true
                              :baseline-command "this-command"})]
        (is (= :fresh (:mode store)))
        (is (= {} (:results @(:entry store))))))))

(deftest fresh-without-a-command-id-keeps-nothing-from-a-command
  (with-old-cache
    (fn [file]
      (write-cache file (assoc (read-cache file) :baseline-command "older-command"))
      (let [store (open file {:make-key (key-of "s1")
                              :fresh true})]
        (is (= :fresh (:mode store)))
        (is (= {} (:results @(:entry store))))))))

(deftest forgetting-an-old-outcome-keeps-the-files-command-id
  (with-old-cache
    (fn [file]
      (spit file (pr-str (assoc (read-cache file) :baseline-command "older-command")))
      (let [store (open file {:make-key (key-of "s1")
                              :fresh true
                              :baseline-command "this-command"})]
        (is (= :dropped (cache/forget! store (mutant "f/1" "p1"))))
        (is (= "older-command" (:baseline-command (read-cache file))))))))

(deftest record-keeps-the-writer-from-before-tests-replaced-its-var
  (with-old-cache
    (fn [file]
      (let [store (open file {:make-key (key-of "s2")})]
        (with-redefs [apply/write-whole (fn [& _] (throw (java.io.IOException. "disk full")))]
          (cache/record! store (outcome "f/1" "p1") {} nil))
        (is (= :failed (get-in (read-cache file) [:results "f/1" :outcome])))
        (is (= file @(:file store)))))))

(deftest finish-keeps-the-writer-from-before-tests-replaced-its-var
  (with-old-cache
    (fn [file]
      (let [store (open file {:make-key (key-of "s1")})]
        (with-redefs [apply/write-whole (fn [& _] (throw (java.io.IOException. "disk full")))]
          (cache/finish! store {"p1" :timeout} {}))
        (is (= {"p1" :timeout} (:last-run (read-cache file))))
        (is (= file @(:file store)))))))

(deftest forget-keeps-the-writer-from-before-tests-replaced-its-var
  (with-old-cache
    (fn [file]
      (let [store (open file {:make-key (key-of "s1")})]
        (with-redefs [apply/write-whole (fn [& _] (throw (java.io.IOException. "disk full")))]
          (cache/forget! store (mutant "f/1:2/if->if-not" "p2")))
        (is (= (dissoc old-results "f/1:2/if->if-not") (:results (read-cache file))))
        (is (= file @(:file store)))))))

(deftest cache-reuses-second-run-outcomes-with-their-limits
  (fixtures/with-temp-dir
    (fn [dir]
      (let [file (io/file dir "retry.edn")
            store (open file {:make-key (key-of "s1")})]
        (doseq [result [:failed :passed :no-coverage :timeout]]
          (cache/record! store (outcome (name result) (name result)
                                        :outcome result :retried? true :timeout-ms 7200) {} nil))
        (let [reopened (open file {:make-key (key-of "s1")})
              {:keys [reused to-run]} (cache/plan-run reopened (map #(mutant (name %)) [:failed :passed :no-coverage :timeout]))]
          (is (empty? to-run))
          (is (= #{:failed :passed :no-coverage :timeout} (->> reused vals (map :outcome) set)))
          (is (every? :retried? (vals reused)))
          (is (= [7200 7200 7200 7200] (map :timeout-ms (vals reused)))))))))

(deftest runner-change-invalidates-old-timeouts-also-with-iterate
  (fixtures/with-temp-dir
    (fn [dir]
      (let [runner-file (io/file dir "run.clj")
            file (io/file dir "cache.edn")
            make-key #(assoc (run-key "s1") :runner (cache/runner-version (constantly [runner-file])))]
        (spit runner-file "old timeout policy")
        (cache/record! (open file {:make-key make-key}) (outcome "f" "p" :outcome :timeout) {} nil)
        (spit runner-file "retry default timeouts")
        (doseq [iterate [false true]]
          (let [store (open file {:make-key make-key
                                  :iterate iterate
                                  :current-places #(hash-map "p" "f")})]
            (is (= :start-over (:mode store)))
            (is (empty? (:reused (cache/plan-run store [(mutant "f")]))))))))))

(deftest record-writes-cache-after-each-outcome
  (with-old-cache
    (fn [file]
      (let [store (open file {:make-key (key-of "s2")})]
        (cache/record! store
                       {:id "f/1:1/when->when-not"
                        :def "f"
                        :place "p1"
                        :outcome :failed
                        :killed-by 'clojure.core/inc
                        :at-load? false
                        :stuck? false
                        :own-tests-passed? false}
                       {"f" {:kind :subset
                             :tests ['clojure.core/inc]
                             :timeout-ms 10}}
                       "a note")
        (is (= {:key (run-key "s2")
                :results {"f/1:1/when->when-not" {:outcome :failed
                                                  :place "p1"
                                                  :killed-by "clojure.core/inc"}}
                :plans {"f" {:kind :subset
                             :tests ["clojure.core/inc"]}}
                :notes {"f" "a note"}
                :last-run old-last-run
                :last-run-tests nil}
               (read-cache file))
            "test vars as names, false flags left out, last run kept until run ends")
        (cache/record! store (outcome "g/1" "pg" :def "g" :outcome :timeout :at-load? true :stuck? true) {} "a note")
        (cache/record! store (outcome "h/1" "ph" :def "h" :own-tests-passed? true) {} "other note")
        (cache/record! store (outcome "h/2" "ph2" :def "h") {} nil)
        (is (= {"g/1" {:outcome :timeout
                       :place "pg"
                       :at-load? true
                       :stuck? true}
                "h/1" {:outcome :failed
                       :place "ph"
                       :own-tests-passed? true}}
               (-> file read-cache :results (select-keys ["g/1" "h/1"]))))
        (is (= {"f" "a note"
                "g" "a note"
                "h" "other note"}
               (:notes (read-cache file)))
            "note kept for each definition, and run with no note keeps it")
        (is (= 4 (-> file read-cache :results count)))
        (cache/record! store (outcome "h/3" "ph3") {"f" {:kind :every}} nil)
        (is (= {:kind :every} (get-in (read-cache file) [:plans "f"]))
            "changed plan written")))))

(deftest finish-records-what-run-reported-as-last-run
  (with-old-cache
    (fn [file]
      (let [store (open file {:make-key (key-of "s2")})]
        (cache/record! store (outcome "f/1" "p1") {} nil)
        (cache/finish! store
                       {"p1" :killed
                        "p9" :survived}
                       {"g" {:kind :subset
                             :tests ['clojure.core/inc]}})
        (is (= {"p1" :killed
                "p9" :survived}
               (:last-run (read-cache file))))
        (is (= {:kind :subset
                :tests ["clojure.core/inc"]}
               (get-in (read-cache file) [:plans "g"]))
            "plans report used are saved for run with no baseline")))))

(deftest finish-of-resumed-run-records-last-run-without-new-outcome
  (with-old-cache
    (fn [file]
      (let [store (open file {:make-key (key-of "s1")})]
        (cache/finish! store {"p1" :killed} {})
        (is (= {"p1" :killed} (:last-run (read-cache file)))
            "-d run that reuses all sets last run to what it reported")
        (is (= old-results (:results (read-cache file))))))))

(deftest finish-of-run-that-reported-nothing-leaves-cache-alone
  (with-old-cache
    (fn [file]
      (let [before (slurp file)]
        (doseq [options [{:make-key (key-of "s1")}
                         {:make-key (key-of "s2")}
                         {:make-key (key-of "s1")
                          :fresh true}]]
          (cache/finish! (open file options) {} {"g" {:kind :every}})
          (is (= before (slurp file))
              (str options)))))))

(deftest finish-of-iterate-run-that-reused-all-saves-key-and-trusted-outcomes
  (with-old-cache
    (fn [file]
      (cache/finish! (open file {:make-key (key-of "s2")
                                 :current-places (constantly {"p1" "f/9:1/when->when-not"})
                                 :iterate true})
                     {"p1" :killed}
                     {})
      (let [{:keys [key results last-run]} (read-cache file)]
        (is (= (run-key "s2") key))
        (is (= {"f/9:1/when->when-not" {:outcome :failed
                                        :place "p1"
                                        :trusted? true}}
               results))
        (is (= {"p1" :killed} last-run))))))

(deftest open-looks-for-current-places-only-under-iterate
  (with-old-cache
    (fn [file]
      (doseq [options [{:make-key (key-of "s1")
                        :iterate true}
                       {:make-key (key-of "s2")}]]
        (is (some? (open file (assoc options :current-places #(throw (ex-info "called" {})))))
            (str options))))))

(deftest cache-that-cannot-be-written-warns-once-and-is-dropped
  (fixtures/with-temp-dir
    (fn [dir]
      (spit (io/file dir "cache") "a file, not a directory")
      (let [file (cache/cache-file (io/file dir "cache") 'a)
            store (open file {:make-key (key-of "s1")})
            output (with-out-str
                     (cache/record! store (outcome "f/1" "p1") {} nil)
                     (cache/record! store (outcome "f/2" "p2") {} nil)
                     (cache/finish! store {} {}))]
        (is (str/starts-with? output (str "Warning: the cache " file " could not be written, so the run goes on"
                                          " without it:")))
        (is (= 1 (count (re-seq #"Warning" output))))
        (is (nil? @(:file store)))
        (is (= 2 (count (:results @(:entry store))))
            "run keeps going")))))

(deftest run-note-joins-distinct-notes-of-definitions-in-scope
  (with-old-cache
    (fn [file]
      (let [store (open file {:make-key (key-of "s1")})]
        (is (= "old note new" (cache/run-note store "new" ["f"])))
        (is (= "old note" (cache/run-note store "old note" ["f"])))
        (is (nil? (cache/run-note store nil ["g"]))
            "note of other definition left out")))))

(deftest project-cache-needs-directory
  (is (nil? (cache/project-cache nil "." 'app.core ['app.core-test] {})))
  (let [{:keys [file make-key]} (cache/project-cache ".mutate-cache" "." 'app.core ['app.core-test] {:timeout 9})]
    (is (= (cache/cache-file ".mutate-cache" 'app.core) file))
    (is (= {:all-tests false
            :timeout 9}
           (:options (make-key))))))

(defn- summary-of [& mutants] {:mutants (vec mutants)})

(deftest with-progress-matches-last-run-by-place
  (let [{:keys [mutants progress]} (cache/with-progress
                                     (summary-of {:id "a"
                                                  :outcome :killed}
                                                 {:id "b"
                                                  :outcome :survived}
                                                 {:id "c"
                                                  :outcome :no-coverage}
                                                 {:id "d"
                                                  :outcome :timeout}
                                                 {:id "e"
                                                  :outcome :killed}
                                                 {:id "f"
                                                  :outcome :survived})
                                     {:tests {}
                                      :previous-tests {}
                                      :previous {"pa" :survived
                                                 "pb" :no-coverage
                                                 "pc" :killed
                                                 "pd" :survived
                                                 "pe" :timeout
                                                 "gone" :passed}}
                                     {"a" "pa"
                                      "b" "pb"
                                      "c" "pc"
                                      "d" "pd"
                                      "e" "pe"
                                      "f" "pf"})]
    (is (= [nil :still-open :new nil nil nil] (map :since-last-run mutants))
        "gap last run did not have gets no tag")
    (is (= {:closed ["a"]
            :new 1
            :still-open 1
            :not-run-before 1}
           progress)
        "gap now timed out, caught that was no gap, or out of this run is not closed")))

(deftest with-progress-leaves-first-run-alone
  (is (= (summary-of {:id "b"
                      :outcome :survived})
         (cache/with-progress (summary-of {:id "b"
                                           :outcome :survived})
           {:previous nil}
           {"b" "pb"}))))

(deftest cache-file-is-named-after-target
  (is (str/ends-with? (str (cache/cache-file ".mutate-cache" 'app.core)) ".mutate-cache/app.core.edn")))

(deftest record-marks-run-as-having-recorded-outcome
  (let [store (cache/open! {})]
    (is (false? @(:recorded? store)))
    (cache/record! store (outcome "f/1" "p1") {} nil)
    (is (true? @(:recorded? store)))))

(deftest forget-drops-outcome-of-one-mutant-from-store-and-file
  (with-old-cache
    (fn [file]
      (let [store (open file {:make-key (key-of "s1")})]
        (is (= :dropped (cache/forget! store (mutant "f/1:2/if->if-not" "p2"))))
        (is (= (dissoc old-results "f/1:2/if->if-not") (:results (read-cache file))))
        (is (= (dissoc old-results "f/1:2/if->if-not") (:results @(:entry store))))))))

(deftest forget-in-fresh-run-drops-outcome-from-file-and-keeps-rest
  (with-old-cache
    (fn [file]
      (let [before (read-cache file)
            store (open file {:make-key (key-of "s1")
                              :fresh true})]
        (cache/forget! store (mutant "f/1:1/when->when-not" "p1"))
        (is (= (update before :results dissoc "f/1:1/when->when-not") (read-cache file))
            "stale outcome on disk goes, the rest stays as it was")
        (is (= :resume (:mode (open file {:make-key (key-of "s1")}))))
        (is (not (contains? (:results @(:entry (open file {:make-key (key-of "s1")}))) "f/1:1/when->when-not"))
            "next run runs mutant again")))))

(deftest forget-after-start-over-drops-outcome-by-place-for-iterate
  (with-old-cache
    (fn [file]
      (let [store (open file {:make-key (key-of "s2")})]
        (cache/forget! store (mutant "f/9:1/when->when-not" "p1"))
        (is (not-any? #(= "p1" (:place %)) (-> file read-cache :results vals))
            "old id differs, but place is the same")
        (is (not (contains? (:results @(:entry (open file {:make-key (key-of "s2")
                                                           :current-places (constantly {"p1" "f/9:1/when->when-not"})
                                                           :iterate true})))
                            "f/9:1/when->when-not"))
            "--iterate has no outcome left to reuse")))))

(deftest forget-of-mutant-file-does-not-hold-leaves-file-alone
  (with-old-cache
    (fn [file]
      (let [before (slurp file)
            writes (atom [])
            store (assoc (open file {:make-key (key-of "s2")})
                         :write-whole #(swap! writes conj [%1 %2]))]
        (.setLastModified file 1000000)
        (is (= :absent (cache/forget! store (mutant "g/1:1/when->when-not" "q1"))))
        (is (empty? @writes))
        (is (= before (slurp file)))
        (is (= 1000000 (.lastModified file))
            "nothing written")))))

(deftest forget-matches-on-id-when-place-differs
  (with-old-cache
    (fn [file]
      (let [store (open file {:make-key (key-of "s1")})]
        (cache/forget! store (mutant "f/1:2/if->if-not" "p-other"))
        (is (= (dissoc old-results "f/1:2/if->if-not") (:results (read-cache file))))))))

(deftest forget-reports-failure-and-leaves-file-alone-when-it-holds-no-cache
  (doseq [[content why] [["{:key" "file cannot be read"]
                         [(pr-str {:key {}
                                   :results [["f/1:1/when->when-not" {:outcome :failed
                                                                      :place "p1"}]]})
                          "results are no map"]]]
    (with-old-cache
      (fn [file]
        (let [writes (atom [])
              store (assoc (open file {:make-key (key-of "s1")})
                           :write-whole #(swap! writes conj [%1 %2]))]
          (spit file content)
          (.setLastModified file 1000000)
          (is (= :failed (cache/forget! store (mutant "f/1:1/when->when-not" "p1"))))
          (is (= (dissoc old-results "f/1:1/when->when-not") (:results @(:entry store))))
          (is (empty? @writes))
          (is (= content (slurp file))
              why)
          (is (= 1000000 (.lastModified file))
              why))))))

(deftest forget-of-a-missing-file-drops-the-memory-outcome-and-writes-nothing
  (with-old-cache
    (fn [file]
      (let [writes (atom [])
            store (assoc (open file {:make-key (key-of "s1")})
                         :write-whole #(swap! writes conj [%1 %2]))]
        (is (.delete file))
        (is (= :absent (cache/forget! store (mutant "f/1:1/when->when-not" "p1"))))
        (is (= (dissoc old-results "f/1:1/when->when-not") (:results @(:entry store))))
        (is (empty? @writes))
        (is (not (.exists file)))))))

(deftest forget-without-a-cache-file-drops-only-the-memory-outcome
  (let [store (cache/open! {})]
    (swap! (:entry store) assoc :results old-results)
    (is (= :absent (cache/forget! store (mutant "f/1:1/when->when-not" "p1"))))
    (is (= (dissoc old-results "f/1:1/when->when-not") (:results @(:entry store))))))

(deftest forget-reports-failure-when-the-cache-folder-cannot-be-searched
  (with-old-cache
    (fn [file]
      (let [before (slurp file)
            writes (atom [])
            store (assoc (open file {:make-key (key-of "s1")})
                         :write-whole #(swap! writes conj [%1 %2]))]
        (fixtures/with-unsearchable (.getParentFile file)
          #(do (is (= :failed (cache/forget! store (mutant "f/1:1/when->when-not" "p1"))))
               (is (= (dissoc old-results "f/1:1/when->when-not") (:results @(:entry store))))
               (is (empty? @writes))))
        (is (= before (slurp file)))))))

(deftest forget-reports-failure-after-record-could-not-write-another-outcome
  (with-old-cache
    (fn [file]
      (let [before (slurp file)
            writes (atom [])
            store (assoc (open file {:make-key (key-of "s1")})
                         :write-whole (fn [path _]
                                        (swap! writes conj path)
                                        (throw (java.io.IOException. "disk full"))))]
        (with-out-str (cache/record! store (outcome "f/1:1/when->when-not" "p1") {} nil))
        (is (nil? @(:file store)))
        (is (= :failed (cache/forget! store (mutant "f/1:2/if->if-not" "p2"))))
        (is (not (contains? (:results @(:entry store)) "f/1:2/if->if-not")))
        (is (= [file] @writes))
        (is (= before (slurp file)))))))

(deftest forget-reports-a-failed-write-and-still-drops-the-memory-outcome
  (with-old-cache
    (fn [file]
      (let [before (slurp file)
            writes (atom [])
            store (assoc (open file {:make-key (key-of "s1")})
                         :write-whole (fn [path text]
                                        (swap! writes conj [path (edn/read-string text)])
                                        (throw (java.io.IOException. "disk full"))))
            output (with-out-str
                     (is (= :failed (cache/forget! store (mutant "f/1:1/when->when-not" "p1")))))]
        (is (= [[file (update (edn/read-string before) :results dissoc "f/1:1/when->when-not")]] @writes))
        (is (= (dissoc old-results "f/1:1/when->when-not") (:results @(:entry store))))
        (is (nil? @(:file store)))
        (is (= before (slurp file)))
        (is (str/includes? output "could not be written"))))))

(deftest fresh-ignores-an-unreadable-cache-and-replaces-it-only-after-an-outcome
  (with-old-cache
    (fn [file]
      (spit file "{:key")
      (binding [*out* (java.io.StringWriter.)]
        (let [store (open file {:make-key (key-of "s1")
                                :fresh true})
              m (mutant "f/1:1/when->when-not" "p1")]
          (is (= :fresh (:mode store)))
          (is (= [m] (:to-run (cache/plan-run store [m]))))
          (is (empty? (:reused (cache/plan-run store [m]))))
          (cache/finish! store {} {})
          (is (= "{:key" (slurp file)))
          (cache/record! store (outcome (:id m) (:place m)) {} nil)
          (is (= {(:id m) {:outcome :failed
                           :place "p1"}}
                 (:results (read-cache file)))))))))

(deftest old-last-run-without-test-record-is-not-compared
  (with-old-cache
    (fn [file]
      (let [summary (summary-of {:id "b"
                                 :outcome :survived})
            compared (cache/with-progress summary (open file {:make-key (key-of "s1")}) {"b" "p1"})]
        (is (= (assoc summary :progress {:not-compared :other-tests}) compared))))))

(deftest finish-records-sorted-test-symbols-and-all-tests
  (with-old-cache
    (fn [file]
      (let [store (open file {:make-key #(cache/run-key {:test-nss '[z-test a-test]
                                                         :all-tests true})})]
        (cache/finish! store {"p1" :killed} {})
        (is (= {:test-nss '[a-test z-test]
                :all-tests true}
               (:last-run-tests (read-cache file))))))))

(deftest reordered-test-namespaces-are-comparable
  (with-old-cache
    (fn [file]
      (cache/finish! (open file {:make-key #(cache/run-key {:test-nss '[z-test a-test]})}) {"p1" :killed} {})
      (let [store (open file {:make-key #(cache/run-key {:test-nss '[a-test z-test]})})
            summary (cache/with-progress (summary-of {:id "b"
                                                      :outcome :survived}) store {"b" "p1"})]
        (is (= :new (-> summary :mutants first :since-last-run)))
        (is (= 1 (get-in summary [:progress :new])))))))

(deftest changed-all-tests-is-not-compared
  (with-old-cache
    (fn [file]
      (cache/finish! (open file {:make-key #(cache/run-key {:test-nss '[a-test]})}) {"p1" :survived} {})
      (let [store (open file {:make-key #(cache/run-key {:test-nss '[a-test]
                                                         :all-tests true})})
            summary (summary-of {:id "b"
                                 :outcome :killed})]
        (is (= (assoc summary :progress {:not-compared :other-tests})
               (cache/with-progress summary store {"b" "p1"})))))))

(deftest interrupted-run-keeps-test-record-of-last-report
  (with-old-cache
    (fn [file]
      (cache/finish! (open file {:make-key #(cache/run-key {:test-nss '[a-test]})}) {"p1" :killed} {})
      (cache/record! (open file {:make-key #(cache/run-key {:test-nss '[b-test]})}) (outcome "b" "p1") {} nil)
      (let [store (open file {:make-key #(cache/run-key {:test-nss '[b-test]})})]
        (is (= {:test-nss '[a-test]
                :all-tests false}
               (:previous-tests store)))
        (is (= {:not-compared :other-tests}
               (:progress (cache/with-progress (summary-of {:id "b"
                                                            :outcome :survived}) store {"b" "p1"}))))))))

(defn- with-baseline-inputs [f]
  (fixtures/with-temp-dir
    (fn [root]
      (fixtures/with-project "labels"
        (fn []
          (doseq [[n text] [['mutacio.fixtures.target fixtures/target-source]
                            ['mutacio.fixtures.target-test fixtures/target-tests]]]
            (fixtures/write! root (fixtures/project-path n) text))
          (f root #(cache/baseline-inputs root ['mutacio.fixtures.target-test] %)))))))

(deftest baseline-key-changes-with-every-source-byte
  (with-baseline-inputs
    (fn [root inputs]
      (let [before (inputs {})]
        (spit (io/file root (fixtures/project-path 'mutacio.fixtures.target)) "\n; source edit\n" :append true)
        (let [after (inputs {})]
          (is (not= (:key before) (:key after))))))))

(deftest baseline-key-changes-with-every-test-byte
  (with-baseline-inputs
    (fn [root inputs]
      (let [before (inputs {})]
        (spit (io/file root (fixtures/project-path 'mutacio.fixtures.target-test)) "\n; test edit\n" :append true)
        (let [after (inputs {})]
          (is (not= (:key before) (:key after))))))))

(deftest baseline-key-changes-with-resources
  (with-baseline-inputs
    (fn [root inputs]
      (fixtures/write! root "resources/input.edn" "{:answer 41}")
      (let [before (inputs {})]
        (fixtures/write! root "resources/input.edn" "{:answer 42}")
        (is (not= (:key before) (:key (inputs {}))))))))

(deftest baseline-key-changes-with-dependencies
  (with-baseline-inputs
    (fn [root inputs]
      (fixtures/write! root "deps.edn" "{:paths [\"src\"]}")
      (let [before (inputs {})]
        (fixtures/write! root "deps.edn" "{:paths [\"src\" \"test\"]}")
        (is (not= (:key before) (:key (inputs {}))))))))

(deftest baseline-key-changes-with-unplaced-source-files
  (with-baseline-inputs
    (fn [root inputs]
      (let [before (inputs {})]
        (fixtures/write! root "src/new.clj" "(def answer 42)")
        (is (not= (:key before) (:key (inputs {}))))))))

(deftest baseline-key-changes-with-runner-sources
  (with-baseline-inputs
    (fn [_ inputs]
      (is (not= (with-redefs [cache/runner-version (constantly "before")] (:key (inputs {})))
                (with-redefs [cache/runner-version (constantly "after")] (:key (inputs {}))))))))

(deftest baseline-key-changes-with-classpath
  (with-baseline-inputs
    (fn [root inputs]
      (let [cp (System/getProperty "java.class.path")
            before (inputs {})]
        (try
          (System/setProperty "java.class.path" (str cp java.io.File/pathSeparator (io/file root "new-path")))
          (is (not= (:key before) (:key (inputs {}))))
          (finally (System/setProperty "java.class.path" cp)))))))

(deftest baseline-key-changes-with-timeout
  (with-baseline-inputs
    (fn [_ inputs]
      (is (not= (:key (inputs {})) (:key (inputs {:timeout 1000})))))))

(def ^:private saved-baseline
  {:ms 10
   :write-hashes {}
   :created-folders #{}
   :guarded? false
   :covered {:tests {['mutacio.fixtures.target 'label] #{'mutacio.fixtures.target-test/labels}}
             :recorded #{['mutacio.fixtures.target 'label]}
             :reached-outside #{}
             :hooked? false
             :test-count 1
             :test-ms {'mutacio.fixtures.target-test/labels 4}}})

(deftest baseline-record-round-trips-through-edn
  (with-baseline-inputs
    (fn [root inputs]
      (let [file (cache/baseline-file (io/file root "cache") {})
            inputs (inputs {})]
        (cache/write-baseline! file inputs (assoc saved-baseline :baseline-write-check-ms 3))
        (is (= (merge inputs saved-baseline) (cache/read-baseline file)))
        (is (not (contains? (cache/read-baseline file) :baseline-ms)))
        (is (not (contains? (cache/read-baseline file) :baseline-write-check-ms)))))))

(deftest baseline-record-write-failure-warns-and-continues
  (with-baseline-inputs
    (fn [root inputs]
      (let [folder (io/file root "is-a-file")]
        (spit folder "")
        (let [output (with-out-str (cache/write-baseline! (cache/baseline-file folder {}) (inputs {}) saved-baseline))]
          (is (re-find #"Warning: the cache .* could not be written" output)))))))

(deftest baseline-record-does-not-overwrite-outcomes-for-namespace-baseline
  (with-baseline-inputs
    (fn [root inputs]
      (let [dir (io/file root "cache")
            outcomes (cache/cache-file dir 'baseline)
            record (cache/baseline-file dir {})]
        (fixtures/write! dir "baseline.edn" "{:key {} :results {}}")
        (cache/write-baseline! record (inputs {}) saved-baseline)
        (is (= {:key {}
                :results {}}
               (edn/read-string (slurp outcomes))))
        (is (= (:covered saved-baseline) (:covered (cache/read-baseline record))))))))

(deftest baseline-record-files-are-specific-to-the-coverage-key
  (fixtures/with-temp-dir
    (fn [root]
      (let [a (cache/baseline-file root {:targets ['a]})
            b (cache/baseline-file root {:targets ['b]})]
        (is (not= a b))
        (is (= a (cache/baseline-file root {:targets ['a]})))
        (is (= root (.getParentFile a)))))))

(deftest baseline-record-pruning-keeps-eight-records-and-the-current-one
  (with-baseline-inputs
    (fn [root inputs]
      (let [dir (io/file root "cache")
            inputs (inputs {})
            records (mapv #(cache/baseline-file dir {:key %}) (range 10))
            current (first records)]
        (doseq [[i file] (map-indexed vector records)]
          (fixtures/write! dir (.getName file) "old")
          (.setLastModified file (+ 1000 i)))
        (fixtures/write! dir "outcomes.edn" "keep")
        (fixtures/write! dir ".baseline-unrelated.edn" "keep")
        (cache/write-baseline! current inputs saved-baseline)
        (is (= #{current (nth records 3) (nth records 4) (nth records 5) (nth records 6) (nth records 7) (nth records 8) (nth records 9)}
               (set (filter #(.exists ^java.io.File %) records))))
        (is (= "keep" (slurp (io/file dir "outcomes.edn"))))
        (is (= "keep" (slurp (io/file dir ".baseline-unrelated.edn"))))))))

(deftest baseline-record-preserves-file-write-hashes
  (with-baseline-inputs
    (fn [root inputs]
      (let [file (cache/baseline-file root {})
            baseline (assoc saved-baseline :write-hashes {"note.txt" "bytes-hash"})]
        (cache/write-baseline! file (inputs {}) baseline)
        (is (= (:write-hashes baseline) (:write-hashes (cache/read-baseline file))))))))

(deftest baseline-record-preserves-created-folders-and-the-guard-status
  (with-baseline-inputs
    (fn [root inputs]
      (let [file (cache/baseline-file root {})
            baseline (assoc saved-baseline :created-folders #{"resources/generated/"} :guarded? true)]
        (cache/write-baseline! file (inputs {}) baseline)
        (is (= (:created-folders baseline) (:created-folders (cache/read-baseline file))))
        (is (true? (:guarded? (cache/read-baseline file))))))))

(deftest invalid-baseline-records-are-rejected
  (with-baseline-inputs
    (fn [root inputs]
      (let [entry (merge (inputs {}) saved-baseline)
            file (cache/baseline-file root {})]
        (doseq [[path value] [[[:key] nil]
                              [[:created-folders] nil] [[:created-folders] []] [[:created-folders] #{:bad}]
                              [[:guarded?] nil] [[:guarded?] :yes]
                              [[:write-hashes] nil] [[:write-hashes] {:bad "hash"}] [[:write-hashes] {"path" 1}]
                              [[:ms] "slow"] [[:ms] -1] [[:covered] nil]
                              [[:covered :tests] nil] [[:covered :tests] {'bad #{}}]
                              [[:covered :tests] {['a] #{}}] [[:covered :tests] {['a "b"] #{}}]
                              [[:covered :tests] {['a 'b] []}] [[:covered :tests] {['a 'b] #{'unqualified}}]
                              [[:covered :recorded] []] [[:covered :recorded] #{'bad}]
                              [[:covered :reached-outside] []] [[:covered :reached-outside] #{'bad}]
                              [[:covered :hooked?] nil] [[:covered :test-count] -1]
                              [[:covered :test-ms] nil] [[:covered :test-ms] {'unqualified 0}]
                              [[:covered :test-ms] {'a/b "slow"}] [[:covered :test-ms] {'a/b -1}] [[:covered :test-ms] {'a/b 0
                                                                                                                        'unqualified 0}]
                              [[:covered :test-ms] {'a/b 0
                                                    'c/d "slow"}]
                              [[:covered :test-ms] {'a/b 0
                                                    'c/d -1}]
                              [[:covered :tests] {['a 'b] #{'a/t}
                                                  ['a 'c] #{'unqualified}}]
                              [[:covered :tests] {['a 'b] #{'a/t 'unqualified}}]
                              [[:covered :recorded] #{['a 'b] 'bad}] [[:covered :reached-outside] #{['a 'b] 'bad}]]]
          (spit file (pr-str (assoc-in entry path value)))
          (let [read (atom :not-read)
                output (with-out-str (reset! read (cache/read-baseline file)))]
            (is (nil? @read) (str path " " value))
            (is (str/includes? output "it holds no baseline record") (str path " " value))))))))

(deftest a-failed-baseline-write-keeps-older-records
  (with-baseline-inputs
    (fn [root inputs]
      (let [pruned (atom false)
            output (with-out-str
                     (with-redefs [apply/write-whole (fn [& _] (throw (java.io.IOException. "cannot write")))
                                   cache/prune-baselines! (fn [_] (reset! pruned true))]
                       (cache/write-baseline! (cache/baseline-file root {}) (inputs {}) saved-baseline)))]
        (is (not @pruned))
        (is (str/includes? output "could not be written"))))))

(deftest a-pruning-failure-keeps-the-new-baseline-record
  (with-baseline-inputs
    (fn [root inputs]
      (let [file (cache/baseline-file root {})
            output (with-out-str
                     (with-redefs [cache/prune-baselines! (fn [_] (throw (java.io.IOException. "cannot remove")))]
                       (cache/write-baseline! file (inputs {}) saved-baseline)))]
        (is (= (:covered saved-baseline) (:covered (cache/read-baseline file))))
        (is (str/includes? output "old baseline records could not be removed: cannot remove"))))))

(deftest a-baseline-can-record-zero-time
  (with-baseline-inputs
    (fn [root inputs]
      (let [file (cache/baseline-file root {})
            baseline (-> saved-baseline (assoc :ms 0) (assoc-in [:covered :test-ms 'mutacio.fixtures.target-test/labels] 0))]
        (cache/write-baseline! file (inputs {}) baseline)
        (is (= 0 (:ms (cache/read-baseline file))))
        (is (= 0 (get-in (cache/read-baseline file) [:covered :test-ms 'mutacio.fixtures.target-test/labels])))))))

(deftest baseline-record-file-names-ignore-print-limits
  (fixtures/with-temp-dir
    (fn [root]
      (let [key {:a {:nested [1 2]}
                 :b 3}
            expected (cache/baseline-file root key)]
        (binding [*print-length* 1 *print-level* 1]
          (is (= expected (cache/baseline-file root key))))))))

(deftest baseline-record-accepts-no-recorded-calls
  (fixtures/with-temp-dir
    (fn [root]
      (let [file (cache/baseline-file root {})
            inputs {:key {}}
            baseline {:ms 0
                      :write-hashes {}
                      :created-folders #{}
                      :guarded? false
                      :covered {:tests {}
                                :recorded #{}
                                :reached-outside #{}
                                :hooked? false
                                :test-count 0
                                :test-ms {}}}]
        (cache/write-baseline! file inputs baseline)
        (is (= (merge inputs baseline) (cache/read-baseline file)))))))

(deftest baseline-key-treats-relative-and-absolute-classpaths-equally
  (with-baseline-inputs
    (fn [_ inputs]
      (let [cp (System/getProperty "java.class.path")
            before (inputs {})]
        (try
          (System/setProperty "java.class.path" (str/join java.io.File/pathSeparator (map #(.getCanonicalPath (io/file %)) (str/split cp (re-pattern java.io.File/pathSeparator)))))
          (is (= (:key before) (:key (inputs {}))))
          (finally (System/setProperty "java.class.path" cp)))))))

(defn- hint-inputs []
  {:key {:version 7
         :runner "runner"
         :classpath ["classes"]
         :targets '[target]
         :test-nss ["tests"]
         :options {:all-tests false
                   :timeout nil}
         :sources "before"
         :baseline-mode :serial}})

(deftest timing-hints-survive-changed-hashes-and-return-only-test-times
  (fixtures/with-temp-dir
    (fn [root]
      (let [inputs (hint-inputs)
            file (cache/baseline-file root (:key inputs))]
        (cache/write-baseline! file inputs saved-baseline)
        (let [changed (-> inputs (assoc-in [:key :sources] "after") (assoc-in [:key :runner] "changed runner hash") (assoc-in [:key :baseline-mode] :jobs) (assoc-in [:key :jobs] 4))]
          (is (= (get-in saved-baseline [:covered :test-ms]) (cache/baseline-timing-hints root changed)))
          (is (nil? (cache/read-baseline (cache/baseline-file root (:key changed)))))
          (is (= (merge inputs saved-baseline) (cache/read-baseline file))))))))

(deftest timing-hints-require-compatible-identities-schema-classpath-and-options
  (fixtures/with-temp-dir
    (fn [root]
      (let [inputs (hint-inputs)]
        (cache/write-baseline! (cache/baseline-file root (:key inputs)) inputs saved-baseline)
        (doseq [[key value] [[:version 8] [:classpath ["elsewhere"]] [:targets '[other]]
                             [:test-nss ["other-tests"]] [:options {:timeout 1000
                                                                    :all-tests false}]]]
          (is (nil? (cache/baseline-timing-hints root (assoc-in inputs [:key key] value))) (str key)))
        (is (nil? (cache/baseline-timing-hints root {:key {}})))))))

(deftest timing-hints-use-the-most-recent-compatible-record
  (fixtures/with-temp-dir
    (fn [root]
      (let [old (hint-inputs)
            newer (assoc-in old [:key :sources] "newer")
            incompatible (assoc-in old [:key :targets] '[unrelated])
            old-file (cache/baseline-file root (:key old))
            new-file (cache/baseline-file root (:key newer))
            other-file (cache/baseline-file root (:key incompatible))
            new-times {'mutacio.fixtures.target-test/labels 9}]
        (cache/write-baseline! old-file old saved-baseline)
        (cache/write-baseline! new-file newer (assoc-in saved-baseline [:covered :test-ms] new-times))
        (cache/write-baseline! other-file incompatible saved-baseline)
        (.setLastModified old-file 1000)
        (.setLastModified new-file 2000)
        (.setLastModified other-file 3000)
        (is (= new-times (cache/baseline-timing-hints root old)))))))

(deftest corrupt-timing-hints-fall-back-to-an-older-record-or-no-hint
  (fixtures/with-temp-dir
    (fn [root]
      (let [inputs (hint-inputs)
            file (cache/baseline-file root (:key inputs))
            newer (assoc-in inputs [:key :sources] "newer")
            corrupt-file (cache/baseline-file root (:key newer))]
        (is (nil? (cache/baseline-timing-hints root inputs)))
        (cache/write-baseline! file inputs saved-baseline)
        (.setLastModified file 1000)
        (doseq [content ["invalid {" (pr-str (assoc-in (merge newer saved-baseline) [:covered :test-ms] {'tests/a -1}))
                         (pr-str (assoc-in (merge newer saved-baseline) [:covered :test-ms] {'tests/a ##Inf}))]]
          (spit corrupt-file content)
          (.setLastModified corrupt-file 2000)
          (is (= (get-in saved-baseline [:covered :test-ms]) (cache/baseline-timing-hints root inputs))))
        (.delete file)
        (is (nil? (cache/baseline-timing-hints root inputs)))))))

(deftest timing-hint-lookup-and-packing-report-current-costs-after-an-edit
  (fixtures/with-project "labels"
    (fn []
      (fixtures/with-temp-dir
        (fn [root]
          (let [inputs (hint-inputs)
                changed (assoc-in inputs [:key :sources] "after")]
            (cache/write-baseline! (cache/baseline-file root (:key inputs)) inputs saved-baseline)
            (let [plan (run/plan-jobs '[mutacio.fixtures.target-test] 2 #(cache/baseline-timing-hints root changed))
                  baseline (run/baseline {'mutacio.fixtures.target ["label"]} plan nil)]
              (is (true? (:baseline-timing-hints? baseline)))
              (is (every? #(contains? (:baseline-stages baseline) %) [:timing-hint-ms :inventory-ms :grouping-ms :jobs-ms :merge-ms]))
              (is (= 1 (get-in baseline [:covered :test-count])))
              (is (= '#{mutacio.fixtures.target-test/labels} (get-in baseline [:covered :tests '[mutacio.fixtures.target label]]))))))))))

(deftest job-work-and-planning-times-stay-out-of-the-stored-baseline
  (fixtures/with-temp-dir
    (fn [root]
      (let [inputs (hint-inputs)
            file (cache/baseline-file root (:key inputs))]
        (cache/write-baseline! file inputs (assoc saved-baseline :baseline-job-times [{:id 1
                                                                                       :work-ms 5}]
                                                  :baseline-timing-hints? true :capture-provenance []
                                                  :baseline-stages {:merge-ms 1
                                                                    :grouping-ms 2
                                                                    :timing-hint-ms 1}))
        (is (= (merge inputs saved-baseline) (cache/read-baseline file)))))))

(deftest baseline-timeout-stays-out-of-outcome-and-baseline-cache-keys
  (fixtures/with-temp-dir
    (fn [root]
      (fixtures/write! root "src/app.clj" "(ns app)")
      (doseq [key-fn [cache/project-key cache/baseline-inputs]
              options [{} {:timeout 100}]]
        (is (= (key-fn root '[app-test] options)
               (key-fn root '[app-test] (assoc options :baseline-timeout 250)))))
      (is (= (cache/run-key {:sources "source"
                             :runner "runner"
                             :test-nss '[app-test]})
             (cache/run-key {:sources "source"
                             :runner "runner"
                             :test-nss '[app-test]
                             :baseline-timeout 250}))))))

(deftest outcomes-without-tests-are-never-reused
  (fixtures/with-temp-dir
    (fn [dir]
      (let [file (io/file dir "cache.edn")
            options {:make-key (key-of "s1")}
            store (open file options)
            skipped (outcome "skip" "skip-place" :outcome :no-coverage :tests-run? false)
            ordinary (outcome "ordinary" "ordinary-place" :outcome :no-coverage)
            tested (outcome "tested" "tested-place" :outcome :failed :tests-run? true)]
        (cache/record! store ordinary {} nil)
        (cache/record! store tested {} nil)
        (cache/record! store (dissoc skipped :tests-run?) {} nil)
        (cache/record! store skipped {"unused" {:kind :uncovered}} nil)
        (is (= #{"ordinary" "tested"} (-> file read-cache :results keys set)))
        (cache/finish! store {"skip-place" :no-coverage} {})
        (let [next-store (open file options)
              plan (cache/plan-run next-store [skipped ordinary tested])]
          (is (= [skipped] (:to-run plan)))
          (is (= {"ordinary" {:outcome :no-coverage
                              :place "ordinary-place"}
                  "tested" {:outcome :failed
                            :place "tested-place"}}
                 (:reused plan)))
          (is (= (:key store) (:key next-store)))
          (is (= {"skip-place" :no-coverage} (:previous next-store))))))))
