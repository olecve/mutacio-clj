(ns mutacio.output-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is]]
   [mutacio.cache :as cache]
   [mutacio.fixtures :as fixtures]
   [mutacio.output :as output])
  (:import
   (java.io IOException)
   (java.nio.file AtomicMoveNotSupportedException Files)))

(deftest reports-replace-the-whole-file-and-remove-the-sibling
  (fixtures/with-temp-dir
    (fn [root]
      (let [file (io/file root "nested/run.edn")
            state {:write-ms (atom 7)}]
        (output/write! file (constantly "first") state)
        (output/write! file (constantly "second") state)
        (is (= "second" (slurp file)))
        (is (not (.exists (io/file (output/temporary file)))))
        (is (<= 7 @(:write-ms state)))
        (is (= (str (.getCanonicalPath file) ".mutacio.tmp") (output/temporary file)))
        (is (= {:report-write-ms @(:write-ms state)
                :report-prepare-ms 0}
               (output/report-data {} state)))
        (is (= {:exit 0} (output/report-data {:exit 0} nil)))))))

(deftest write-failure-keeps-the-last-report-and-cleans-the-sibling
  (fixtures/with-temp-dir
    (fn [root]
      (let [file (io/file root "run.edn")]
        (spit file "previous")
        (with-redefs [output/move! (fn [& _] (throw (IOException. "cannot replace")))]
          (is (thrown-with-msg? IOException #"cannot replace" (output/write! file (constantly "next") nil))))
        (is (= "previous" (slurp file)))
        (is (not (.exists (io/file (output/temporary file)))))))))

(deftest an-interrupted-spit-cleans-the-sibling
  (fixtures/with-temp-dir
    (fn [root]
      (let [file (io/file root "run.edn")
            real-spit spit]
        (spit file "previous")
        (with-redefs [clojure.core/spit (fn [file _]
                                          (real-spit file "broken")
                                          (throw (IOException. "disk full")))]
          (is (thrown-with-msg? IOException #"disk full" (output/write! file (constantly "next") nil))))
        (is (= "previous" (slurp file)))
        (is (not (.exists (io/file (output/temporary file)))))))))

(deftest unsupported-atomic-moves-fall-back-to-replacement
  (fixtures/with-temp-dir
    (fn [root]
      (let [file (io/file root "run.edn")
            calls (atom [])
            move @#'output/move!]
        (spit file "previous")
        (with-redefs [output/move! (fn [from to atomic?]
                                     (swap! calls conj atomic?)
                                     (if atomic?
                                       (throw (AtomicMoveNotSupportedException. (str from) (str to) "unsupported"))
                                       (move from to atomic?)))]
          (output/write! file (constantly "replacement") nil))
        (is (= [true false] @calls))
        (is (= "replacement" (slurp file)))
        (is (not (.exists (io/file (output/temporary file)))))))))

(deftest preparation-clears-old-files-without-creating-folders
  (fixtures/with-temp-dir
    (fn [root]
      (let [file (str (io/file root "run.edn"))
            pages (str (io/file root "new/pages"))]
        (spit file "old")
        (spit (output/temporary file) "interrupted")
        (let [state (output/prepare! '[a b a] {:report file
                                               :html pages})]
          (is (not (.exists (io/file file))))
          (is (not (.exists (io/file (output/temporary file)))))
          (is (not (.exists (io/file pages))))
          (is (= 0 @(:write-ms state)))
          (is (= #{} (:deferred state)))
          (is (= (set (concat [(output/canonical file) (output/temporary file)
                               (str (output/canonical (io/file root "new")) "/")
                               (str (output/canonical pages) "/")]
                              (mapcat #(let [f (io/file pages (str % ".html"))]
                                         [(output/canonical f) (output/temporary f)]) '[a b])))
                 (set (:ignored state)))))))))

(deftest preparation-covers-single-files-and-target-folders
  (fixtures/with-temp-dir
    (fn [root]
      (doseq [[targets options expected] [['[a] {:report "one"
                                                 :html "page"} ["one" "page"]]
                                          ['[a b] {:report "reports"} ["reports/a.edn" "reports/b.edn"]]]]
        (let [options (update-vals options #(str (io/file root %)))
              files (map #(io/file root %) expected)]
          (doseq [file files] (io/make-parents file) (spit file "old"))
          (let [state (output/prepare! targets options)]
            (is (every? #(not (.exists %)) files))
            (is (= (set (mapcat #(vector (output/canonical %) (output/temporary %)) files))
                   (set (:ignored state)))))))
      (is (= {:ignored []
              :deferred #{}
              :write-ms 0}
             (-> (output/prepare! '[a b] {}) (dissoc :prepare-ms :paths) (update :write-ms deref)))))))

(deftest preparation-refuses-to-remove-a-folder-or-an-undeletable-file
  (fixtures/with-temp-dir
    (fn [root]
      (let [folder (doto (io/file root "run.edn") .mkdir)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Could not delete" (output/prepare! '[a b] {:report (str folder)})))
        (is (.isDirectory folder)))
      (let [file (proxy [java.io.File] [(str root) "locked"]
                   (exists [] true)
                   (isDirectory [] false)
                   (delete [] false))
            real-file io/file]
        (with-redefs [io/file (fn [& parts]
                                (if (and (= 1 (count parts))
                                         (contains? #{"locked" (.getCanonicalPath file)} (str (first parts))))
                                  file
                                  (apply real-file parts)))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Could not delete" (output/prepare! '[a] {:report "locked"}))))))))

(deftest cache-trees-defer-only-their-own-files
  (fixtures/with-temp-dir
    (fn [root]
      (with-redefs [cache/source-roots ["docs" "README.md"]]
        (is (output/hashed? (io/file root "docs/page.html") root))
        (is (output/hashed? (io/file root "README.md") root))
        (is (output/hashed? (io/file root "extra/report.edn") root "extra"))
        (is (false? (output/hashed? (io/file root "docs-other/page.html") root)))
        (is (false? (output/hashed? (io/file root "outside/report.edn") root)))))))

(deftest deferred-options-keep-other-options-and-both-write-phases
  (let [report "docs/run.edn"
        html "pages/a.html"
        options {:report report
                 :html html
                 :other :kept
                 :report-state {:deferred #{(output/canonical report)}}}]
    (is (= (dissoc options :report) (output/ready-options options false)))
    (is (= (dissoc options :html) (output/ready-options options true)))
    (is (= {:other :kept} (output/ready-options {:other :kept} false)))
    (is (= {:report report} (output/ready-options {:report report} false)))))

(deftest preparation-defers-hashed-files
  (fixtures/with-temp-dir
    (fn [root]
      (let [report (str (io/file root "run.edn"))
            html (str (io/file root "page.html"))]
        (with-redefs [output/hashed? (fn [path _ _] (= report path))]
          (is (= #{(output/canonical report)} (:deferred (output/prepare! '[a] {:report report
                                                                                :html html})))))))))

(deftest partial-reports-name-pending-targets-in-order-including-repeats
  (is (= {:targets [:done]
          :totals {:mutants 1}
          :partial? true
          :targets-pending '[b a c]
          :exit 2}
         (output/partial-summary {:targets [:done]
                                  :totals {:mutants 1}
                                  :exit 0}
                                 '[a b a c] 1))))

(deftest paths-follow-links-and-normalize-relative-parts
  (fixtures/with-temp-dir
    (fn [root]
      (let [dir (doto (io/file root "real") .mkdir)
            link (io/file root "link")]
        (Files/createSymbolicLink (.toPath link) (.toPath dir) (make-array java.nio.file.attribute.FileAttribute 0))
        (is (= (output/canonical (io/file dir "run.edn"))
               (output/canonical (io/file link "../link/run.edn"))))))))

(deftest move-options-request-replacement-and-only-use-atomic-when-asked
  (is (= [java.nio.file.StandardCopyOption/REPLACE_EXISTING java.nio.file.StandardCopyOption/ATOMIC_MOVE]
         (vec (@#'output/move-options true))))
  (is (= [java.nio.file.StandardCopyOption/REPLACE_EXISTING]
         (vec (@#'output/move-options false)))))

(deftest write-times-count-rendering-and-whole-milliseconds
  (fixtures/with-temp-dir
    (fn [root]
      (let [now (atom 10000000)
            state {:write-ms (atom 3)}
            file (io/file root "new/run.edn")]
        (with-redefs [output/nano-time #(deref now)]
          (output/write! file #(do (swap! now + 23999999) "report") state))
        (is (= 26 @(:write-ms state)))
        (is (= "report" (slurp file)))))))

(deftest the-old-report-stays-readable-until-the-move
  (fixtures/with-temp-dir
    (fn [root]
      (let [file (io/file root "run.edn")
            move @#'output/move!]
        (spit file "old")
        (with-redefs [output/move! (fn [from to atomic?]
                                     (is (= "old" (slurp file)))
                                     (is (= "new" (slurp (.toFile from))))
                                     (is (= (.getParent to) (.getParent from)))
                                     (move from to atomic?))]
          (output/write! file (constantly "new") nil))
        (is (= "new" (slurp file)))))))

(deftest a-file-link-keeps-its-destination-after-the-old-report-is-cleared
  (fixtures/with-temp-dir
    (fn [root]
      (let [target (io/file root "destination.edn")
            link (io/file root "report.edn")]
        (spit target "previous run")
        (Files/createSymbolicLink (.toPath link) (.toPath target) (make-array java.nio.file.attribute.FileAttribute 0))
        (let [state (output/prepare! '[a] {:report (str link)})]
          (is (not (.exists target)))
          (is (= (.getCanonicalPath target) (output/resolved link state)))
          (is (= #{(.getCanonicalPath target) (str (.getCanonicalPath target) ".mutacio.tmp")} (set (:ignored state))))
          (output/write! link (constantly "current run") state)
          (is (Files/isSymbolicLink (.toPath link)))
          (is (= "current run" (slurp target)))
          (is (= "current run" (slurp link))))))))

(deftest output-preparation-records-whole-milliseconds
  (fixtures/with-temp-dir
    (fn [root]
      (let [now (atom 0)]
        (with-redefs [output/nano-time #(deref now)
                      output/hashed? (fn [_ _ _] (swap! now + 23999999) false)]
          (let [state (output/prepare! '[a] {:report (str (io/file root "run.edn"))})]
            (is (= 23 (:prepare-ms state)))
            (is (= 23 (:report-prepare-ms (output/report-data {} state))))))))))

(deftest cache-deferral-checks-both-given-and-resolved-link-paths
  (fixtures/with-temp-dir
    (fn [root]
      (let [docs (doto (io/file root "docs") .mkdir)
            outside (doto (io/file root "outside") .mkdir)
            target (doto (io/file outside "run.edn") (spit "old"))
            link (io/file docs "run.edn")]
        (Files/createSymbolicLink (.toPath link) (.toPath target) (make-array java.nio.file.attribute.FileAttribute 0))
        (Files/createSymbolicLink (.toPath (io/file outside "into")) (.toPath docs) (make-array java.nio.file.attribute.FileAttribute 0))
        (with-redefs [cache/source-roots ["docs"]]
          (is (output/hashed? link root)
              "a file link in a cache tree still supplies bytes to the key")
          (is (output/hashed? (io/file outside "into/page.html") root)
              "a path into a cache tree also changes the key")
          (is (false? (output/hashed? target root)))
          (let [key (cache/sources-hash root ["docs"])]
            (spit target "new")
            (is (not= key (cache/sources-hash root ["docs"])))))
        (with-redefs [cache/source-roots [(-> (io/file ".") .getCanonicalFile .toPath (.relativize (.toPath docs)) str)]]
          (let [state (output/prepare! '[a] {:report (str link)})
                options {:report (str link)
                         :report-state state}]
            (is (= #{(output/canonical target)} (:deferred state)))
            (is (= (dissoc options :report) (output/ready-options options false)))
            (is (= options (output/ready-options options true)))))))))

(deftest an-explicit-classpath-adds-its-own-cache-input-trees
  (fixtures/with-temp-dir
    (fn [root]
      (let [classpath (doto (io/file root "extra") .mkdir)]
        (with-redefs [cache/source-roots []]
          (is (output/hashed? (io/file classpath "run.edn") root (str classpath)))
          (is (false? (output/hashed? (io/file root "other/run.edn") root (str classpath)))))))))

(deftest a-report-must-not-create-a-new-classpath-input-between-targets
  (fixtures/with-temp-dir
    (fn [root]
      (let [classpath (str (io/file root "future"))
            file (io/file classpath "run.edn")]
        (is (= [] (vec (cache/classpath-roots classpath root))))
        (with-redefs [cache/source-roots []]
          (is (output/hashed? file root classpath))
          (is (output/hashed? file root "future"))
          (is (false? (output/hashed? file root (str (io/file root "../elsewhere"))))))
        (io/make-parents file)
        (spit file "report")
        (is (= ["future"] (vec (cache/classpath-roots classpath root))))))))
