(ns mutacio.cache
  "Keep each mutant's outcome in a file, so the next run of the same code reuses it.

  A run that stopped goes on where it ended, --iterate reuses the caught and unviable outcomes
  after a change and runs the rest. A run compares its gaps with the last run only when both ran
  the same test namespaces with the same -a setting. A cached outcome is used only
  when the sources, the test namespaces, the runner and the options are the same, as the key
  records; --iterate allows other sources. The run writes the whole file again after each
  outcome."
  {:mutate/skip "the runner uses it to test each mutant, so a mutant here can break the run"}
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [mutacio.apply :as apply]
   [mutacio.git :as git]
   [mutacio.parser :as parser]
   [rewrite-clj.zip :as z]))

(def default-dir
  "Where the cache files go, one for each target namespace, in the directory the command runs from."
  ".mutate-cache")

(defn cache-file [dir target]
  (io/file dir (str target ".edn")))

(defn mutant-id
  "Name `mutant` the same way in each run of the same source, such as `holds-focus?/490:43/remove->filter`.

  The definition, the place and the swap name one mutant; the swap also tells a body mutant
  (`body->nil`) from a number or an operator at the same place."
  [{:keys [def row col from to]}]
  (str def "/" row ":" col "/" from "->" (pr-str to)))

(defn- digest-hex [^java.security.MessageDigest digest]
  (format "%064x" (BigInteger. 1 (.digest digest))))

(defn bytes-hash
  "Hash `content`, a byte array, with SHA-256, as 64 hex digits."
  [^bytes content]
  (digest-hex (doto (java.security.MessageDigest/getInstance "SHA-256") (.update content))))

(defn text-hash
  "Hash `text` with SHA-256, as 64 hex digits."
  [^String text]
  (bytes-hash (.getBytes text "UTF-8")))

(defn- files-hash
  "Hash each of `files`, [name bytes] pairs, as its name, its length and its bytes, so no text can move between files."
  [files]
  (let [digest (java.security.MessageDigest/getInstance "SHA-256")]
    (doseq [[file-name ^bytes content] files]
      (.update digest (.getBytes (str file-name "\n" (alength content) "\n") "UTF-8"))
      (.update digest content))
    (digest-hex digest)))

(defn- definition-of [{:keys [wrapper form-loc]}]
  (or wrapper form-loc))

(defn with-ids
  "Add to each of `mutants` its :id, which the reports show, and its :place, which --iterate and the progress match.

  The place is the hash of the text of the mutant's top-level definition, its row and column
  from the definition's start, and its swap, so it stays when lines move above the definition
  and changes when the definition's text changes. Each definition is hashed once."
  [mutants]
  (into []
        (mapcat (fn [same-definition]
                  ; mutate: skip first: every mutant of the group has this definition
                  (let [definition (definition-of (first same-definition))
                        form-hash (text-hash (z/string definition))
                        [start-row start-col] (parser/position definition)]
                    (for [{:keys [row col from to]
                           :as mutant} same-definition]
                      (assoc mutant
                             :id (mutant-id mutant)
                             :place (str form-hash "/" (- row start-row) ":" (- col start-col) "/" from "->"
                                         (pr-str to)))))))
        (partition-by (comp parser/position definition-of) mutants)))

(def source-roots
  "The files and trees, from the directory the command runs from, whose change makes a cached outcome stale.

  They cover the code, the resources and the usual test inputs. The classpath directories under
  that directory count too, by [[classpath-roots]]."
  ["README.md" "deps.edn" "dev" "docs" "resources" "src" "test" "test-projects"])

(defn classpath-roots
  "Return the directories of `class-path`, as `java.class.path` writes it, that lie under `root`, relative to it.

  A jar, or a directory outside `root`, is left out: the key holds what the project's own
  files say."
  [class-path root]
  (let [root-path (.toPath (.getCanonicalFile (io/file root)))]
    (->> (str/split class-path (re-pattern (java.util.regex.Pattern/quote java.io.File/pathSeparator)))
         (map #(.getCanonicalFile (io/file %)))
         (filter #(.isDirectory ^java.io.File %))
         (map #(.toPath ^java.io.File %))
         (filter #(.startsWith ^java.nio.file.Path % root-path))
         (map #(let [relative (str (.relativize root-path %))]
                 (if (str/blank? relative) "." relative))))))

(defn- git-files
  "Return the paths under `roots` of `root` that git sees: tracked, or untracked and not ignored.

  Return nil when git fails or lists nothing, so the caller walks the files instead."
  [root roots]
  (try
    (let [{:keys [exit out]} (apply git/git (str root) "ls-files" "-z" "--cached" "--others" "--exclude-standard" "--"
                                    roots)]
      (when (zero? exit)
        (seq (remove str/blank? (str/split out #"\u0000")))))
    (catch Exception _ nil)))

(def ^:private never-hashed
  "The directories the walk outside git leaves out: git's own, and the cache's."
  #{".git" default-dir})

(defn- walked-files
  "Return the paths of every file under `roots` of `root`, for a directory git does not know, without `never-hashed`."
  [root roots]
  (let [root-path (.toPath (.getCanonicalFile (io/file root)))]
    (->> roots
         (mapcat #(file-seq (.getCanonicalFile (io/file root %))))
         (filter #(.isFile ^java.io.File %))
         (map #(.relativize root-path (.toPath ^java.io.File %)))
         (remove #(contains? never-hashed (str (.getName ^java.nio.file.Path % 0))))
         (map str))))

(defn- source-files [root roots]
  (->> (or (git-files root roots) (walked-files root roots))
       (filter #(.isFile (io/file root %)))
       distinct
       sort))

(defn sources-hash
  "Hash the path and the bytes of every file under `roots` of `root` that git sees, in path order.

  Git leaves out ignored files, such as `.DS_Store` or a generated report. Outside git, every
  file counts."
  [root roots]
  (try
    (->> (source-files root roots)
         (map (fn [path] [path (java.nio.file.Files/readAllBytes (.toPath (io/file root path)))]))
         files-hash)
    (catch Exception e
      (throw (ex-info (str "reading the sources under " root " failed: " (ex-message e)) {} e)))))

(def ^:private page-file
  "The runner file that only draws the page, and so changes no outcome."
  "html.clj")

(defn runner-files
  "Find the runner's source files on the classpath: the command line, then each other namespace under `mutacio.`.

  The page code is left out, since it changes no outcome."
  []
  (let [command-line (io/file (io/resource "mutacio/main.clj"))]
    (concat [command-line]
            (->> (.listFiles (.getParentFile command-line))
                 (filter #(str/ends-with? (.getName ^java.io.File %) ".clj"))
                 (remove #(contains? #{(.getName command-line) page-file} (.getName ^java.io.File %)))
                 (sort-by #(.getName ^java.io.File %))))))

(defn runner-version
  "Hash the runner's source files, so a change to the runner makes the next run start over, also with --iterate."
  ([] (runner-version runner-files))
  ([find-files]
   (try
     (files-hash (map (fn [^java.io.File file] [(.getName file) (java.nio.file.Files/readAllBytes (.toPath file))])
                      (find-files)))
     (catch Exception e
       (throw (ex-info (str "reading the runner files failed: " (ex-message e)) {} e))))))

(defn run-key
  "Return what a cached outcome depends on: the sources, the test namespaces the run names, the runner, and the options.

  The test namespaces keep their order: the tests run in it, and a test can change the state that a later one reads."
  [{:keys [sources test-nss runner timeout all-tests]}]
  {:sources sources
   :test-nss (mapv str test-nss)
   :runner runner
   :options {:all-tests (boolean all-tests)
             :timeout timeout}})

(defn project-key
  "Make the key of a run in `root`, the directory the command runs from, against `test-nss` with `options`.

  The sources are every file of [[source-roots]] and of the classpath directories under `root`."
  [root test-nss {:keys [timeout all-tests]}]
  (run-key {:sources (sources-hash root (distinct (concat source-roots
                                                          (classpath-roots (System/getProperty "java.class.path")
                                                                           root))))
            :test-nss test-nss
            :runner (runner-version)
            :timeout timeout
            :all-tests all-tests}))

(defn- warn [message]
  (println (str "Warning: " message)))

(defn- checked-entry
  "Read the cache in `file`, and throw when it cannot be read or holds no cache."
  [file]
  (let [entry (edn/read-string (slurp file))]
    (if (and (map? (:key entry))
             (map? (:results entry))
             (every? #(let [value (get entry %)] (or (nil? value) (map? value))) [:notes :plans :last-run])
             (every? (fn [result]
                       (and (map? result)
                            (contains? #{:failed :passed :no-coverage :unviable :timeout} (:outcome result))
                            (string? (:place result))))
                     (vals (:results entry))))
      entry
      (throw (ex-info "it holds no cache" {})))))

(defn- read-entry
  "Read the cache in `file`, or nil when there is none, or, with a warning, when it cannot be read."
  [file]
  (when (.exists (io/file file))
    (try
      (checked-entry file)
      (catch Exception e
        (warn (str "the cache " file " could not be read, so the run does not use it; its first outcome replaces it: "
                   (ex-message e)))))))

(defn- write-file!
  "Write `data` to the path in the atom `file`, unless an earlier write failed and left it nil.

  A write that fails prints one warning, and the run goes on without the cache."
  [file data write-whole]
  (when-let [path @file]
    (try
      (io/make-parents path)
      (write-whole path (binding [*print-length* nil
                                  *print-level* nil]
                          (pr-str data)))
      (catch Exception e
        (warn (str "the cache " path " could not be written, so the run goes on without it: " (ex-message e)))
        (reset! file nil)))))

(defn- lib-names [spec]
  (cond
    (symbol? spec) #{spec}
    (and (vector? spec) (or (nil? (second spec)) (keyword? (second spec)))) #{(first spec)}
    (sequential? spec) (into #{} (mapcat (fn [child] (map #(symbol (str (first spec) "." %)) (lib-names child)))) (rest spec))
    :else #{}))

(defn- namespace-dependencies [source]
  (try
    (let [loc (z/of-string source)
          forms (parser/written-child-locs (or (z/up loc) loc))
          ns-forms (filter #(= "ns" (some-> % (parser/written-child 0) parser/sym-name)) forms)
          ns-loc (when (= 1 (count ns-forms)) (nth ns-forms 0))
          declaration (when ns-loc (binding [*read-eval* false *data-readers* {} *default-data-reader-fn* nil] (read-string {:read-cond :allow
                                                                                                                             :features #{:clj}} (z/string ns-loc))))
          clauses (filter seq? (drop 2 declaration))
          generators (map #(apply hash-map (rest %)) (filter #(= :gen-class (first %)) clauses))
          dependencies (into (set (keep :impl-ns generators)) (mapcat #(mapcat lib-names (rest %))) (filter #(contains? #{:require :use :require-macros} (first %)) clauses))
          imports (into #{} (mapcat (fn [clause]
                                      (mapcat (fn [spec]
                                                (if (symbol? spec) [spec]
                                                    (map #(symbol (str (first spec) "." %)) (rest spec)))) (rest clause))))
                        (filter #(= :import (first %)) clauses))
          outside (remove #(= ns-loc %) forms)
          nodes (mapcat #(tree-seq (comp seq parser/written-child-locs) parser/written-child-locs %) outside)
          calls (into #{} (keep #(when (contains? #{:list :fn} (z/tag %)) (some-> % (parser/written-child 0) parser/sym-name))) nodes)
          loads? (or (some calls ["require" "use" "load" "load-file" "load-string" "requiring-resolve" "resolve" "ns-resolve" "find-var" "find-ns"])
                     (some #(and (= :reader-macro (z/tag %)) (not (contains? #{"?" "?@"} (some-> % z/down z/string)))) nodes))
          registrations? (some calls ["defmethod" "extend" "extend-type" "extend-protocol" "alter-var-root" "intern" "set!"])]
      {:namespace (when (symbol? (second declaration)) (second declaration))
       :requires dependencies
       :imports imports
       :classes (into #{} (map #(symbol (str (or (:name %) (str/replace (str (second declaration)) "-" "_"))))) generators)
       :registrations? (boolean registrations?)
       :loads? (boolean loads?)})
    (catch Exception _ nil)))

(defn baseline-inputs
  "Hash every namespace file separately and read its dependencies without loading code.

  Files without a readable namespace stay in the key, so a change requires a full baseline."
  [root test-nss options]
  (let [class-path (System/getProperty "java.class.path")
        paths (source-files root (distinct (concat source-roots (classpath-roots class-path root))))
        files (into (sorted-map) (map (fn [path] [(.getCanonicalPath (io/file root path)) (java.nio.file.Files/readAllBytes (.toPath (io/file root path)))])) paths)
        namespace-roots (map #(let [file (io/file %)] (.toPath (.getCanonicalFile (if (.isAbsolute file) file (io/file root %))))) (concat (or (not-empty (:src-dir options)) ["src"]) (or (not-empty (:test-dir options)) ["test"])))
        analyzed (into {} (keep (fn [[path bytes]]
                                  (when (re-find #"\.cljc?$" path)
                                    [path (namespace-dependencies (String. ^bytes bytes "UTF-8"))]))) files)
        declarations (into {} (filter (fn [[path declaration]]
                                        (and (:namespace declaration) (some #(.startsWith (.toPath (io/file path)) ^java.nio.file.Path %) namespace-roots)))) analyzed)
        file-namespaces (update-vals declarations :namespace)
        namespaces (into (sorted-map) (map (fn [[path n]] [n path])) file-namespaces)
        classes (into {} (mapcat (fn [[_ {:keys [namespace classes]}]] (map #(vector % namespace) classes))) declarations)
        graph (reduce (fn [graph [_ {:keys [namespace requires imports]}]]
                        (update graph namespace (fnil into #{}) (into requires (keep classes imports)))) {} declarations)
        reader-nss (into #{} (mapcat (fn [[path bytes]]
                                       (when (contains? #{"data_readers.clj" "data_readers.cljc"} (.getName (io/file path)))
                                         (keep #(some-> % namespace symbol) (vals (edn/read-string (String. ^bytes bytes "UTF-8"))))))) files)
        keyed? (fn [path]
                 (let [declaration (get declarations path)]
                   (or (nil? declaration) (:registrations? declaration) (contains? reader-nss (:namespace declaration)) (= "user.clj" (.getName (io/file path))))))]
    ; mutate: skip 4: any new version separates this schema from earlier records
    {:key {:version 4
           :runner (runner-version)
           :classpath class-path
           :test-nss (vec test-nss)
           :options (:options (run-key options))
           :inputs (files-hash (filter (comp keyed? key) files))}
     :namespaces namespaces
     :file-namespaces file-namespaces
     :graph graph
     :files (update-vals (select-keys files (keys declarations)) bytes-hash)
     :untracked-loads (into #{} (keep (fn [[path declaration]] (when (or (:loads? declaration) (:registrations? declaration) (= "user.clj" (.getName (io/file path)))) path))) analyzed)}))

(defn baseline-file [dir key]
  (io/file dir (str ".baseline-" (text-hash (binding [*print-length* nil *print-level* nil] (pr-str key))) ".edn")))

(defn- definition-key? [x]
  (and (vector? x) (= 2 (count x)) (every? symbol? x)))

(defn- baseline-entry? [{:keys [key namespaces files file-namespaces graph untracked-loads write-hashes namespace-write-hashes covered ms]}]
  (and (map? key) (map? namespaces) (every? symbol? (keys namespaces)) (every? string? (vals namespaces))
       (map? files) (every? string? (keys files)) (every? string? (vals files))
       (map? file-namespaces) (every? string? (keys file-namespaces)) (every? symbol? (vals file-namespaces))
       (map? graph) (every? symbol? (keys graph)) (every? #(and (set? %) (every? symbol? %)) (vals graph))
       (set? untracked-loads) (every? string? untracked-loads)
       (map? namespace-write-hashes) (every? symbol? (keys namespace-write-hashes))
       (every? #(and (map? %) (every? string? (keys %)) (every? string? (vals %))) (vals namespace-write-hashes))
       (map? write-hashes) (every? string? (keys write-hashes)) (every? string? (vals write-hashes))
       (number? ms) (<= 0 ms) (map? covered)
       (map? (:tests covered))
       (every? definition-key? (keys (:tests covered)))
       (every? #(and (set? %) (every? qualified-symbol? %)) (vals (:tests covered)))
       (every? #(and (set? (get covered %)) (every? definition-key? (get covered %))) [:recorded :reached-outside])
       (boolean? (:hooked? covered)) (nat-int? (:test-count covered))
       (map? (:test-ms covered)) (every? qualified-symbol? (keys (:test-ms covered)))
       (every? #(and (number? %) (<= 0 %)) (vals (:test-ms covered)))))

(defn read-baseline
  "Read the baseline record, or ignore an unreadable record with a warning."
  [file]
  (when (.exists (io/file file))
    (try
      (let [entry (edn/read-string (slurp file))]
        (if (baseline-entry? entry)
          entry
          (throw (ex-info "it holds no baseline record" {}))))
      (catch Exception e
        (warn (str "the baseline record " file " could not be read, so the run ignores it: " (ex-message e)))))))

(defn- prune-baselines! [file]
  ;; Per-target JVMs need separate keys, but old selections and classpaths must not grow the cache forever.
  (doseq [old (->> (.listFiles (.getParentFile (io/file file)))
                   (filter #(re-matches #"\.baseline-[0-9a-f]{64}\.edn" (.getName ^java.io.File %)))
                   (remove #(= (io/file file) %))
                   ; mutate: skip >: tied write times have no oldest order; either tied record may be removed
                   (sort-by #(.lastModified ^java.io.File %) >)
                   (drop 7))]
    (java.nio.file.Files/deleteIfExists (.toPath ^java.io.File old))))

(defn write-baseline!
  "Save a successful coverage record with its inputs, using the cache's safe write and warning."
  [file inputs baseline]
  (let [entry (merge inputs (select-keys baseline [:covered :ms :write-hashes :namespace-write-hashes]))]
    (when (baseline-entry? entry)
      (let [destination (atom file)]
        (write-file! destination entry apply/write-whole)
        (when @destination
          (try
            (prune-baselines! file)
            (catch Exception e
              (warn (str "old baseline records could not be removed: " (ex-message e))))))))))

(defn discard-baseline!
  "Remove a record whose partial baseline got stuck, so the next run starts with every test."
  [file]
  (try
    (java.nio.file.Files/deleteIfExists (.toPath (io/file file)))
    (catch Exception e
      (warn (str "the baseline record " file " could not be removed: " (ex-message e))))))

(defn- write!
  "Write what the store holds to its file, with `last-run` as the last run's outcomes, unless an earlier write failed."
  [{:keys [file entry write-whole]} last-run tests]
  (write-file! file (assoc @entry :last-run last-run :last-run-tests tests) write-whole))

(def ^:private gap-outcomes
  "The outcomes, as the report names them, that are test gaps."
  #{:survived :no-coverage})

(defn- kept-by-iterate?
  "Return true when --iterate keeps a cached outcome: caught, or unviable, which no test changes."
  [{:keys [outcome]}]
  (contains? #{:failed :unviable :timeout} outcome))

(defn- iterate-results
  "Return the outcomes of `old-results` that --iterate keeps, under the id each mutant has now, by `current-places`.

  `current-places` maps the :place of each mutant the target has now to its id. An outcome whose
  place no mutant has now is dropped. A kept one is marked :trusted? and loses the name of the
  test that caught it, which may be gone, and whether the target's own tests passed, which may have changed."
  [old-results current-places]
  (into {}
        (keep (fn [[_ {:keys [place]
                       :as result}]]
                (when-let [id (get current-places place)]
                  (when (kept-by-iterate? result)
                    [id (-> result (dissoc :killed-by :own-tests-passed?) (assoc :trusted? true))]))))
        old-results))

(def ^:private key-parts
  [[:sources "the sources"]
   [:test-nss "the test namespaces"]
   [:runner "the runner"]
   [:options "the options (-a or --timeout)"]])

(defn open!
  "Read the cache of the last run from `file`, and decide which of its outcomes this run reuses.

  `make-key` gives this run's key. Which outcomes are kept:

  - the same key: every outcome;
  - `iterate`, with the same test namespaces, runner and options: the caught and unviable ones
    for each mutant whose definition's text and place in it are the same, by
    `current-places`, also when the sources changed. `current-places` is called only then;
  - `fresh`, or another key: none.

  An outcome --iterate kept is marked :trusted?, and only another run with `iterate` reuses it.
  Only a resumed run keeps the test plans and notes. The outcomes the last run reported, by
  place, are kept as :previous for the
  progress. Their sorted test namespace symbols and -a setting are kept as :previous-tests;
  an old cache without them cannot be compared.

  Nothing is written until [[record!]] or [[finish!]]. With no `file`, or when the key cannot be
  made, nothing is read or written."
  [{:keys [file make-key current-places fresh iterate]}]
  (let [key (when file
              (try (make-key)
                   (catch Exception e
                     (warn (str "the cache key could not be made, so the run does not use the cache: "
                                (ex-message e))))))
        file (when key file)
        old (when file (read-entry file))
        old-key (:key old)
        mode (cond
               fresh :fresh
               (and old (= old-key key)) :resume
               (and iterate old (= (dissoc old-key :sources) (dissoc key :sources))) :iterate
               :else :start-over)
        resume? (= :resume mode)]
    {:file (atom file)
     ; Tests can replace the writer's var while this store records outcomes.
     :write-whole apply/write-whole
     :iterate iterate
     :mode mode
     :key key
     :old-key old-key
     :seen-plans (atom {})
     :recorded? (atom false)
     :entry (atom {:key key
                   :results (case mode
                              :resume (:results old)
                              :iterate (iterate-results (:results old) (current-places))
                              {})
                   :plans (if resume? (:plans old {}) {})
                   :notes (if resume? (:notes old {}) {})})
     :tests {:test-nss (vec (sort (map symbol (:test-nss key))))
             :all-tests (get-in key [:options :all-tests])}
     :previous-tests (:last-run-tests old)
     :previous (:last-run old)}))

(defn- start-message
  "Say what this run reuses of the last one, or why it reuses nothing, or nil when there was no last run."
  [{:keys [mode key old-key]} reused to-run]
  (let [reused-count (count reused)
        caught (->> reused vals (filter #(contains? #{:failed :timeout} (:outcome %))) count)
        changed (keep (fn [[part words]] (when (not= (get old-key part) (get key part)) words)) key-parts)
        trust-note (when (some :trusted? (vals reused))
                     (str " --iterate trusts the caught outcomes, though the code changed; a run without it checks"
                          " them, so run one before a merge."))]
    (cond
      (= :fresh mode) "Running every mutant again, as --fresh asks."
      (and old-key (= :start-over mode)) (str "Running every mutant, since " (str/join " and " changed)
                                              " changed since the last run"
                                              (when (= ["the sources"] changed) "; --iterate keeps its caught mutants")
                                              ".")
      (zero? reused-count) nil
      (empty? to-run) (str (if (= 1 reused-count) "The 1 mutant comes" (str "All " reused-count " mutants come"))
                           " from the last run"
                           (if (= :iterate mode)
                             ", as --iterate asks; the tests run once to find which tests reach each definition."
                             ", so no test runs.")
                           trust-note)
      :else (str "Reused the last run's outcome for " reused-count " of " (+ reused-count (count to-run)) " mutants"
                 (when (= :iterate mode)
                   (str " (" caught " caught, " (- reused-count caught) " did not compile), as --iterate asks"))
                 "; running the rest." trust-note))))

(defn plan-run
  "Split `selected` into the outcomes this run reuses, by mutant id, and the mutants it runs.

  Return {:reused {id outcome} :to-run [mutant …] :message …}, where the message says what was
  reused, or is nil. An outcome only --iterate trusts runs again without `iterate`, so a plain
  run checks it. A stuck timeout is caught and reused too."
  [{:keys [entry iterate]
    :as store}
   selected]
  (let [results (:results @entry)
        reused (into {}
                     (keep #(when-let [{:keys [trusted?]
                                        :as result} (get results (:id %))]
                              (when (or iterate (not trusted?)) [(:id %) result])))
                     selected)
        to-run (filterv #(not (contains? reused (:id %))) selected)]
    {:reused reused
     :to-run to-run
     :message (start-message store reused to-run)}))

(defn stop-note
  "Say what the cache keeps for the next run after a run that stopped for `reason`, as `run/run-all` names it.

  `recorded?` is true when the run recorded an outcome before it stopped."
  [reason recorded?]
  (case reason
    :stuck " The cache keeps this caught mutant and the others that finished, so the next run runs the rest."
    :plan-stuck (str (if recorded?
                       " The cache keeps the mutants that finished, but the next run stops here again"
                       " The next run stops here again")
                     " until these tests stop looping.")
    :restore-error " The cache keeps the mutants that finished, this one too, so the next run runs the rest."
    :files-changed " The cache has no outcome of this mutant, so the next run runs it again."
    nil))

(defn- result-entry [{:keys [outcome killed-by at-load? stuck? own-tests-passed? place retried? timeout-ms]}]
  (cond-> {:outcome outcome
           :place place}
    killed-by (assoc :killed-by (str (symbol killed-by)))
    at-load? (assoc :at-load? true)
    stuck? (assoc :stuck? true)
    retried? (assoc :retried? true)
    timeout-ms (assoc :timeout-ms timeout-ms)
    own-tests-passed? (assoc :own-tests-passed? true)))

(defn- plan-entries [plans]
  (update-vals plans (fn [{:keys [kind tests]}]
                       (cond-> {:kind kind}
                         (seq tests) (assoc :tests (mapv #(str (symbol %)) tests))))))

(defn record!
  "Add the outcome of the mutant `result`, the test `plans` so far and the baseline's `note` to the cache, and write it.

  The file is written again after each outcome, so a run that stops early, or is killed, keeps
  every outcome it finished. The last run's outcomes stay as they were until [[finish!]]. Only
  the plans that changed since the last outcome are turned into test names."
  [{:keys [entry previous previous-tests seen-plans recorded?]
    :as store}
   result
   plans
   note]
  (let [changed (into {} (remove (fn [[def-name plan]] (identical? plan (get @seen-plans def-name)))) plans)]
    (reset! seen-plans plans)
    (swap! entry #(-> %
                      (assoc-in [:results (:id result)] (result-entry result))
                      (update :plans merge (plan-entries changed))
                      (cond-> note (assoc-in [:notes (:def result)] note)))))
  (reset! recorded? true)
  (write! store previous previous-tests))

(defn forget!
  "Drop each outcome of `mutant` from the store and from its file, so the next run runs that mutant again.

  An outcome is the mutant's when its id or its place, which --iterate matches, is the
  mutant's. The file keeps every other outcome and its key as they were, also in a run with
  --fresh or one that starts over, whose store holds none of the file's outcomes. When the file
  holds no outcome of the mutant, or is missing or no cache that [[open!]] would read, nothing
  is written."
  [{:keys [entry file write-whole]
    :or {write-whole apply/write-whole}} {:keys [id place]}]
  (let [held? (fn [[result-id result]] (or (= id result-id) (= place (:place result))))
        on-disk (when-let [path @file]
                  (try (checked-entry path) (catch Exception _ nil)))]
    (swap! entry update :results #(into {} (remove held?) %))
    (when (some held? (:results on-disk))
      (write-file! file (update on-disk :results #(into {} (remove held?) %)) write-whole))))

(defn finish!
  "Save the reported outcomes `last-run`, their tests, and the test `plans` the report used.

  Every run that prints its report writes it, in every mode, so a run that reused every outcome
  still saves its key, what it reported and the tests of each definition, which a later run
  that runs no baseline shows. A run that reported nothing, such as one whose scope is empty,
  leaves the file as it was."
  [{:keys [entry tests]
    :as store}
   last-run
   plans]
  (when (seq last-run)
    (swap! entry update :plans merge (plan-entries plans))
    (write! store last-run tests)))

(defn cached-plans
  "Return the test plans the cache holds, by definition, with test names for test vars."
  [{:keys [entry]}]
  (:plans @entry))

(defn run-note
  "Join this run's baseline `note` with the notes that the reused outcomes of `def-names` ran under, or nil when none."
  [{:keys [entry]} note def-names]
  (some->> (concat (keep (:notes @entry) def-names) [note]) (remove nil?) distinct seq (str/join " ")))

(defn project-cache
  "Return the cache of `target` in `dir` for a run in `root` against `test-nss` with `options`, or nil without a `dir`."
  [dir root target test-nss options]
  (when dir
    {:file (cache-file dir target)
     :root root
     :make-key #(project-key root test-nss options)}))

(defn with-progress
  "Tag each gap of `summary` against the outcomes the last run reported, and list its gaps now caught as :closed.

  Mutants are matched by `places`, each id's place, so an edit keeps the tags of the definitions
  it does not touch. A gap is :still-open when the last run had it as a gap, and :new when the
  last run had it and caught it or saw no gap. A gap the last run did not have gets no tag,
  and is counted as :not-run-before. With no last run, `summary` stays as it is. When its test namespaces or -a differ,
  or the cache has no record of its tests, :progress says :not-compared and no gap gets a tag."
  [summary {:keys [previous previous-tests tests]} places]
  (cond
    (nil? previous) summary
    (or (nil? previous-tests) (not= tests previous-tests))
    (assoc summary :progress {:not-compared :other-tests})
    :else
    (let [gap? #(contains? gap-outcomes (:outcome %))
          last-outcome #(get previous (get places (:id %)))
          was-gap? #(contains? gap-outcomes (last-outcome %))
          mutants (mapv #(cond-> %
                           (and (gap? %) (last-outcome %))
                           (assoc :since-last-run (if (was-gap? %) :still-open :new)))
                        (:mutants summary))]
      (assoc summary
             :mutants mutants
             :progress {:closed (->> mutants
                                     (filter #(and (= :killed (:outcome %)) (was-gap? %)))
                                     (mapv :id))
                        :new (count (filter #(= :new (:since-last-run %)) mutants))
                        :still-open (count (filter #(= :still-open (:since-last-run %)) mutants))
                        :not-run-before (count (filter #(and (gap? %) (nil? (:since-last-run %))) mutants))}))))
