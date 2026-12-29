(ns app.full-app-nrepl-discovery-test
  "Acceptance tests derived from app.allium for Issue #4:
   - GrainApplication/@invariant LocalDevelopmentNreplDiscovery
   - GrainApplication/@invariant Stop

   Exercises the real app.web-api.core start/stop lifecycle inside isolated
   child JVMs rooted in synthetic worktree projects/app working directories so
   real repository .nrepl-port files are never touched and scripts/nrepl.bb
   discovery/evaluation is verified end-to-end."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nrepl.server :as nrepl-server]
            [app.web-api.core :as app])
  (:import [java.io BufferedReader BufferedWriter File InputStreamReader OutputStreamWriter]
           [java.net InetAddress InetSocketAddress ServerSocket Socket URL URLClassLoader URLDecoder]
           [java.nio.file Files Paths]
           [java.nio.file.attribute FileAttribute]
           [java.util.concurrent TimeUnit]
           [java.util.regex Pattern]))

;; --- Workspace And Process Helpers ---

(defn- repo-root []
  (loop [dir (.getCanonicalFile (io/file (System/getProperty "user.dir")))]
    (cond
      (nil? dir)
      (throw (ex-info "Could not locate repository root containing workspace.edn and deps.edn"
                      {:user-dir (System/getProperty "user.dir")}))

      (and (.exists (io/file dir "workspace.edn"))
           (.exists (io/file dir "deps.edn")))
      dir

      :else
      (recur (.getParentFile dir)))))

(defn- nrepl-script-path []
  (str (io/file (repo-root) "scripts" "nrepl.bb")))

(defn- delete-tree! [dir]
  (when (and dir (.exists (io/file dir)))
    (doseq [file (reverse (file-seq (io/file dir)))]
      (io/delete-file file true))))

(defn- with-temp-worktree [f]
  (let [tmp-root (.toFile (Files/createTempDirectory "grain-full-app-nrepl-" (make-array FileAttribute 0)))
        worktree (io/file tmp-root "worktree")
        app-dir (io/file worktree "projects" "app")]
    (try
      (.mkdirs app-dir)
      (spit (io/file worktree "workspace.edn") "{:top-namespace \"app\"}\n")
      (spit (io/file worktree "deps.edn") "{:paths []}\n")
      (f worktree app-dir)
      (finally
        (delete-tree! tmp-root)))))

(defn- url->classpath-entry [^URL u]
  (when (= "file" (.getProtocol u))
    (let [uri (.toURI u)
          raw (if (.isOpaque uri)
                (URLDecoder/decode (.getPath u) "UTF-8")
                (str (Paths/get uri)))]
      (when-not (str/blank? raw)
        (.getCanonicalPath (io/file raw))))))

(defn- classloader-classpath []
  (let [urls (loop [cl (.getClassLoader (class app/start))
                    acc []]
               (if (nil? cl)
                 acc
                 (let [entries (if (instance? URLClassLoader cl)
                                 (keep url->classpath-entry (.getURLs ^URLClassLoader cl))
                                 [])]
                   (recur (.getParent cl) (into acc entries)))))
        sys-cp (->> (str/split (System/getProperty "java.class.path")
                               (re-pattern (Pattern/quote File/pathSeparator)))
                    (remove str/blank?)
                    (map #(.getCanonicalPath (io/file %))))
        all-entries (distinct (concat urls sys-cp))]
    (str/join File/pathSeparator all-entries)))

(defn- java-bin []
  (str (io/file (System/getProperty "java.home") "bin" "java")))

(defn- allocate-free-loopback-port []
  (with-open [sock (ServerSocket. 0 1 (InetAddress/getByName "127.0.0.1"))]
    (.getLocalPort sock)))

(defn- tcp-listening? [port]
  (try
    (with-open [sock (Socket.)]
      (.connect sock (InetSocketAddress. "127.0.0.1" (int port)) 250)
      true)
    (catch Exception _
      false)))

(defn- wait-until-port-closed? [port timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) (long timeout-ms))]
    (loop []
      (cond
        (not (tcp-listening? port)) true
        (>= (System/currentTimeMillis) deadline) false
        :else (do (Thread/sleep 50) (recur))))))

(defn- run-nrepl-cli [& args]
  (let [res (apply sh/sh "bb" (nrepl-script-path) (concat args [:dir (repo-root)]))]
    (assoc res :output (str (:out res) (:err res)))))

(defn- parse-edn-output [res label]
  (try
    (edn/read-string (str/trim (:out res)))
    (catch Exception e
      (is false (str "Expected valid EDN stdout for " label " but got: "
                     (ex-message e) "\nSTDOUT:\n" (:out res) "\nSTDERR:\n" (:err res)))
      nil)))

(defn- find-target [discover-edn target-kw]
  (first (filter #(= target-kw (:target %)) (:targets discover-edn))))

(defn- read-port-file [file]
  (when (.exists (io/file file))
    (parse-long (str/trim (slurp file)))))

;; --- Child JVM Harness ---

(defn- start-child-jvm!
  [{:keys [dir env jvm-props code]}]
  (let [cmd (vec (concat [(java-bin)
                          "--add-opens=java.base/java.nio=ALL-UNNAMED"
                          "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"
                          "-Djava.awt.headless=true"]
                         (map (fn [[k v]] (str "-D" k "=" v)) jvm-props)
                         ["-cp" (classloader-classpath)
                          "clojure.main" "-e" code]))
        pb (ProcessBuilder. ^java.util.List cmd)
        _ (.directory pb (io/file dir))
        proc-env (.environment pb)
        _ (.remove proc-env "NREPL_PORT")
        _ (doseq [[k v] env]
            (if (nil? v)
              (.remove proc-env (str k))
              (.put proc-env (str k) (str v))))
        proc (.start pb)
        stdout (BufferedReader. (InputStreamReader. (.getInputStream proc)))
        stdin (BufferedWriter. (OutputStreamWriter. (.getOutputStream proc)))
        stderr-future (future (slurp (.getErrorStream proc)))]
    {:proc proc
     :stdout stdout
     :stdin stdin
     :stderr-future stderr-future}))

(defn- read-tagged-edn-line!
  [{:keys [stdout stderr-future]} prefix timeout-ms]
  (let [line-fut (future
                   (loop []
                     (when-let [line (.readLine ^BufferedReader stdout)]
                       (if (str/starts-with? line prefix)
                         (edn/read-string (subs line (count prefix)))
                         (recur)))))
        val (deref line-fut timeout-ms ::timeout)]
    (when (= ::timeout val)
      (throw (ex-info (str "Timed out waiting for child JVM line with prefix " (pr-str prefix))
                      {:prefix prefix
                       :stderr (deref stderr-future 200 "<stderr-pending>")})))
    (when (nil? val)
      (throw (ex-info (str "Child JVM exited before emitting " (pr-str prefix))
                      {:prefix prefix
                       :stderr (deref stderr-future 1000 "<stderr-unavailable>")})))
    val))

(defn- send-child-command! [{:keys [stdin]} line]
  (.write ^BufferedWriter stdin (str line "\n"))
  (.flush ^BufferedWriter stdin))

(defn- destroy-child-jvm! [{:keys [^Process proc]}]
  (when (and proc (.isAlive proc))
    (.destroyForcibly proc)
    (.waitFor proc 5 TimeUnit/SECONDS)))

(defn- interactive-app-driver-code
  "Return Clojure code for a child JVM that starts/stops app.web-api.core on
   command over stdin and emits structured EDN status events prefixed with EVENT:."
  [db-file]
  (pr-str
   `(do
      (require '[app.web-api.core :as ~'app]
               '[config.core :as ~'config]
               '[clojure.edn :as ~'edn]
               '[clojure.java.io :as ~'io]
               '[clojure.string :as ~'str])
      (let [emit!# (fn [m#]
                     (println (str "EVENT:" (pr-str m#)))
                     (flush))
            find-sock# (fn [x#]
                         (some #(when (instance? java.net.ServerSocket %) %)
                               (tree-seq coll? seq x#)))
            health-status# (fn [http-port#]
                             (let [client# (java.net.http.HttpClient/newHttpClient)
                                   req# (-> (java.net.http.HttpRequest/newBuilder
                                             (java.net.URI/create (str "http://127.0.0.1:" http-port# "/healthcheck")))
                                            (.timeout (java.time.Duration/ofSeconds 5))
                                            .GET
                                            .build)
                                   resp# (.send client# req# (java.net.http.HttpResponse$BodyHandlers/ofString))]
                               {:status (.statusCode resp#) :body (.body resp#)}))
            base-opts# {:webserver/http-port 0
                        :webserver/http-host "127.0.0.1"
                        :env "dev"
                        :event-store-conn/type :sqlite
                        :event-store-conn/database-file ~db-file}
            rdr# (java.io.BufferedReader. (java.io.InputStreamReader. System/in))]
        (emit!# {:event :driver-ready :user-dir (System/getProperty "user.dir")})
        (loop [sys# nil]
          (when-let [line# (.readLine rdr#)]
            (let [cmd# (clojure.edn/read-string line#)]
              (case (:op cmd#)
                :start
                (let [overrides# (cond-> base-opts#
                                   (contains? cmd# :nrepl-port)
                                   (assoc :nrepl-port (:nrepl-port cmd#)))
                      started# (app/start (config/load-env overrides#))
                      jetty# (get-in started# [:app.web-api.core/http
                                               :ai.obney.grain.webserver.core/server
                                               :io.pedestal.http/server])
                      http-port# (.getLocalPort (first (.getConnectors jetty#)))
                      nrepl-val# (:app.web-api.core/nrepl started#)
                      sock# (when nrepl-val# (find-sock# nrepl-val#))
                      addr# (when sock# (.getInetAddress ^java.net.ServerSocket sock#))]
                  (emit!# {:event :started
                           :http-port http-port#
                           :health (health-status# http-port#)
                           :nrepl-present? (some? nrepl-val#)
                           :nrepl-socket-port (when sock# (.getLocalPort ^java.net.ServerSocket sock#))
                           :nrepl-bind-host (when addr# (.getHostAddress addr#))
                           :nrepl-loopback? (when addr# (.isLoopbackAddress addr#))})
                  (recur started#))

                :stop
                (do
                  (when sys#
                    (app/stop sys#))
                  (emit!# {:event :stopped})
                  (recur nil))

                :quit
                (do
                  (when sys#
                    (app/stop sys#))
                  (emit!# {:event :bye}))))))))))

(defn- partial-startup-failure-driver-code
  "Return Clojure code for a child JVM that injects a failure in tools/install!
   immediately after ig/init starts ::nrepl inside app.web-api.core/start and
   emits a single RESULT: EDN map reporting pre- and post-failure state."
  [db-file]
  (pr-str
   `(do
      (require '[ai.obney.grain.code-agent-tools.interface :as ~'tools]
               '[app.web-api.core :as ~'app]
               '[config.core :as ~'config]
               '[clojure.java.io :as ~'io]
               '[clojure.string :as ~'str])
      (let [tcp-open?# (fn [p#]
                         (try
                           (with-open [s# (java.net.Socket.)]
                             (.connect s# (java.net.InetSocketAddress. "127.0.0.1" (int p#)) 250)
                             true)
                           (catch Exception _# false)))
            port-file# (io/file ".nrepl-port")
            observed# (atom {:port-file-existed-before-failure? false
                             :port-before-failure nil
                             :tcp-listening-before-failure? false})
            opts# (config/load-env {:webserver/http-port 0
                                    :webserver/http-host "127.0.0.1"
                                    :env "dev"
                                    :nrepl-port 0
                                    :event-store-conn/type :sqlite
                                    :event-store-conn/database-file ~db-file})
            caught# (try
                      (with-redefs [tools/install!
                                    (fn [_#]
                                      (let [exists?# (.exists port-file#)
                                            port# (when exists?#
                                                    (parse-long (str/trim (slurp port-file#))))
                                            listening?# (boolean (and port# (tcp-open?# port#)))]
                                        (reset! observed#
                                                {:port-file-existed-before-failure? exists?#
                                                 :port-before-failure port#
                                                 :tcp-listening-before-failure? listening?#})
                                        (throw (ex-info "Simulated startup failure after ::nrepl"
                                                        {:simulated-failure true}))))]
                        (app/start opts#)
                        nil)
                      (catch clojure.lang.ExceptionInfo e#
                        (ex-data e#)))
            pre# @observed#
            post-exists?# (.exists port-file#)
            post-listening?# (boolean (and (:port-before-failure pre#)
                                           (tcp-open?# (:port-before-failure pre#))))]
        (println (str "RESULT:"
                      (pr-str (merge pre#
                                     {:caught-simulated-failure? (true? (:simulated-failure caught#))
                                      :port-file-exists-after-failure? post-exists?#
                                      :tcp-listening-after-failure? post-listening?#}))))
        (flush)))))

;; --- Default Opt In Guardrails ---

(deftest default-unset-nrepl-port-starts-no-server-and-writes-no-port-files
  (with-temp-worktree
    (fn [worktree app-dir]
      (let [db-file (str (io/file app-dir "storage" "events.sqlite"))
            app-port-file (io/file app-dir ".nrepl-port")
            brick-port-file (io/file worktree ".nrepl-port")
            child (start-child-jvm! {:dir app-dir
                                     :code (interactive-app-driver-code db-file)})]
        (try
          (let [ready (read-tagged-edn-line! child "EVENT:" 30000)]
            (is (= :driver-ready (:event ready))))
          (send-child-command! child (pr-str {:op :start :nrepl-port nil}))
          (let [started (read-tagged-edn-line! child "EVENT:" 30000)]
            (is (= :started (:event started)))
            (is (= {:status 200 :body "OK"} (:health started))
                "Application must start cleanly and serve /healthcheck with default :nrepl-port nil")
            (is (false? (:nrepl-present? started))
                "Default :nrepl-port nil must start no nREPL server")
            (is (not (.exists app-port-file))
                "Default :nrepl-port nil must write zero projects/app/.nrepl-port files")
            (is (not (.exists brick-port-file))
                "Default :nrepl-port nil must write zero repository-root .nrepl-port files")
            (let [disc (run-nrepl-cli "discover" "--root" (str worktree) "--edn")
                  parsed (parse-edn-output disc "unset nrepl-port discover")]
              (is (pos? (:exit disc)) (:output disc))
              (is (= :missing (:status (find-target parsed :app))))
              (is (= :missing (:status (find-target parsed :brick))))))
          (send-child-command! child (pr-str {:op :stop}))
          (is (= :stopped (:event (read-tagged-edn-line! child "EVENT:" 20000))))
          (is (not (.exists app-port-file)))
          (is (not (.exists brick-port-file)))
          (send-child-command! child (pr-str {:op :quit}))
          (is (= :bye (:event (read-tagged-edn-line! child "EVENT:" 10000))))
          (finally
            (destroy-child-jvm! child)))))))

;; --- Configured Lifecycle Ephemeral And Explicit Ports ---

(deftest configured-nrepl-port-ephemeral-and-explicit-lifecycle-and-discovery
  (with-temp-worktree
    (fn [worktree app-dir]
      (let [db-file (str (io/file app-dir "storage" "events.sqlite"))
            app-port-file (io/file app-dir ".nrepl-port")
            brick-port-file (io/file worktree ".nrepl-port")
            child (start-child-jvm! {:dir app-dir
                                     :env {"NREPL_PORT" "0"}
                                     :code (interactive-app-driver-code db-file)})]
        (try
          (is (= :driver-ready (:event (read-tagged-edn-line! child "EVENT:" 30000))))

          (testing "ephemeral NREPL_PORT=0 binds 127.0.0.1, writes actual bound port to projects/app/.nrepl-port, supports zero-flag bb discovery/eval, and removes file on clean stop"
            (send-child-command! child (pr-str {:op :start}))
            (let [started (read-tagged-edn-line! child "EVENT:" 30000)
                  bound-port (:nrepl-socket-port started)]
              (is (= :started (:event started)))
              (is (= {:status 200 :body "OK"} (:health started)))
              (is (true? (:nrepl-present? started)))
              (is (true? (:nrepl-loopback? started))
                  "Full-app nREPL must bind strictly to loopback 127.0.0.1")
              (is (= "127.0.0.1" (:nrepl-bind-host started))
                  "Full-app nREPL bind host must be 127.0.0.1")
              (is (and (integer? bound-port) (<= 1 bound-port 65535))
                  (str "Ephemeral NREPL_PORT=0 must bind a real positive port, got " bound-port))
              (is (.exists app-port-file)
                  "Starting app with NREPL_PORT=0 must write projects/app/.nrepl-port")
              (is (not (.exists brick-port-file))
                  "Starting app from projects/app must not touch repository-root .nrepl-port")
              (is (= bound-port (read-port-file app-port-file))
                  "projects/app/.nrepl-port must record the actual bound port rather than 0")

              (let [disc (run-nrepl-cli "discover" "--root" (str worktree) "--edn")
                    parsed (parse-edn-output disc "ephemeral live discover")
                    app-target (find-target parsed :app)
                    brick-target (find-target parsed :brick)]
                (is (zero? (:exit disc)) (:output disc))
                (is (= :live (:status app-target)))
                (is (= "127.0.0.1" (:host app-target)))
                (is (= bound-port (:port app-target)))
                (is (= "projects/app/.nrepl-port" (:relative-path app-target)))
                (is (= :missing (:status brick-target))))

              (let [eval-res (run-nrepl-cli "eval" "--root" (str worktree)
                                            "-e" "(do (require 'ai.obney.grain.code-agent-tools.interface) (ai.obney.grain.code-agent-tools.interface/invoke-query {:query/name :status/ping}))")]
                (is (zero? (:exit eval-res))
                    (str "Zero-flag bb scripts/nrepl.bb eval must reach live full-app nREPL:\n" (:output eval-res)))
                (is (= {:query/result :pong}
                       (parse-edn-output eval-res "zero-flag live app query eval"))
                    (str "Evaluated query against live Grain app must return {:query/result :pong}, got:\n" (:output eval-res))))

              (send-child-command! child (pr-str {:op :stop}))
              (is (= :stopped (:event (read-tagged-edn-line! child "EVENT:" 20000))))
              (is (not (.exists app-port-file))
                  "Clean app.web-api.core/stop must remove projects/app/.nrepl-port")
              (is (wait-until-port-closed? bound-port 5000)
                  "Clean app.web-api.core/stop must stop the nREPL listener")
              (let [disc-after (run-nrepl-cli "discover" "--root" (str worktree) "--target" "app" "--edn")
                    parsed-after (parse-edn-output disc-after "after clean stop discover")]
                (is (pos? (:exit disc-after)) (:output disc-after))
                (is (= :missing (:status (find-target parsed-after :app)))))))

          (testing "explicit non-zero :nrepl-port writes exact port to projects/app/.nrepl-port and cleans up on stop"
            (let [explicit-port (allocate-free-loopback-port)]
              (send-child-command! child (pr-str {:op :start :nrepl-port explicit-port}))
              (let [started (read-tagged-edn-line! child "EVENT:" 30000)]
                (is (= :started (:event started)))
                (is (= "127.0.0.1" (:nrepl-bind-host started)))
                (is (= explicit-port (:nrepl-socket-port started)))
                (is (.exists app-port-file)
                    "Starting app with explicit :nrepl-port must write projects/app/.nrepl-port")
                (is (= explicit-port (read-port-file app-port-file)))
                (let [eval-res (run-nrepl-cli "eval" "--root" (str worktree) "-e" "(+ 20 22)")]
                  (is (zero? (:exit eval-res)) (:output eval-res))
                  (is (str/includes? (:out eval-res) "42") (:output eval-res)))
                (send-child-command! child (pr-str {:op :stop}))
                (is (= :stopped (:event (read-tagged-edn-line! child "EVENT:" 20000))))
                (is (not (.exists app-port-file))
                    "Clean stop after explicit :nrepl-port must remove projects/app/.nrepl-port")
                (is (wait-until-port-closed? explicit-port 5000)))))

          (send-child-command! child (pr-str {:op :quit}))
          (is (= :bye (:event (read-tagged-edn-line! child "EVENT:" 10000))))
          (finally
            (destroy-child-jvm! child)))))))

;; --- Side By Side Brick And App Disambiguation ---

(deftest disjoint-side-by-side-brick-and-app-nrepl-disambiguation
  (with-temp-worktree
    (fn [worktree app-dir]
      (let [db-file (str (io/file app-dir "storage" "events.sqlite"))
            brick-port-file (io/file worktree ".nrepl-port")
            app-port-file (io/file app-dir ".nrepl-port")
            brick-server (nrepl-server/start-server :bind "127.0.0.1" :port 0)
            brick-port (:port brick-server)
            brick-content (str brick-port "\n")
            _ (spit brick-port-file brick-content)
            child (start-child-jvm! {:dir app-dir
                                     :jvm-props {"grain.test.nrepl.role" "app"}
                                     :code (interactive-app-driver-code db-file)})]
        (try
          (is (= :driver-ready (:event (read-tagged-edn-line! child "EVENT:" 30000))))
          (send-child-command! child (pr-str {:op :start :nrepl-port 0}))
          (let [started (read-tagged-edn-line! child "EVENT:" 30000)
                app-port (:nrepl-socket-port started)]
            (is (= :started (:event started)))
            (is (.exists app-port-file)
                "Full app must write projects/app/.nrepl-port alongside existing brick .nrepl-port")
            (is (= app-port (read-port-file app-port-file)))
            (is (.exists brick-port-file)
                "Full app start must not remove repository-root .nrepl-port")
            (is (= brick-content (slurp brick-port-file))
                "Full app start must not overwrite repository-root .nrepl-port")
            (is (not= brick-port app-port))

            (testing "discover lists both brick and app as live simultaneously"
              (let [disc (run-nrepl-cli "discover" "--root" (str worktree) "--edn")
                    parsed (parse-edn-output disc "side-by-side live discover")]
                (is (zero? (:exit disc)) (:output disc))
                (is (= :live (:status (find-target parsed :brick))))
                (is (= brick-port (:port (find-target parsed :brick))))
                (is (= :live (:status (find-target parsed :app))))
                (is (= app-port (:port (find-target parsed :app))))))

            (testing "zero-flag eval fails fast asking for explicit --target and --target app/brick route to the right JVMs"
              (let [ambig (run-nrepl-cli "eval" "--root" (str worktree) "-e" "(+ 1 2)")]
                (is (pos? (:exit ambig))
                    (str "Dual-live eval without --target must fail fast:\n" (:output ambig)))
                (is (str/includes? (:output ambig) (str brick-port)) (:output ambig))
                (is (str/includes? (:output ambig) (str app-port)) (:output ambig))
                (is (str/includes? (:output ambig) "--target brick") (:output ambig))
                (is (str/includes? (:output ambig) "--target app") (:output ambig)))

              (let [app-eval (run-nrepl-cli "eval" "--root" (str worktree)
                                            "--target" "app"
                                            "-e" "(System/getProperty \"grain.test.nrepl.role\")")
                    brick-eval (run-nrepl-cli "eval" "--root" (str worktree)
                                              "--target" "brick"
                                              "-e" "(System/getProperty \"grain.test.nrepl.role\")")]
                (is (zero? (:exit app-eval)) (:output app-eval))
                (is (str/includes? (:out app-eval) "\"app\"") (:output app-eval))
                (is (zero? (:exit brick-eval)) (:output brick-eval))
                (is (= "nil" (str/trim (:out brick-eval))) (:output brick-eval))))

            (testing "clean app stop removes only projects/app/.nrepl-port and preserves brick .nrepl-port"
              (send-child-command! child (pr-str {:op :stop}))
              (is (= :stopped (:event (read-tagged-edn-line! child "EVENT:" 20000))))
              (is (not (.exists app-port-file))
                  "Clean app stop must remove projects/app/.nrepl-port")
              (is (.exists brick-port-file)
                  "Clean app stop must preserve repository-root brick .nrepl-port")
              (is (= brick-content (slurp brick-port-file)))
              (let [disc-after (run-nrepl-cli "discover" "--root" (str worktree) "--edn")
                    parsed-after (parse-edn-output disc-after "post-app-stop discover")]
                (is (zero? (:exit disc-after)) (:output disc-after))
                (is (= :live (:status (find-target parsed-after :brick))))
                (is (= :missing (:status (find-target parsed-after :app)))))
              (let [brick-auto (run-nrepl-cli "eval" "--root" (str worktree) "-e" "(+ 40 2)")]
                (is (zero? (:exit brick-auto)) (:output brick-auto))
                (is (str/includes? (:out brick-auto) "42") (:output brick-auto)))))

          (send-child-command! child (pr-str {:op :quit}))
          (is (= :bye (:event (read-tagged-edn-line! child "EVENT:" 10000))))
          (finally
            (destroy-child-jvm! child)
            (nrepl-server/stop-server brick-server)))))))

;; --- Partial Startup Failure Cleanup ---

(deftest partial-startup-failure-after-nrepl-cleans-up-server-and-port-file
  (with-temp-worktree
    (fn [worktree app-dir]
      (let [db-file (str (io/file app-dir "storage" "events.sqlite"))
            app-port-file (io/file app-dir ".nrepl-port")
            child (start-child-jvm! {:dir app-dir
                                     :code (partial-startup-failure-driver-code db-file)})]
        (try
          (let [result (read-tagged-edn-line! child "RESULT:" 30000)]
            (is (true? (:port-file-existed-before-failure? result))
                "Startup must have written projects/app/.nrepl-port when ::nrepl initialized before failure")
            (is (and (integer? (:port-before-failure result))
                     (<= 1 (:port-before-failure result) 65535))
                (str "Recorded port before failure must be a valid positive port, got " result))
            (is (true? (:tcp-listening-before-failure? result))
                "nREPL server must have been actively listening before startup failure")
            (is (true? (:caught-simulated-failure? result))
                "app.web-api.core/start must rethrow the startup failure")
            (is (false? (:port-file-exists-after-failure? result))
                "Partial startup failure must remove projects/app/.nrepl-port")
            (is (not (.exists app-port-file))
                "projects/app/.nrepl-port must be absent on disk after partial startup failure")
            (is (false? (:tcp-listening-after-failure? result))
                "Partial startup failure must stop the already-started nREPL server")
            (when-let [port (:port-before-failure result)]
              (is (wait-until-port-closed? port 5000)
                  "Bound nREPL port must remain closed after partial startup failure"))
            (let [disc (run-nrepl-cli "discover" "--root" (str worktree) "--target" "app" "--edn")
                  parsed (parse-edn-output disc "after partial failure discover")]
              (is (pos? (:exit disc)) (:output disc))
              (is (= :missing (:status (find-target parsed :app))))))
          (finally
            (destroy-child-jvm! child)))))))

;; --- Abrupt Crash Stale Port Discovery ---

(deftest abrupt-crash-leaves-stale-port-file-detected-readonly-without-mutation
  (with-temp-worktree
    (fn [worktree app-dir]
      (let [db-file (str (io/file app-dir "storage" "events.sqlite"))
            app-port-file (io/file app-dir ".nrepl-port")
            child (start-child-jvm! {:dir app-dir
                                     :code (interactive-app-driver-code db-file)})]
        (try
          (is (= :driver-ready (:event (read-tagged-edn-line! child "EVENT:" 30000))))
          (send-child-command! child (pr-str {:op :start :nrepl-port 0}))
          (let [started (read-tagged-edn-line! child "EVENT:" 30000)
                bound-port (:nrepl-socket-port started)]
            (is (= :started (:event started)))
            (is (.exists app-port-file)
                "Running full app must write projects/app/.nrepl-port before abrupt termination")
            (when (.exists app-port-file)
              (let [raw-content (slurp app-port-file)
                    live-disc (run-nrepl-cli "discover" "--root" (str worktree) "--target" "app" "--edn")]
                (is (zero? (:exit live-disc)) (:output live-disc))
                (is (= bound-port (read-port-file app-port-file)))

                (destroy-child-jvm! child)
                (is (wait-until-port-closed? bound-port 5000)
                    "Abruptly terminated child JVM must release its nREPL socket")

                (let [stale-edn-res (run-nrepl-cli "discover" "--root" (str worktree) "--target" "app" "--edn")
                      stale-edn (parse-edn-output stale-edn-res "abrupt crash stale discover --edn")
                      stale-text-res (run-nrepl-cli "discover" "--root" (str worktree) "--target" "app")]
                  (is (pos? (:exit stale-edn-res)) (:output stale-edn-res))
                  (is (= :stale (:status (find-target stale-edn :app))))
                  (is (= bound-port (:port (find-target stale-edn :app))))
                  (is (pos? (:exit stale-text-res)) (:output stale-text-res))
                  (is (boolean (re-find #"(?i)\bstale\b" (:output stale-text-res))) (:output stale-text-res))
                  (is (str/includes? (:output stale-text-res) (str bound-port)) (:output stale-text-res))
                  (is (.exists app-port-file)
                      "Read-only discovery must never delete a stale projects/app/.nrepl-port file")
                  (is (= raw-content (slurp app-port-file))
                      "Read-only discovery must never mutate a stale projects/app/.nrepl-port file")))))
          (finally
            (destroy-child-jvm! child)))))))
