(ns mutacio.lock
  "Hold folder, core and machine locks across commands and their children."
  (:require
   [clojure.java.io :as io]
   [mutacio.error :as error])
  (:import
   (java.net InetAddress)
   (java.nio ByteBuffer)
   (java.nio.channels FileChannel FileLock)
   (java.nio.file Files OpenOption StandardOpenOption)
   (java.nio.file.attribute FileAttribute)
   (java.security MessageDigest)
   (java.util UUID)))

(defonce ^{:doc "Track held file locks and their shared holders in this JVM."} registry (atom {}))

(defn project-folder
  "Return the canonical folder of the command."
  []
  (.getCanonicalPath (io/file ".")))

(defn lock-dir
  "Return the configured lock folder, or the default folder for this host.

  An override names the complete folder, so containers on one host can share it."
  []
  (io/file (or (System/getProperty "mutacio.lock-dir")
               (System/getenv "MUTACIO_LOCK_DIR")
               (str (io/file (System/getProperty "user.home") ".cache" "mutacio" "locks"
                             (.getHostName (InetAddress/getLocalHost)))))))

(defn- lock-file [filename]
  (let [dir (lock-dir)]
    (when-not (and dir (.isAbsolute (io/file dir)))
      (throw (error/setup-error (str "The lock folder must be an absolute path: " (or dir "nil") "."))))
    (.getCanonicalPath (io/file dir filename))))

(defn folder-files
  "Return the two lock file paths for the canonical project `folder`."
  [folder]
  (let [canonical (.getCanonicalPath (io/file folder))
        digest (.digest (MessageDigest/getInstance "SHA-256") (.getBytes canonical "UTF-8"))
        hash (format "%064x" (BigInteger. 1 digest))]
    {:folder canonical
     :owner (lock-file (str hash ".lock"))
     :liveness (lock-file (str hash ".live"))}))

(defn open-channel
  "Open a lock file channel, creating its parent folders when needed."
  [path]
  (let [path (.toPath (io/file path))]
    (Files/createDirectories (.getParent path) (make-array FileAttribute 0))
    (FileChannel/open path (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/READ StandardOpenOption/WRITE]))))

(defn take-file!
  "Try to hold a file lock, sharing an existing shared lock when allowed."
  [path shared?]
  (locking registry
    (if-let [entry (get @registry path)]
      (when (and shared? (:shared? entry))
        (swap! registry update-in [path :holders] inc)
        path)
      (let [channel (open-channel path)]
        (try
          (if-let [held (.tryLock channel 0 Long/MAX_VALUE shared?)]
            (do (swap! registry assoc path {:channel channel
                                            :lock held
                                            :shared? shared?
                                            :holders 1})
                path)
            (do (.close channel) nil))
          (catch Throwable e
            (.close channel)
            (throw e)))))))

(defn release-file!
  "Release one holder of the file lock at `path`.

  When it was the last holder, release the lock and close its channel."
  [path]
  (locking registry
    (when-let [{:keys [holders]
                :as entry} (get @registry path)]
      (if (> holders 1)
        (swap! registry update-in [path :holders] dec)
        (try
          (when-let [held (:lock entry)] (.release ^FileLock held))
          (finally
            (.close ^FileChannel (:channel entry))
            (swap! registry dissoc path)))))))

(defn share-liveness!
  "Switch a held file lock to shared access and return its path on success."
  [path]
  (locking registry
    (let [{:keys [channel lock]} (get @registry path)]
      (.release ^FileLock lock)
      (swap! registry assoc-in [path :lock] nil)
      (when-let [held (.tryLock ^FileChannel channel 0 Long/MAX_VALUE true)]
        (swap! registry update path assoc :lock held :shared? true)
        path))))

(defn- write-token! [path token]
  (locking registry
    (let [^FileChannel channel (:channel (get @registry path))
          buffer (ByteBuffer/wrap (.getBytes ^String token "UTF-8"))]
      ; mutate: skip 0: the token always has 36 characters and is written from the start, so a file cut to 1 byte ends the same
      (.truncate channel 0)
      (.position channel 0)
      (while (.hasRemaining buffer) (.write channel buffer))
      ; mutate: skip true: forcing the write to disk matters only after a crash of the machine, which no test can cause
      (.force channel true))))

(defn- owner-token
  [path]
  (locking registry
    (if-let [entry (get @registry path)]
      (let [^FileChannel channel (:channel entry)
            buffer (ByteBuffer/allocate 36)]
        (.read channel buffer 0)
        (String. (.array buffer) "UTF-8"))
      (with-open [channel (open-channel path)]
        (if-let [held (.tryLock channel)]
          (do (.release held) nil)
          (let [buffer (ByteBuffer/allocate 36)]
            (.read channel buffer 0)
            (String. (.array buffer) "UTF-8")))))))

(defn- taken [folder]
  (error/setup-error (str "Another mutacio run uses this folder: " folder ". Wait for it, or run in another worktree.")))

(defn- take-parent! [{:keys [folder owner liveness]
                      :as identity}]
  ; mutate: skip false: the liveness lock already keeps a second command out; the owner lock covers only the short switch of liveness to shared, which no test can stop in
  (when-not (take-file! owner false) (throw (taken folder)))
  (try
    (when-not (take-file! liveness false) (throw (taken folder)))
    (try
      (let [identity (assoc identity :token (str (UUID/randomUUID)))]
        (write-token! owner (:token identity))
        ;; The owner lock excludes a new command while the liveness lock changes to shared.
        (when-not (share-liveness! liveness)
          (throw (error/setup-error "Could not take shared folder liveness.")))
        identity)
      (catch Throwable e
        (release-file! liveness)
        (throw e)))
    (catch Throwable e
      (release-file! owner)
      (throw e))))

(defn- take-child! [folder {:keys [owner liveness token]
                            :as identity}]
  (when-not (and (= folder (:folder identity))
                 (string? owner) (string? liveness) (string? token))
    (throw (error/setup-error "The child has no valid folder lock identity.")))
  (when-not (take-file! liveness true) (throw (taken folder)))
  (try
    (when-not (= token (owner-token owner))
      (throw (error/setup-error "The child's folder lock owner has ended or changed.")))
    identity
    (catch Throwable e
      (release-file! liveness)
      (throw e))))

(defn- with-folder*
  [folder identity until-exit? f]
  (let [started (System/nanoTime)
        folder (.getCanonicalPath (io/file folder))
        child? (some? identity)
        identity (if child? (take-child! folder identity) (take-parent! (folder-files folder)))
        released? (atom false)
        ; mutate: skip true: a second release happens only when the shutdown hook and the finally race, which no test can arrange
        release! #(when (compare-and-set! released? false true)
                    (try (release-file! (:liveness identity))
                         (finally (when-not child? (release-file! (:owner identity))))))
        hook (Thread. ^Runnable release!)]
    (if until-exit?
      (f {:identity identity
          :ms (Math/round (/ (- (System/nanoTime) started) 1e6))})
      (try
        (.addShutdownHook (Runtime/getRuntime) hook)
        (f {:identity identity
            :ms (Math/round (/ (- (System/nanoTime) started) 1e6))})
        (finally
          (release!)
          (try (.removeShutdownHook (Runtime/getRuntime) hook)
               (catch IllegalStateException _ nil)))))))

(defn with-folder
  "Call `f` with the acquired folder lock identity and its acquisition time in whole milliseconds.

  A child passes its parent's `identity` and holds only shared liveness. A new command passes nil
  and must take both files exclusively before joining liveness. Files stay on disk: deleting one
  could let two processes lock different inodes for the same folder.

  With `until-exit?`, the locks stay held after `f` returns, until the process ends and the system
  releases them: shutdown hooks and stuck test threads may still touch the project then, so a
  command line run keeps the folder until its JVM is gone. Within a JVM that goes on, such as a
  test, the locks are released when `f` returns."
  ([folder identity f] (with-folder folder identity false f))
  ([folder identity until-exit? f]
   (with-folder* folder identity until-exit? f)))

(def ^:dynamic *wait-ms* 10000)
(def ^:dynamic *poll-ms* 20)

(defn- nano-time [] (System/nanoTime))
(defn pause!
  "Pause the calling thread for `ms` milliseconds."
  [ms] (Thread/sleep (long ms)))

(defn wait-for!
  "Call `acquire!` until it returns a lock or `wait-ms` passes.

  Return a map with `:ms`, the time spent, and `:held`, the lock, when it got one."
  [acquire! wait-ms]
  (let [started (nano-time)
        until (+ started (* 1000000 wait-ms))]
    (loop []
      (if-let [held (acquire!)]
        {:held held
         :ms (long (/ (- (nano-time) started) 1e6))}
        (let [left (long (/ (- until (nano-time)) 1e6))]
          (if (pos? left)
            (do (pause! (min *poll-ms* left)) (recur))
            {:ms (long (/ (- (nano-time) started) 1e6))}))))))

(defn core-files
  "Return the lock file paths for the given number of cores."
  [cores]
  (mapv #(lock-file (str "core-" % ".lock")) (range cores)))

(defn take-cores!
  "Try to reserve up to `n` core paths while holding the allocation gate."
  [paths n]
  (locking registry
    (let [gate (lock-file "cores.lock")]
      (when (take-file! gate false)
        (let [held (atom [])]
          (try
            (doseq [path paths :while (< (count @held) n)]
              (when (take-file! path false)
                (swap! held conj path)
                ;; The gate excludes other allocators while a child-safe lease changes to shared.
                (when-not (share-liveness! path)
                  (release-file! path)
                  (swap! held pop))))
            (not-empty @held)
            (catch Throwable e
              (run! release-file! @held)
              (throw e))
            (finally (release-file! gate))))))))

(defn with-resources
  "Hold shared machine access and up to `shares` core reservations while calling `f`.

  Take all available cores in one probe. Wait only when none are free, without holding a partial
  allocation. A child joins its parent's reservations through `:inherited` before it loads code."
  [{:keys [shares cores core-wait-ms machine-wait-ms inherited until-exit?]
    :or {shares 1
         cores (.availableProcessors (Runtime/getRuntime))}} f]
  (let [times (atom {})
        machine (lock-file "machine.lock")
        machine-result (wait-for! #(take-file! machine true) (or machine-wait-ms *wait-ms*))]
    (swap! times assoc :machine-wait-ms (:ms machine-result))
    (when-not (:held machine-result)
      (throw (ex-info "Shared machine access timed out before setup. Wait for the other run."
                      {::error/setup true
                       :resource-locks @times})))
    (try
      (let [result (if inherited
                     (let [started (nano-time) held (atom [])]
                       (try
                         (doseq [path inherited]
                           (when-not (take-file! path true)
                             (throw (error/setup-error "The worker core reservation is unavailable.")))
                           (swap! held conj path))
                         {:held @held
                          :ms (long (/ (- (nano-time) started) 1e6))}
                         (catch Throwable e (run! release-file! @held) (throw e))))
                     (wait-for! #(take-cores! (core-files cores) shares) (or core-wait-ms *wait-ms*)))
            paths (:held result [])]
        (swap! times assoc :core-wait-ms (:ms result) :core-count (count paths) :core-fallback? (empty? paths))
        (try
          (when (and (empty? paths) (nil? inherited)) (println "No core lock became available; continuing without a core lock."))
          (f {:core-paths paths
              :resource-locks @times})
          (finally (when-not until-exit? (run! release-file! paths)))))
      (catch Exception e
        (throw (ex-info (ex-message e) (assoc (ex-data e) :resource-locks @times) e)))
      (finally (when-not until-exit? (release-file! machine))))))
