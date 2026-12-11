(ns mutacio.lock
  "Keep commands in one canonical project folder apart, including children after their parent ends."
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

(defonce ^:private registry (atom {}))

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

(defn folder-files
  "Return the two lock file paths for the canonical project `folder`."
  [folder]
  (let [canonical (.getCanonicalPath (io/file folder))
        digest (.digest (MessageDigest/getInstance "SHA-256") (.getBytes canonical "UTF-8"))
        hash (format "%064x" (BigInteger. 1 digest))
        dir (lock-dir)]
    {:folder canonical
     :owner (.getCanonicalPath (io/file dir (str hash ".lock")))
     :liveness (.getCanonicalPath (io/file dir (str hash ".live")))}))

(defn- open-channel [path]
  (let [path (.toPath (io/file path))]
    (Files/createDirectories (.getParent path) (make-array FileAttribute 0))
    (FileChannel/open path (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/READ StandardOpenOption/WRITE]))))

(defn- take-file!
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

(defn- release-file! [path]
  (locking registry
    (when-let [{:keys [holders]
                :as entry} (get @registry path)]
      (if (> holders 1)
        (swap! registry update-in [path :holders] dec)
        (try
          (.release ^FileLock (:lock entry))
          (finally
            (.close ^FileChannel (:channel entry))
            (swap! registry dissoc path)))))))

(defn- share-liveness! [path]
  (locking registry
    (let [{:keys [channel lock]} (get @registry path)]
      (.release ^FileLock lock)
      (if-let [held (.tryLock ^FileChannel channel 0 Long/MAX_VALUE true)]
        (swap! registry update path assoc :lock held :shared? true)
        (throw (error/setup-error "Could not take shared folder liveness."))))))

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
        (share-liveness! liveness)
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
