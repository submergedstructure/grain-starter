(ns app.hosting-backup-test
  "Cross-brick tests covering WAL-safe online SQLite backups, SHA-256 verification,
   restore into a fresh storage directory, and production deployment artifact guardrails."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [config.core :as config]
            [app.user-service.interface :as users]
            [app.web-api.core :as app])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- delete-tree! [dir]
  (when (and dir (.exists (io/file dir)))
    (doseq [file (reverse (file-seq (io/file dir)))]
      (io/delete-file file))))

(defn- run-backup-cli [& args]
  (apply sh/sh "bb" "scripts/sqlite_backup.bb" args))

(defn- parse-edn-output [out]
  (edn/read-string (str/trim out)))

(deftest online-backup-verify-and-restore-preserves-committed-accounts
  (let [root (.toFile (Files/createTempDirectory "grain-hosting-backup-" (make-array FileAttribute 0)))
        live-db (str (io/file root "live" "events.sqlite"))
        backup-dir (str (io/file root "backups"))
        restored-db (str (io/file root "restored" "events.sqlite"))
        base-opts {:webserver/http-port 0
                   :webserver/http-host "127.0.0.1"
                   :env "dev"
                   :nrepl-port nil
                   :auth/signing-secret "test-signing-secret-at-least-32-characters-long"
                   :event-store-conn/type :sqlite}
        live-system (app/start (config/load-env (assoc base-opts :event-store-conn/database-file live-db)))]
    (try
      (let [ctx (::app/context live-system)
            otp (users/start-email-otp! ctx "backup-user@example.org" nil "/")
            verified (users/verify-email-otp! ctx (:challenge-token otp) (:dev-code otp))
            claims (users/session ctx (:session-token verified))
            user-id (:user-id claims)]
        (is (uuid? user-id))

        (testing "online snapshot succeeds while Grain SQLite WAL event store is live"
          (let [{:keys [exit out err]} (run-backup-cli "snapshot" live-db backup-dir)]
            (is (zero? exit) (str out err))
            (let [{:keys [status archive sha256-file events integrity]} (parse-edn-output out)]
              (is (= :ok status))
              (is (= "ok" integrity))
              (is (pos? events))
              (is (.exists (io/file archive)))
              (is (.exists (io/file sha256-file)))

              (testing "verify succeeds on intact archive and detects checksum tampering"
                (let [verify-ok (run-backup-cli "verify" archive)]
                  (is (zero? (:exit verify-ok)) (str (:out verify-ok) (:err verify-ok)))
                  (is (= events (:events (parse-edn-output (:out verify-ok))))))
                (let [orig-sha (slurp sha256-file)]
                  (try
                    (spit sha256-file "0000000000000000000000000000000000000000000000000000000000000000  tampered\n")
                    (let [verify-bad (run-backup-cli "verify" archive)]
                      (is (pos? (:exit verify-bad)))
                      (is (str/includes? (:err verify-bad) "checksum mismatch")))
                    (finally
                      (spit sha256-file orig-sha)))))

              (testing "restore refuses overwrite without --force and restores cleanly into a fresh volume"
                (let [restore-res (run-backup-cli "restore" archive restored-db)]
                  (is (zero? (:exit restore-res)) (str (:out restore-res) (:err restore-res)))
                  (is (= :ok (:status (parse-edn-output (:out restore-res))))))
                (let [no-force (run-backup-cli "restore" archive restored-db)]
                  (is (pos? (:exit no-force)))
                  (is (str/includes? (:err no-force) "--force")))
                (let [with-force (run-backup-cli "restore" archive restored-db "--force")]
                  (is (zero? (:exit with-force)) (str (:out with-force) (:err with-force)))))

              (testing "booting Grain against the restored store preserves committed accounts and active sessions"
                (let [restored-system (app/start (config/load-env (assoc base-opts :event-store-conn/database-file restored-db)))]
                  (try
                    (let [rctx (::app/context restored-system)
                          restored-acct (users/account rctx "backup-user@example.org")]
                      (is (= user-id (:user-id restored-acct)))
                      (is (true? (:active restored-acct)))
                      (is (= user-id (:user-id (users/session rctx (:session-token verified))))))
                    (finally
                      (app/stop restored-system)))))))))
      (finally
        (app/stop live-system)
        (delete-tree! root)))))

(deftest deployment-artifacts-syntax-and-guardrails
  (testing "shell entrypoint passes POSIX sh -n syntax check"
    (let [{:keys [exit err]} (sh/sh "sh" "-n" "deploy/entrypoint.sh")]
      (is (zero? exit) err)))

  (testing "Fly.io, Litestream, entrypoint, and Dockerfile templates contain reusable production defaults"
    (let [fly-toml (slurp "fly.toml")
          litestream-yml (slurp "deploy/litestream.yml")
          entrypoint-sh (slurp "deploy/entrypoint.sh")
          dockerfile (slurp "Dockerfile")]
      (is (str/includes? fly-toml "app = \"my-grain-app\""))
      (is (str/includes? fly-toml "source = \"app_data\""))
      (is (str/includes? fly-toml "destination = \"/data\""))
      (is (str/includes? fly-toml "auto_stop_machines = \"off\""))
      (is (str/includes? fly-toml "min_machines_running = 1"))
      (is (str/includes? fly-toml "path = \"/healthcheck\""))
      (is (str/includes? fly-toml "BACKUP_S3_PATH = \"my-grain-app/events.sqlite\""))
      (is (str/includes? litestream-yml "path: /data/events.sqlite"))
      (is (str/includes? litestream-yml "path: ${BACKUP_S3_PATH}"))
      (is (str/includes? litestream-yml "sync-interval: 10s"))
      (is (str/includes? litestream-yml "snapshot-interval: 24h"))
      (is (str/includes? litestream-yml "retention: 720h"))
      (is (str/includes? entrypoint-sh "BACKUP_S3_PATH=\"${BACKUP_S3_PATH:-grain-starter/events.sqlite}\""))
      (is (str/includes? dockerfile "clojure -T:build uber"))
      (is (str/includes? dockerfile "litestream/litestream:0.3.13"))
      (is (str/includes? dockerfile "components/email-mailpit/deps.edn"))
      (is (str/includes? dockerfile "components/email-ses/deps.edn")))))
