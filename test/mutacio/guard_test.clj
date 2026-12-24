(ns mutacio.guard-test
  (:require
   [clojure.java.io :as io]
   [clojure.java.shell :as shell]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures :as fixtures]
   [mutacio.git :as git]
   [mutacio.guard :as guard]))

(defn- set-time! [dir path millis] (.setLastModified (io/file dir path) millis))

(deftest a-file-in-place-of-a-created-folder-ancestor-fails-the-folder-check
  (fixtures/with-temp-dir
    (fn [root]
      (fixtures/write! root "out" "a file")
      (is (false? (guard/created-folders-exist? root ["out/generated1/" "out/"]))))))

(deftest baseline-created-folders-must-still-be-folders
  (fixtures/with-temp-dir
    (fn [root]
      (.mkdir (io/file root "existing"))
      (let [before (guard/snapshot root #{})]
        (.mkdirs (io/file root "new/empty"))
        (fixtures/write! root "new/note.txt" "bytes")
        (let [folders (:created-folders (guard/start root #{} before (guard/snapshot root #{}) false))]
          (is (= #{"new/" "new/empty/"} folders))
          (is (guard/created-folders-exist? root #{}))
          (is (guard/created-folders-exist? root folders))
          (is (.delete (io/file root "new/empty")))
          (is (false? (guard/created-folders-exist? root folders)))
          (fixtures/write! root "new/empty" "a file")
          (is (false? (guard/created-folders-exist? root folders))))))))

(deftest stored-write-allowances-require-every-file-and-its-bytes
  (fixtures/with-temp-dir
    (fn [root]
      (let [before (guard/snapshot root #{})]
        (fixtures/write! root "first.txt" "first bytes")
        (fixtures/write! root "second.txt" "second bytes")
        (let [hashes (:hashes (guard/start root #{} before (guard/snapshot root #{}) false))]
          (is (guard/write-hashes-match? root {}))
          (is (guard/write-hashes-match? root hashes))
          (spit (io/file root "second.txt") "other bytes")
          (is (false? (guard/write-hashes-match? root hashes)))
          (spit (io/file root "second.txt") "second bytes")
          (is (.delete (io/file root "second.txt")))
          (is (false? (guard/write-hashes-match? root hashes)))
          (.mkdir (io/file root "second.txt"))
          (is (false? (guard/write-hashes-match? root hashes))))))))

(def ^:private editor-folders
  #{".lsp" ".clj-kondo/.cache" ".clj-kondo/imports" ".clj-kondo/inline-configs" ".idea" ".calva"})

(deftest skipped-dirs-name-root-git-and-cache-folder
  (fixtures/with-temp-dir
    (fn [dir]
      (is (= #{".git" "cache/runs"}
             (guard/skipped-dirs dir (io/file dir "cache/runs"))))
      (is (= #{".git"}
             (guard/skipped-dirs dir (.getParentFile dir)))
          "cache folder outside root is no part of snapshot")
      (is (= (guard/skipped-dirs dir nil) (guard/skipped-dirs dir dir))
          "root itself is never skipped"))))

(deftest with-ignored-adds-what-git-ignores-or-build-folders
  (is (= (into #{".git" "target" "a.log"} editor-folders)
         (guard/with-ignored #{".git"} #{"target/" "a.log"})))
  (is (= (into #{".git" ".cpcache" ".shadow-cljs"} editor-folders)
         (guard/with-ignored #{".git"} nil))
      "git cannot tell, so build folders are skipped by hand"))

(deftest tool-file-names-what-editors-and-tools-write
  (is (every? guard/tool-file? ["core.clj.swp" "core.clj.swo" ".#core.clj" "#core.clj#" "core.clj~" "4913" ".DS_Store"
                                ".nrepl-port"]))
  (is (not-any? guard/tool-file? ["core.clj" "swp" "4914" "14913" "a.#b" "#a" "a#" "~a" "x.DS_Store" ".nrepl-port.edn"
                                  "a.swpx" "#"])))

(deftest snapshot-maps-files-and-skips-what-skipped-dirs-name
  (fixtures/with-temp-dir
    (fn [dir]
      (doseq [path ["src/a.clj" ".git/HEAD" "runs/a.edn" ".lsp/db" ".clj-kondo/.cache/x" ".clj-kondo/config.edn"
                    "sub/.git/HEAD" "src/.a.clj.swp" "src/4913" ".idea/x.xml" ".calva/output.calva-repl"]]
        (fixtures/write! dir path "(ns a)"))
      (.mkdir (io/file dir "empty"))
      (let [snapshot (guard/snapshot dir (guard/with-ignored (guard/skipped-dirs dir (io/file dir "runs")) #{}))]
        (is (= #{"src/" "src/a.clj" ".clj-kondo/config.edn" "sub/" "sub/.git/" "sub/.git/HEAD" "empty/"}
               (set (keys snapshot)))
            "only root .git, what tools write in .clj-kondo, and files of tools are skipped")
        (is (= :folder (get snapshot "empty/"))
            "empty folder counts")
        (is (= 6 (first (get snapshot "src/a.clj")))
            "size comes first")))))

(deftest snapshot-marks-folder-it-cannot-read
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/write! dir "locked/a.txt" "x")
      (fixtures/with-unreadable (io/file dir "locked")
        #(is (= {"locked/" :unreadable} (guard/snapshot dir #{})))))))

(deftest file-attributes-of-missing-file-are-nil
  (fixtures/with-temp-dir
    (fn [dir]
      (is (nil? (guard/file-attributes (.toPath (io/file dir "gone.txt")))))
      (is (some? (guard/file-attributes (.toPath dir)))))))

(deftest changes-name-added-changed-and-deleted-files
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/write! dir "kept.txt" "same")
      (fixtures/write! dir "edited.txt" "old")
      (fixtures/write! dir "gone.txt" "x")
      (set-time! dir "edited.txt" 1000000)
      (let [before (guard/snapshot dir #{})]
        (is (= [] (guard/changes dir before before {})))
        (fixtures/write! dir "edited.txt" "new")
        (set-time! dir "edited.txt" 2000000)
        (io/delete-file (io/file dir "gone.txt"))
        (fixtures/write! dir "new.txt" "x")
        (is (= [["edited.txt" :changed] ["gone.txt" :deleted] ["new.txt" :added]]
               (guard/changes dir before (guard/snapshot dir #{}) {})))))))

(deftest changes-compare-bytes-of-file-baseline-wrote
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/write! dir "log.txt" "up")
      (set-time! dir "log.txt" 1000000)
      (let [before (guard/snapshot dir #{})
            hashes (:hashes (guard/start dir #{} {} before false))]
        (set-time! dir "log.txt" 2000000)
        (is (empty? (guard/changes dir before (guard/snapshot dir #{}) hashes))
            "same bytes written again")
        (is (= [["log.txt" :changed]] (guard/changes dir before (guard/snapshot dir #{}) {}))
            "no hash, so new time alone is change")
        (fixtures/write! dir "log.txt" "dn")
        (set-time! dir "log.txt" 3000000)
        (is (= [["log.txt" :changed]] (guard/changes dir before (guard/snapshot dir #{}) hashes))
            "same size, other bytes")))))

(deftest start-hashes-files-baseline-added-or-changed
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/write! dir "kept.txt" "x")
      (fixtures/write! dir "edited.txt" "x")
      (fixtures/write! dir "gone.txt" "x")
      (set-time! dir "edited.txt" 1000000)
      (let [before (guard/snapshot dir #{})
            _ (fixtures/write! dir "left.txt" "x")
            _ (fixtures/write! dir "edited.txt" "y")
            _ (io/delete-file (io/file dir "gone.txt"))
            after (guard/snapshot dir #{})
            file-guard (guard/start dir #{".git"} before after false)]
        (is (= #{"left.txt" "edited.txt"} (-> file-guard :hashes keys set))
            "deleted file has no bytes to hash")
        (is (= after @(:files file-guard)))
        (is (= #{".git"} (:paths @(:rules file-guard))))))))

(deftest look-gives-changes-since-baseline
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/write! dir "kept.txt" "x")
      (let [snapshot (guard/snapshot dir #{})
            file-guard (guard/start dir #{"skipped"} snapshot snapshot false)]
        (is (nil? (guard/look file-guard)))
        (fixtures/write! dir "skipped/a.txt" "x")
        (is (nil? (guard/look file-guard))
            "skipped folder stays out")
        (io/delete-file (io/file dir "kept.txt"))
        (fixtures/write! dir "new.txt" "x")
        (is (= [["kept.txt" :deleted] ["new.txt" :added]] (guard/look file-guard)))))))

(deftest describe-lists-ten-files-and-counts-rest
  (let [changed (mapv #(vector (str "f" %) :added) (range 12))
        text (guard/describe changed {})]
    (is (= "  added f0\n  deleted g" (guard/describe [["f0" :added] ["g" :deleted]] {})))
    (is (= 11 (count (str/split-lines text))))
    (is (str/ends-with? text "  added f9\n  and 2 more"))
    (is (not (str/includes? (guard/describe (take 10 changed) {}) "more"))
        "exactly ten files, nothing more to count")))

(deftest describe-tells-when-baseline-wrote-changed-file
  (is (= (str "  changed log.txt (the baseline wrote it too, and its bytes are not the same now)\n"
              "  changed other.txt\n"
              "  deleted gone.txt")
         (guard/describe [["log.txt" :changed] ["other.txt" :changed] ["gone.txt" :deleted]]
                         {"log.txt" "hash"
                          "gone.txt" "hash"}))))

(deftest folder-name-has-no-dot-parts
  (fixtures/with-temp-dir
    (fn [dir]
      (is (= (-> dir .getAbsoluteFile .toPath str) (guard/folder-name (str dir "/.")))))))

(deftest changes-name-new-and-deleted-folders-but-not-their-times
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/write! dir "kept/a.txt" "x")
      (.mkdir (io/file dir "gone"))
      (let [before (guard/snapshot dir #{})]
        (fixtures/write! dir "kept/b.txt" "x")
        (.delete (io/file dir "gone"))
        (.mkdir (io/file dir "made"))
        (is (= [["gone/" :deleted] ["kept/b.txt" :added] ["made/" :added]]
               (guard/changes dir before (guard/snapshot dir #{}) {}))
            "time of kept/ changed, but folder compares by path")))))

(deftest changes-count-folder-that-turned-unreadable
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/write! dir "locked/a.txt" "x")
      (let [before (guard/snapshot dir #{})]
        (fixtures/with-unreadable (io/file dir "locked")
          #(is (= [["locked/" :changed] ["locked/a.txt" :deleted]]
                  (guard/changes dir before (guard/snapshot dir #{}) {"locked/" "hash"}))))))))

(deftest file-baseline-wrote-that-cannot-be-read-is-changed
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/write! dir "log.txt" "up")
      (set-time! dir "log.txt" 1000000)
      (let [before (guard/snapshot dir #{})
            hashes (:hashes (guard/start dir #{} {} before false))]
        (fixtures/with-unreadable (io/file dir "log.txt")
          (fn []
            (set-time! dir "log.txt" 2000000)
            (is (= [["log.txt" :changed]] (guard/changes dir before (guard/snapshot dir #{}) hashes)))
            (is (empty? (:hashes (guard/start dir #{} {} (guard/snapshot dir #{}) false)))
                "no bytes, no hash")))))))

(deftest look-takes-snapshot-as-reference-when-nothing-changed
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/write! dir "log.txt" "up")
      (set-time! dir "log.txt" 1000000)
      (let [before (guard/snapshot dir #{})
            file-guard (guard/start dir #{} {} before false)]
        (set-time! dir "log.txt" 2000000)
        (is (nil? (guard/look file-guard)))
        (is (= (guard/snapshot dir #{}) @(:files file-guard))
            "same bytes again, new time is reference now")))))

(deftest describe-lists-files-before-folders
  (is (= "  added a.txt\n  added z.txt\n  added a/\n  deleted b/"
         (guard/describe [["a/" :added] ["a.txt" :added] ["b/" :deleted] ["z.txt" :added]] {}))))

(deftest look-skips-what-clj-kondo-writes-but-guards-its-config
  (fixtures/with-temp-dir
    (fn [dir]
      (let [skipped (guard/with-ignored (guard/skipped-dirs dir nil) #{})
            snapshot (guard/snapshot dir skipped)
            file-guard (guard/start dir skipped snapshot snapshot false)]
        (fixtures/write! dir ".clj-kondo/.cache/v1/x.transit.json" "x")
        (fixtures/write! dir ".clj-kondo/imports/lib/config.edn" "{}")
        (fixtures/write! dir ".clj-kondo/inline-configs/core.clj/config.edn" "{}")
        (is (nil? (guard/look file-guard))
            "clj-kondo and clojure-lsp made these while run went on, folder too")
        (fixtures/write! dir ".clj-kondo/config.edn" "{}")
        (is (= [[".clj-kondo/config.edn" :added]] (guard/look file-guard))
            "hand-written config counts")))))

(deftest snapshot-leaves-out-skipped-file-and-folder-that-holds-it
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/write! dir "src/a.clj" "x")
      (fixtures/write! dir "src/b.log" "x")
      (is (= #{"src/a.clj"} (set (keys (guard/snapshot dir #{"src/b.log"}))))))))

(defn- git-guard
  "Start a guard on `dir` that skips what git ignores, as a run does after its baseline."
  [dir]
  (let [skipped (guard/with-ignored (guard/skipped-dirs dir nil) (git/ignored-paths dir))
        snapshot (guard/snapshot dir skipped)]
    (guard/start dir skipped snapshot snapshot true)))

(deftest look-skips-ignored-folder-that-exists-at-start
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/git-repo! dir "target/")
      (fixtures/write! dir "target/classes/old.clj" "x")
      (let [file-guard (git-guard dir)]
        (is (not-any? #(str/starts-with? % "target") (keys @(:files file-guard))))
        (fixtures/write! dir "target/classes/app/stale.clj" "x")
        (is (nil? (guard/look file-guard)))))))

(deftest look-skips-new-folder-git-ignores-from-then-on
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/git-repo! dir "target/" "out")
      (fixtures/write! dir "src/a.clj" "x")
      (let [file-guard (git-guard dir)
            skipped (:paths @(:rules file-guard))]
        (fixtures/write! dir "target/classes/app/stale.clj" "x")
        (fixtures/write! dir "out/compiled.cljs" "x")
        (is (nil? (guard/look file-guard))
            "fresh clone builds target/ and out/")
        (is (= (conj skipped "target" "out") (:paths @(:rules file-guard)))
            "only top ignored folders join skipped paths")
        (fixtures/write! dir "target/classes/app/other.clj" "x")
        (is (nil? (guard/look file-guard))
            "reference keeps src/")
        (fixtures/write! dir "src/kept.clj" "x")
        (is (= [["src/kept.clj" :added]] (guard/look file-guard)))))))

(deftest look-names-only-new-paths-git-does-not-ignore
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/git-repo! dir "*.log")
      (let [file-guard (git-guard dir)
            reference @(:files file-guard)]
        (fixtures/write! dir "run.log" "x")
        (fixtures/write! dir "note.txt" "x")
        (is (= [["note.txt" :added]] (guard/look file-guard)))
        (is (= reference @(:files file-guard))
            "change keeps reference")))))

(deftest look-skips-new-folder-that-holds-only-ignored-paths
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/git-repo! dir "*.log")
      (let [file-guard (git-guard dir)]
        (fixtures/write! dir "logs/run.log" "x")
        (is (nil? (guard/look file-guard)))
        (fixtures/write! dir "logs/note.txt" "x")
        (is (= [["logs/note.txt" :added]] (guard/look file-guard))
            "folder that holds skipped path is no part of snapshot")))))

(deftest look-keeps-folder-out-once-it-holds-new-ignored-file
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/git-repo! dir "*.log")
      (fixtures/write! dir "src/a.clj" "x")
      (let [file-guard (git-guard dir)]
        (fixtures/write! dir "src/run.log" "x")
        (is (nil? (guard/look file-guard)))
        (is (nil? (guard/look file-guard))
            "reference drops src/ as later snapshots do")))))

(deftest look-outside-git-counts-what-git-would-ignore
  (fixtures/with-temp-dir
    (fn [dir]
      (spit (io/file dir ".gitignore") "target/\n")
      (fixtures/outside-git dir
                            (fn []
                              (let [skipped (guard/with-ignored (guard/skipped-dirs dir nil) (git/ignored-paths dir))
                                    snapshot (guard/snapshot dir skipped)
                                    file-guard (guard/start dir skipped snapshot snapshot false)]
                                (fixtures/write! dir ".cpcache/x.cp" "x")
                                (is (nil? (guard/look file-guard))
                                    "build folder on hand list")
                                (fixtures/write! dir "target/a.clj" "x")
                                (is (= [["target/" :added] ["target/a.clj" :added]] (guard/look file-guard)))))))))

(deftest look-asks-git-only-about-added-paths
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/git-repo! dir "*.log")
      (fixtures/write! dir "kept.txt" "x")
      (let [file-guard (git-guard dir)
            asked (atom [])
            ignored-among git/ignored-among]
        (with-redefs [git/ignored-among (fn [root paths] (swap! asked conj paths) (ignored-among root paths))]
          (fixtures/write! dir "kept.txt" "xy")
          (is (= [["kept.txt" :changed]] (guard/look file-guard)))
          (is (empty? @asked)
              "changed file was not ignored at start")
          (fixtures/write! dir "run.log" "x")
          (is (= [["kept.txt" :changed]] (guard/look file-guard)))
          (is (= [["run.log"]] @asked)))))))

(deftest look-from-ignored-folder-asks-git-nothing
  (fixtures/with-temp-dir
    (fn [repo]
      (fixtures/git-repo! repo "build/")
      (fixtures/write! repo "build/tracked.clj" "x")
      (shell/sh "git" "-C" (str repo) "add" "-f" "build/tracked.clj")
      (let [dir (io/file repo "build")
            ignored (git/ignored-paths dir)
            skipped (guard/with-ignored (guard/skipped-dirs dir nil) ignored)
            snapshot (guard/snapshot dir skipped)
            file-guard (guard/start dir skipped snapshot snapshot (some? ignored))]
        (is (nil? ignored)
            "git ignores dir")
        (is (= #{} (git/ignored-paths repo))
            "git works in repo, and build/ holds tracked file")
        (fixtures/write! dir "kept.clj" "x")
        (is (= [["kept.clj" :added]] (guard/look file-guard))
            "git calls every new path here ignored")))))

(deftest reference-keeps-what-an-earlier-target-learned-git-ignores
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/git-repo! dir "out")
      (fixtures/write! dir "src/a.clj" "x")
      (let [baseline (git-guard dir)
            first-target (guard/reference baseline)]
        (fixtures/write! dir "out/log.txt" "one")
        (is (nil? (guard/look first-target))
            "the first target learns that git ignores out/")
        (let [second-target (guard/reference baseline)]
          (fixtures/write! dir "out/log.txt" "two")
          (is (nil? (guard/look second-target))
              "a later target changes the ignored file, and the run goes on")
          (fixtures/write! dir "src/b.clj" "x")
          (is (= [["src/b.clj" :added]] (guard/look second-target))))))))

(deftest reference-keeps-baseline-hashes-and-takes-a-new-snapshot-for-each-target
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/write! dir "log.txt" "true")
      (set-time! dir "log.txt" 1000000)
      (let [baseline (guard/start dir #{} {} (guard/snapshot dir #{}) false)]
        (fixtures/write! dir "first.edn" "report")
        (let [first-target (guard/reference baseline)
              second-target (guard/reference baseline)]
          (is (= (:hashes baseline) (:hashes second-target)))
          (is (not (identical? (:files first-target) (:files second-target)))))
        (let [second-target (guard/reference baseline)]
          (is (nil? (guard/look second-target))
              "the earlier report is in the new reference")
          (set-time! dir "log.txt" 2000000)
          (is (nil? (guard/look second-target))
              "the same bytes may be written again")
          (is (not= @(:files baseline) @(:files second-target)))
          (swap! (:rules second-target) assoc :paths #{"later"})
          (is (= #{"later"} (:paths @(:rules baseline)))
              "what a target learns to skip stays skipped for the later targets")
          (let [third-target (guard/reference baseline)]
            (fixtures/write! dir "log.txt" "false")
            (is (= [["log.txt" :changed]] (guard/look third-target))
                "later targets still check the baseline bytes")))))))

(deftest run-outputs-exclude-exact-files-and-new-folders-but-keep-their-neighbors
  (fixtures/with-temp-dir
    (fn [root]
      (fixtures/write! root "baseline.txt" "baseline")
      (.mkdir (io/file root "existing"))
      (let [before (guard/snapshot root #{})
            outputs [(str (io/file root "new/report.edn"))
                     (str (io/file root "new/report.edn.mutacio.tmp"))
                     (str (io/file root "new"))
                     (str (io/file root "existing/page.html"))]
            outputs (assoc outputs 2 (str (nth outputs 2) "/"))
            original (guard/start root #{} {} before false)
            guarded (guard/with-outputs original outputs)]
        (is (= (:hashes original) (:hashes guarded)))
        (is (= (:created-folders original) (:created-folders guarded)))
        (fixtures/write! root "new/report.edn" "report")
        (fixtures/write! root "new/report.edn.mutacio.tmp" "temporary")
        (fixtures/write! root "existing/page.html" "page")
        (is (nil? (guard/look guarded)))
        (is (nil? (guard/look (guard/reference guarded))))
        (fixtures/write! root "new/unrelated.txt" "test write")
        (is (= [["new/unrelated.txt" :added]] (guard/look guarded)))
        (.delete (io/file root "new/unrelated.txt"))
        (.delete (io/file root "existing/page.html"))
        (.delete (io/file root "existing"))
        (is (= [["existing/" :deleted]] (guard/look guarded)))))))

(deftest output-paths-match-through-symlinks-and-relative-parts
  (fixtures/with-temp-dir
    (fn [root]
      (let [real (doto (io/file root "real") .mkdir)
            link (io/file root "link")]
        (java.nio.file.Files/createSymbolicLink (.toPath link) (.toPath real) (make-array java.nio.file.attribute.FileAttribute 0))
        (let [before (guard/snapshot root #{})
              guarded (guard/with-outputs (guard/start root #{} before before false)
                        [(str (io/file link "../link/run.edn")) "/outside/not-a-report"])]
          (fixtures/write! root "real/run.edn" "report")
          (is (nil? (guard/look guarded)))
          (fixtures/write! root "real/neighbor.edn" "test write")
          (is (= [["real/neighbor.edn" :added]] (guard/look guarded)))
          (.delete link)
          (is (some #{["link" :deleted]} (guard/look guarded))))))))
