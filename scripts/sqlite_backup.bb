#!/usr/bin/env bb

(ns sqlite-backup
  "WAL-safe SQLite event-store snapshot, integrity verification, and restore CLI.
   Usage:
     bb scripts/sqlite_backup.bb snapshot <source-sqlite> <output-dir>
     bb scripts/sqlite_backup.bb verify <backup-file>
     bb scripts/sqlite_backup.bb restore <backup-file> <target-sqlite> [--force]"
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.security MessageDigest]
           [java.time Instant ZoneOffset]
           [java.time.format DateTimeFormatter]
           [java.util.zip GZIPInputStream GZIPOutputStream]))

(def ^:private timestamp-fmt
  (.withZone (DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'") ZoneOffset/UTC))

(defn- sql-quote [value]
  (str "'" (str/replace (str value) "'" "''") "'"))

(defn- run-sqlite! [db-path sql]
  (let [{:keys [exit out err]} (process/shell {:out :string :err :string :continue true}
                                              "sqlite3" (str db-path) sql)]
    (when-not (zero? exit)
      (throw (ex-info "sqlite3 command failed" {:db (str db-path) :error (str/trim err)})))
    (str/trim out)))

(defn- sha256-file [path]
  (let [digest (MessageDigest/getInstance "SHA-256")
        buf (byte-array 8192)]
    (with-open [in (io/input-stream (io/file (str path)))]
      (loop []
        (let [n (.read in buf)]
          (when (pos? n)
            (.update digest buf 0 n)
            (recur)))))
    (apply str (map #(format "%02x" (bit-and 0xff %)) (.digest digest)))))

(defn- gzip-file! [src dest]
  (with-open [in (io/input-stream (io/file (str src)))
              out (GZIPOutputStream. (io/output-stream (io/file (str dest))))]
    (io/copy in out)))

(defn- gunzip-file! [src dest]
  (with-open [in (GZIPInputStream. (io/input-stream (io/file (str src))))
              out (io/output-stream (io/file (str dest)))]
    (io/copy in out)))

(defn- check-grain-db! [db-path]
  (let [integrity (run-sqlite! db-path "PRAGMA integrity_check;")]
    (when-not (= "ok" integrity)
      (throw (ex-info "SQLite integrity_check failed" {:db (str db-path) :result integrity})))
    (let [tables (->> (str/split-lines (run-sqlite! db-path "SELECT name FROM sqlite_master WHERE type='table';"))
                      (remove str/blank?)
                      set)]
      (when-not (every? tables ["tenants" "events" "event_tags"])
        (throw (ex-info "SQLite file is missing required Grain event-store tables"
                        {:db (str db-path) :tables tables})))
      {:integrity integrity
       :tenants (parse-long (run-sqlite! db-path "SELECT COUNT(*) FROM tenants;"))
       :events (parse-long (run-sqlite! db-path "SELECT COUNT(*) FROM events;"))
       :latest-event-time (let [ts (run-sqlite! db-path "SELECT COALESCE(MAX(time), '') FROM events;")]
                            (when (seq ts) ts))})))

(defn- verify-checksum-if-present! [backup-path]
  (let [sha-path (str backup-path ".sha256")]
    (when (fs/exists? sha-path)
      (let [expected (first (str/split (str/trim (slurp sha-path)) #"\s+"))
            actual (sha256-file backup-path)]
        (when-not (= expected actual)
          (throw (ex-info "Backup SHA-256 checksum mismatch"
                          {:path (str backup-path) :expected expected :actual actual})))
        actual))))

(defn- with-uncompressed-copy [backup-path f]
  (let [tmp-dir (fs/create-temp-dir {:prefix "grain-backup-verify-"})
        tmp-db (fs/path tmp-dir "events.sqlite")]
    (try
      (if (str/ends-with? (str/lower-case (str backup-path)) ".gz")
        (gunzip-file! backup-path tmp-db)
        (fs/copy backup-path tmp-db {:replace-existing true}))
      (f tmp-db)
      (finally
        (fs/delete-tree tmp-dir)))))

(defn snapshot!
  "Take an atomic WAL-safe online snapshot of source-db into output-dir, verify integrity, compress, and write a SHA-256 manifest."
  [source-db output-dir]
  (when-not (fs/exists? source-db)
    (throw (ex-info "Source SQLite database does not exist" {:path (str source-db)})))
  (fs/create-dirs output-dir)
  (let [stamp (.format timestamp-fmt (Instant/now))
        tmp-dir (fs/create-temp-dir {:prefix "grain-backup-snap-"})
        raw-snap (fs/path tmp-dir (str "events-" stamp ".sqlite"))
        archive (fs/path output-dir (str "events-" stamp ".sqlite.gz"))
        sha-file (fs/path output-dir (str "events-" stamp ".sqlite.gz.sha256"))]
    (try
      (run-sqlite! source-db (str "PRAGMA busy_timeout = 10000; VACUUM INTO " (sql-quote raw-snap) ";"))
      (let [stats (check-grain-db! raw-snap)]
        (gzip-file! raw-snap archive)
        (let [checksum (sha256-file archive)]
          (spit (str sha-file) (str checksum "  " (fs/file-name archive) "\n"))
          (println (pr-str (assoc stats
                                  :status :ok
                                  :archive (str archive)
                                  :sha256-file (str sha-file)
                                  :sha256 checksum
                                  :bytes (fs/size archive))))))
      (finally
        (fs/delete-tree tmp-dir)))))

(defn verify!
  "Verify checksum (when present), SQLite integrity_check, and Grain event-store tables of a backup file."
  [backup-path]
  (when-not (fs/exists? backup-path)
    (throw (ex-info "Backup file does not exist" {:path (str backup-path)})))
  (let [checksum (or (verify-checksum-if-present! backup-path)
                     (sha256-file backup-path))]
    (with-uncompressed-copy backup-path
      (fn [tmp-db]
        (let [stats (check-grain-db! tmp-db)]
          (println (pr-str (assoc stats
                                  :status :ok
                                  :backup (str backup-path)
                                  :sha256 checksum))))))))

(defn restore!
  "Verify backup-path and restore it cleanly into target-db, clearing stale WAL/SHM sidecars."
  [backup-path target-db force?]
  (when-not (fs/exists? backup-path)
    (throw (ex-info "Backup file does not exist" {:path (str backup-path)})))
  (when (and (fs/exists? target-db) (not force?))
    (throw (ex-info "Target database already exists; pass --force to overwrite after stopping the app"
                    {:target (str target-db)})))
  (verify-checksum-if-present! backup-path)
  (when-let [parent (fs/parent target-db)]
    (fs/create-dirs parent))
  (with-uncompressed-copy backup-path
    (fn [tmp-db]
      (check-grain-db! tmp-db)
      (fs/copy tmp-db target-db {:replace-existing true})
      (doseq [suffix ["-wal" "-shm"]]
        (let [sidecar (str target-db suffix)]
          (when (fs/exists? sidecar)
            (fs/delete sidecar))))
      (let [stats (check-grain-db! target-db)]
        (println (pr-str (assoc stats
                                :status :ok
                                :restored (str target-db))))))))

(defn -main [& args]
  (try
    (case (first args)
      "snapshot"
      (if (= 3 (count args))
        (do (snapshot! (second args) (nth args 2)) 0)
        (throw (ex-info "Usage: sqlite_backup.bb snapshot <source-sqlite> <output-dir>" {})))

      "verify"
      (if (= 2 (count args))
        (do (verify! (second args)) 0)
        (throw (ex-info "Usage: sqlite_backup.bb verify <backup-file>" {})))

      "restore"
      (let [positional (remove #{"--force"} (rest args))
            force? (boolean (some #{"--force"} (rest args)))]
        (if (= 2 (count positional))
          (do (restore! (first positional) (second positional) force?) 0)
          (throw (ex-info "Usage: sqlite_backup.bb restore <backup-file> <target-sqlite> [--force]" {}))))

      (throw (ex-info "Usage: sqlite_backup.bb <snapshot|verify|restore> ..." {})))
    (catch Exception error
      (binding [*out* *err*]
        (println "FAIL:" (ex-message error) (ex-data error)))
      1)))

(when (= *file* (System/getProperty "babashka.file"))
  (System/exit (apply -main *command-line-args*)))
