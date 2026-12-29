#!/usr/bin/env bb

(ns nrepl-test
  "Deterministic unit and integration tests for scripts/nrepl.bb covering
   worktree-bounded discovery, stale-port read-only reporting, multi-target
   ambiguity fail-fast, stateless eval input modes, bounded printing,
   timeout enforcement, and structured exception diagnostics."
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]]
            [nrepl.core :as nrepl])
  (:import [java.net InetAddress ServerSocket]))

;; --- Paths And Constants ---

(def repo-root
  (str (fs/canonicalize (fs/path (fs/parent *file*) ".." ".."))))

(def nrepl-script
  (str (fs/path repo-root "scripts" "nrepl.bb")))

(def brick-start-command
  "clojure -M:dev:test:nrepl")

(def app-start-command
  "(cd projects/app && NREPL_PORT=7888 clojure -M:run)")

;; --- Fixture And Process Helpers ---

(defn unused-loopback-port
  "Allocate and immediately release an ephemeral 127.0.0.1 TCP port."
  []
  (with-open [sock (ServerSocket. 0 1 (InetAddress/getByName "127.0.0.1"))]
    (.getLocalPort sock)))

(defn start-nrepl-server!
  "Spawn an isolated Babashka nREPL server on an ephemeral 127.0.0.1 port."
  ([]
   (start-nrepl-server! nil))
  ([init-code]
   (let [bootstrap (str "(require '[babashka.nrepl.server :as srv]) "
                        (when init-code (str init-code " "))
                        "(let [s (srv/start-server! {:host \"127.0.0.1\" :port 0})] "
                        "  (println \"READY_PORT\" (.getLocalPort (:socket s))) "
                        "  (flush) "
                        "  @(promise))")
         proc (process/process {:out :stream :err :inherit} "bb" "-e" bootstrap)
         port-future (future
                       (with-open [rdr (io/reader (:out proc))]
                         (loop []
                           (when-let [line (.readLine rdr)]
                             (if (str/starts-with? line "READY_PORT ")
                               (Long/parseLong (str/trim (subs line (count "READY_PORT "))))
                               (recur))))))
         port (deref port-future 10000 ::timeout)]
     (when (or (= ::timeout port) (nil? port))
       (try (process/destroy-tree proc) (catch Exception _ nil))
       (throw (ex-info "Timed out waiting for test babashka.nrepl.server to start" {})))
     {:proc proc :port port})))

(defn stop-nrepl-server!
  "Terminate a test Babashka nREPL server process cleanly."
  [{:keys [proc]}]
  (when proc
    (try (process/destroy-tree proc) (catch Exception _ nil))
    (try (process/destroy proc) (catch Exception _ nil))))

(defn with-nrepl-server
  "Run f with the ephemeral loopback port of an isolated test nREPL server."
  ([f]
   (with-nrepl-server nil f))
  ([init-code f]
   (let [server (start-nrepl-server! init-code)]
     (try
       (f (:port server))
       (finally
         (stop-nrepl-server! server))))))

(defn with-temp-repo
  "Create an isolated temp tree containing a synthetic Grain Starter repo/worktree."
  [f]
  (let [tmp-root (fs/create-temp-dir {:prefix "grain-nrepl-test-"})
        repo-dir (fs/path tmp-root "worktree")]
    (try
      (fs/create-dirs (fs/path repo-dir "projects" "app"))
      (fs/create-dirs (fs/path repo-dir "components" "demo"))
      (spit (str (fs/path repo-dir "workspace.edn")) "{:top-namespace \"app\"}\n")
      (spit (str (fs/path repo-dir "deps.edn")) "{:paths []}\n")
      (f tmp-root repo-dir)
      (finally
        (fs/delete-tree tmp-root)))))

(defn write-port-file!
  "Write a .nrepl-port file with an exact trailing newline."
  [path port]
  (fs/create-dirs (fs/parent path))
  (let [content (str port "\n")]
    (spit (str path) content)
    content))

(defn run-nrepl
  "Execute scripts/nrepl.bb via bb with optional working dir and stdin payload."
  ([opts & args]
   (let [{:keys [dir in]} opts
         start-ns (System/nanoTime)
         shell-opts (cond-> {:dir (str (or dir repo-root))
                             :out :string
                             :err :string
                             :continue true}
                      (some? in) (assoc :in in))
         res (apply process/shell shell-opts "bb" nrepl-script args)
         elapsed-ms (long (/ (- (System/nanoTime) start-ns) 1000000))]
     (assoc res
            :output (str (:out res) (:err res))
            :elapsed-ms elapsed-ms))))

(defn raw-nrepl-eval
  "Evaluate code directly via built-in nrepl.core in a fresh session."
  [port code]
  (with-open [conn (nrepl/connect :host "127.0.0.1" :port port)]
    (let [client (nrepl/client conn 5000)]
      (vec (nrepl/response-values (nrepl/message client {:op "eval" :code code}))))))

(defn parse-edn-stdout
  "Parse stdout as EDN, failing the test with raw output on parse error."
  [res label]
  (try
    (edn/read-string (str/trim (:out res)))
    (catch Exception e
      (is false (str "Expected valid EDN stdout for " label " but got error: "
                     (ex-message e) "\nSTDOUT:\n" (:out res) "\nSTDERR:\n" (:err res)))
      nil)))

;; --- Script Contract And Zero Dependencies ---

(deftest script-contract-and-zero-deps
  (testing "scripts/nrepl.bb exists, is executable, and uses built-in bb libraries only"
    (is (fs/exists? nrepl-script)
        "scripts/nrepl.bb must exist")
    (when (fs/exists? nrepl-script)
      (let [content (slurp nrepl-script)
            first-line (first (str/split-lines content))]
        (is (fs/executable? nrepl-script)
            "scripts/nrepl.bb must be executable")
        (is (= "#!/usr/bin/env bb" first-line)
            "scripts/nrepl.bb must start with #!/usr/bin/env bb")
        (is (str/includes? content "nrepl.core")
            "scripts/nrepl.bb must use built-in nrepl.core")
        (is (str/includes? content "babashka.cli")
            "scripts/nrepl.bb must use built-in babashka.cli")
        (is (str/includes? content "babashka.fs")
            "scripts/nrepl.bb must use built-in babashka.fs")
        (is (not (str/includes? content "babashka.deps/add-deps"))
            "scripts/nrepl.bb must have zero external dependencies")
        (is (not (fs/exists? (fs/path repo-root "bb.edn")))
            "Repository must not introduce a root bb.edn"))))

  (testing "scripts/nrepl.bb passes repository static lint checks"
    (doseq [lint-name ["lint_code_comments.bb"
                       "lint_no_declare.bb"
                       "lint_explicit_dependencies.bb"]]
      (let [res (process/shell {:dir repo-root :out :string :err :string :continue true}
                               "bb" (str (fs/path repo-root "scripts" lint-name)) nrepl-script)]
        (is (zero? (:exit res))
            (str lint-name " must pass on scripts/nrepl.bb:\n" (:out res) (:err res)))))))

;; --- Discovery Live Missing And Stale Targets ---

(deftest discover-live-targets-and-edn-output
  (with-temp-repo
    (fn [_ repo-dir]
      (with-nrepl-server
        "(def test-target-id :brick)"
        (fn [brick-port]
          (with-nrepl-server
            "(def test-target-id :app)"
            (fn [app-port]
              (let [brick-file (fs/path repo-dir ".nrepl-port")
                    app-file (fs/path repo-dir "projects" "app" ".nrepl-port")]

                (testing "single live brick target reports live status and supports --target filtering and --edn"
                  (write-port-file! brick-file brick-port)
                  (let [res (run-nrepl {} "discover" "--root" (str repo-dir))]
                    (is (zero? (:exit res)) (:output res))
                    (is (str/includes? (:output res) (str brick-port)) (:output res))
                    (is (boolean (re-find #"(?i)\bbrick\b" (:output res))) (:output res))
                    (is (boolean (re-find #"(?i)\blive\b" (:output res))) (:output res)))

                  (let [edn-res (run-nrepl {} "discover" "--root" (str repo-dir) "--edn")
                        parsed (parse-edn-stdout edn-res "live brick discover --edn")
                        serialized (pr-str parsed)]
                    (is (zero? (:exit edn-res)) (:output edn-res))
                    (is (some? parsed))
                    (is (str/includes? serialized (str brick-port)) serialized)
                    (is (boolean (re-find #"(?i):live" serialized)) serialized))

                  (let [brick-only (run-nrepl {} "discover" "--root" (str repo-dir) "--target" "brick")]
                    (is (zero? (:exit brick-only)) (:output brick-only))
                    (is (str/includes? (:output brick-only) (str brick-port)) (:output brick-only)))

                  (let [missing-app (run-nrepl {} "discover" "--root" (str repo-dir) "--target" "app")]
                    (is (pos? (:exit missing-app))
                        (str "discover --target app must exit non-zero when app is missing:\n" (:output missing-app)))
                    (is (boolean (re-find #"(?i)\bmissing\b" (:output missing-app))) (:output missing-app))
                    (is (str/includes? (:output missing-app) app-start-command) (:output missing-app))))

                (testing "single live app target reports live status and filters brick cleanly"
                  (fs/delete-if-exists brick-file)
                  (write-port-file! app-file app-port)
                  (let [res (run-nrepl {} "discover" "--root" (str repo-dir))]
                    (is (zero? (:exit res)) (:output res))
                    (is (str/includes? (:output res) (str app-port)) (:output res))
                    (is (boolean (re-find #"(?i)\bapp\b" (:output res))) (:output res))
                    (is (boolean (re-find #"(?i)\blive\b" (:output res))) (:output res)))

                  (let [app-only (run-nrepl {} "discover" "--root" (str repo-dir) "--target" "app")]
                    (is (zero? (:exit app-only)) (:output app-only))
                    (is (str/includes? (:output app-only) (str app-port)) (:output app-only)))

                  (let [missing-brick (run-nrepl {} "discover" "--root" (str repo-dir) "--target" "brick")]
                    (is (pos? (:exit missing-brick))
                        (str "discover --target brick must exit non-zero when brick is missing:\n" (:output missing-brick)))
                    (is (boolean (re-find #"(?i)\bmissing\b" (:output missing-brick))) (:output missing-brick))
                    (is (str/includes? (:output missing-brick) brick-start-command) (:output missing-brick))))

                (testing "both live brick and app targets appear together in text and --edn output"
                  (write-port-file! brick-file brick-port)
                  (let [res (run-nrepl {} "discover" "--root" (str repo-dir))]
                    (is (zero? (:exit res)) (:output res))
                    (is (str/includes? (:output res) (str brick-port)) (:output res))
                    (is (str/includes? (:output res) (str app-port)) (:output res))
                    (is (boolean (re-find #"(?i)\bbrick\b" (:output res))) (:output res))
                    (is (boolean (re-find #"(?i)\bapp\b" (:output res))) (:output res)))

                  (let [edn-res (run-nrepl {} "discover" "--root" (str repo-dir) "--edn")
                        parsed (parse-edn-stdout edn-res "dual live discover --edn")
                        serialized (pr-str parsed)]
                    (is (zero? (:exit edn-res)) (:output edn-res))
                    (is (str/includes? serialized (str brick-port)) serialized)
                    (is (str/includes? serialized (str app-port)) serialized)))))))))))

(deftest discover-missing-and-stale-ports-are-readonly
  (with-temp-repo
    (fn [_ repo-dir]
      (let [brick-file (fs/path repo-dir ".nrepl-port")
            app-file (fs/path repo-dir "projects" "app" ".nrepl-port")]

        (testing "missing targets exit non-zero, print startup commands, and never auto-start or create port files"
          (let [res (run-nrepl {} "discover" "--root" (str repo-dir))]
            (is (pos? (:exit res))
                (str "discover with no targets must exit non-zero:\n" (:output res)))
            (is (boolean (re-find #"(?i)\bmissing\b" (:output res))) (:output res))
            (is (str/includes? (:output res) brick-start-command) (:output res))
            (is (str/includes? (:output res) app-start-command) (:output res))
            (is (not (fs/exists? brick-file))
                "discover must never create .nrepl-port or auto-start a JVM")
            (is (not (fs/exists? app-file))
                "discover must never create projects/app/.nrepl-port or auto-start a JVM"))

          (let [edn-res (run-nrepl {} "discover" "--root" (str repo-dir) "--edn")
                parsed (parse-edn-stdout edn-res "missing targets discover --edn")
                serialized (pr-str parsed)]
            (is (pos? (:exit edn-res)) (:output edn-res))
            (is (some? parsed))
            (is (boolean (re-find #"(?i):missing" serialized)) serialized)))

        (testing "stale brick .nrepl-port exits non-zero, distinguishes stale vs missing, and leaves file untouched"
          (let [dead-port (unused-loopback-port)
                expected-content (write-port-file! brick-file dead-port)
                res (run-nrepl {} "discover" "--root" (str repo-dir))]
            (is (pos? (:exit res))
                (str "discover with stale brick port must exit non-zero:\n" (:output res)))
            (is (boolean (re-find #"(?i)\bstale\b" (:output res))) (:output res))
            (is (boolean (re-find #"(?i)\bmissing\b" (:output res))) (:output res))
            (is (str/includes? (:output res) (str dead-port)) (:output res))
            (is (str/includes? (:output res) brick-start-command) (:output res))
            (is (str/includes? (:output res) app-start-command) (:output res))
            (is (fs/exists? brick-file)
                "discover must never delete a stale brick .nrepl-port file")
            (is (= expected-content (slurp (str brick-file)))
                "discover must never mutate a stale brick .nrepl-port file"))

          (let [edn-res (run-nrepl {} "discover" "--root" (str repo-dir) "--edn")
                parsed (parse-edn-stdout edn-res "stale brick discover --edn")
                serialized (pr-str parsed)]
            (is (pos? (:exit edn-res)) (:output edn-res))
            (is (boolean (re-find #"(?i):stale" serialized)) serialized)
            (is (boolean (re-find #"(?i):missing" serialized)) serialized)))

        (testing "stale app .nrepl-port exits non-zero, reports stale, and leaves file untouched"
          (fs/delete-if-exists brick-file)
          (let [dead-port (unused-loopback-port)
                expected-content (write-port-file! app-file dead-port)
                res (run-nrepl {} "discover" "--root" (str repo-dir))]
            (is (pos? (:exit res))
                (str "discover with stale app port must exit non-zero:\n" (:output res)))
            (is (boolean (re-find #"(?i)\bstale\b" (:output res))) (:output res))
            (is (str/includes? (:output res) (str dead-port)) (:output res))
            (is (str/includes? (:output res) app-start-command) (:output res))
            (is (fs/exists? app-file)
                "discover must never delete a stale projects/app/.nrepl-port file")
            (is (= expected-content (slurp (str app-file)))
                "discover must never mutate a stale projects/app/.nrepl-port file")))))))

;; --- Worktree Boundary Isolation ---

(deftest worktree-boundary-isolation-never-walks-parent-directories
  (with-temp-repo
    (fn [tmp-root repo-dir]
      (with-nrepl-server
        "(def test-origin :parent-leak)"
        (fn [parent-port]
          (write-port-file! (fs/path tmp-root ".nrepl-port") parent-port)
          (let [nested-dir (fs/path repo-dir "components" "demo")]

            (testing "discover with --root ignores a live .nrepl-port in a parent directory"
              (let [res (run-nrepl {} "discover" "--root" (str repo-dir))]
                (is (pos? (:exit res))
                    (str "discover must fail when only parent dir has live .nrepl-port:\n" (:output res)))
                (is (boolean (re-find #"(?i)\bmissing\b" (:output res)))
                    (str "discover must report missing worktree targets:\n" (:output res)))
                (is (str/includes? (:output res) brick-start-command)
                    (str "discover must print startup guidance when worktree has no live nREPL:\n" (:output res)))
                (is (not (str/includes? (:output res) (str parent-port)))
                    (str "discover must never expose parent directory port:\n" (:output res)))))

            (testing "discover run inside worktree root without --root never walks above worktree root"
              (let [res (run-nrepl {:dir repo-dir} "discover")]
                (is (pos? (:exit res))
                    (str "discover in worktree cwd must fail when only parent dir has live .nrepl-port:\n" (:output res)))
                (is (boolean (re-find #"(?i)\bmissing\b" (:output res)))
                    (str "discover in worktree cwd must report missing targets:\n" (:output res)))
                (is (str/includes? (:output res) brick-start-command)
                    (str "discover in worktree cwd must print startup guidance:\n" (:output res)))
                (is (not (str/includes? (:output res) (str parent-port)))
                    (str "discover in worktree cwd must ignore parent port:\n" (:output res)))))

            (testing "discover run from nested worktree subdir stops at worktree root and ignores parent dir"
              (let [res (run-nrepl {:dir nested-dir} "discover")]
                (is (pos? (:exit res))
                    (str "discover in nested subdir must not cross worktree root to parent dir:\n" (:output res)))
                (is (boolean (re-find #"(?i)\bmissing\b" (:output res)))
                    (str "discover in nested subdir must report missing targets:\n" (:output res)))
                (is (str/includes? (:output res) brick-start-command)
                    (str "discover in nested subdir must print startup guidance:\n" (:output res)))
                (is (not (str/includes? (:output res) (str parent-port)))
                    (str "discover in nested subdir must ignore parent port:\n" (:output res)))))

            (testing "eval inside worktree never connects to a live parent directory nREPL"
              (let [res-root (run-nrepl {} "eval" "--root" (str repo-dir) "-e" "test-origin")
                    res-cwd (run-nrepl {:dir repo-dir} "eval" "-e" "test-origin")]
                (is (pos? (:exit res-root)) (:output res-root))
                (is (boolean (re-find #"(?i)\bmissing\b" (:output res-root))) (:output res-root))
                (is (str/includes? (:output res-root) brick-start-command) (:output res-root))
                (is (not (str/includes? (:output res-root) ":parent-leak")) (:output res-root))
                (is (pos? (:exit res-cwd)) (:output res-cwd))
                (is (boolean (re-find #"(?i)\bmissing\b" (:output res-cwd))) (:output res-cwd))
                (is (str/includes? (:output res-cwd) brick-start-command) (:output res-cwd))
                (is (not (str/includes? (:output res-cwd) ":parent-leak")) (:output res-cwd))))))))))

;; --- Eval Target Resolution Ambiguity And Overrides ---

(deftest eval-target-resolution-ambiguity-and-explicit-overrides
  (with-temp-repo
    (fn [_ repo-dir]
      (with-nrepl-server
        "(def test-target-id :brick) (def eval-counter (atom 0))"
        (fn [brick-port]
          (with-nrepl-server
            "(def test-target-id :app) (def eval-counter (atom 0))"
            (fn [app-port]
              (let [brick-file (fs/path repo-dir ".nrepl-port")
                    app-file (fs/path repo-dir "projects" "app" ".nrepl-port")]

                (testing "explicit --port bypasses file discovery even when zero .nrepl-port files exist"
                  (let [res (run-nrepl {} "eval" "--root" (str repo-dir) "--port" (str app-port) "-e" "test-target-id")]
                    (is (zero? (:exit res)) (:output res))
                    (is (str/includes? (:out res) ":app") (:output res)))
                  (let [res (run-nrepl {} "eval" "--root" (str repo-dir) "--host" "127.0.0.1" "--port" (str brick-port) "-e" "test-target-id")]
                    (is (zero? (:exit res)) (:output res))
                    (is (str/includes? (:out res) ":brick") (:output res))))

                (testing "auto-connects when only brick is live"
                  (write-port-file! brick-file brick-port)
                  (let [res (run-nrepl {} "eval" "--root" (str repo-dir) "-e" "test-target-id")]
                    (is (zero? (:exit res)) (:output res))
                    (is (str/includes? (:out res) ":brick") (:output res))))

                (testing "auto-connects when only app is live"
                  (fs/delete-if-exists brick-file)
                  (write-port-file! app-file app-port)
                  (let [res (run-nrepl {} "eval" "--root" (str repo-dir) "-e" "test-target-id")]
                    (is (zero? (:exit res)) (:output res))
                    (is (str/includes? (:out res) ":app") (:output res))))

                (testing "fails fast non-zero listing both live targets and ports when brick and app are both live"
                  (write-port-file! brick-file brick-port)
                  (let [ambig (run-nrepl {} "eval" "--root" (str repo-dir) "-e" "(do (swap! eval-counter inc) test-target-id)")]
                    (is (pos? (:exit ambig))
                        (str "Ambiguous dual-live eval must exit non-zero:\n" (:output ambig)))
                    (is (str/includes? (:output ambig) (str brick-port)) (:output ambig))
                    (is (str/includes? (:output ambig) (str app-port)) (:output ambig))
                    (is (boolean (re-find #"(?i)\bbrick\b" (:output ambig))) (:output ambig))
                    (is (boolean (re-find #"(?i)\bapp\b" (:output ambig))) (:output ambig))
                    (is (= [0] (raw-nrepl-eval brick-port "@eval-counter"))
                        "Ambiguous eval must not execute on brick server")
                    (is (= [0] (raw-nrepl-eval app-port "@eval-counter"))
                        "Ambiguous eval must not execute on app server"))

                  (let [pick-brick (run-nrepl {} "eval" "--root" (str repo-dir) "--target" "brick" "-e" "test-target-id")
                        pick-app (run-nrepl {} "eval" "--root" (str repo-dir) "--target" "app" "-e" "test-target-id")
                        pick-port (run-nrepl {} "eval" "--root" (str repo-dir) "--port" (str app-port) "-e" "test-target-id")]
                    (is (zero? (:exit pick-brick)) (:output pick-brick))
                    (is (str/includes? (:out pick-brick) ":brick") (:output pick-brick))
                    (is (zero? (:exit pick-app)) (:output pick-app))
                    (is (str/includes? (:out pick-app) ":app") (:output pick-app))
                    (is (zero? (:exit pick-port)) (:output pick-port))
                    (is (str/includes? (:out pick-port) ":app") (:output pick-port))))

                (testing "zero live targets on eval reports missing vs stale with startup commands and preserves stale files"
                  (fs/delete-if-exists brick-file)
                  (fs/delete-if-exists app-file)
                  (let [missing-res (run-nrepl {} "eval" "--root" (str repo-dir) "-e" "(+ 1 2)")]
                    (is (pos? (:exit missing-res)) (:output missing-res))
                    (is (boolean (re-find #"(?i)\bmissing\b" (:output missing-res))) (:output missing-res))
                    (is (str/includes? (:output missing-res) brick-start-command) (:output missing-res))
                    (is (str/includes? (:output missing-res) app-start-command) (:output missing-res)))

                  (let [dead-port (unused-loopback-port)
                        expected-content (write-port-file! brick-file dead-port)
                        stale-res (run-nrepl {} "eval" "--root" (str repo-dir) "-e" "(+ 1 2)")]
                    (is (pos? (:exit stale-res)) (:output stale-res))
                    (is (boolean (re-find #"(?i)\bstale\b" (:output stale-res))) (:output stale-res))
                    (is (str/includes? (:output stale-res) (str dead-port)) (:output stale-res))
                    (is (str/includes? (:output stale-res) brick-start-command) (:output stale-res))
                    (is (fs/exists? brick-file)
                        "eval must never delete a stale .nrepl-port file")
                    (is (= expected-content (slurp (str brick-file)))
                        "eval must never mutate a stale .nrepl-port file")))))))))))

;; --- Eval Input Modes And Stateless Session Hygiene ---

(deftest eval-input-modes-and-stateless-session-hygiene
  (with-temp-repo
    (fn [_ repo-dir]
      (with-nrepl-server
        (fn [port]
          (write-port-file! (fs/path repo-dir ".nrepl-port") port)

          (testing "evaluates inline positional code, -e flag, and multi-line --stdin heredoc forms"
            (let [pos-res (run-nrepl {} "eval" "--root" (str repo-dir) "(+ 20 22)")
                  flag-res (run-nrepl {} "eval" "--root" (str repo-dir) "-e" "(* 6 7)")
                  heredoc (str "(let [greeting \"hello \\\"grain\\\" (world)\"\n"
                               "      nums [1 2 3 4]]\n"
                               "  {:greeting greeting\n"
                               "   :sum (reduce + nums)})\n")
                  stdin-res (run-nrepl {:in heredoc} "eval" "--root" (str repo-dir) "--stdin")]
              (is (zero? (:exit pos-res)) (:output pos-res))
              (is (str/includes? (:out pos-res) "42") (:output pos-res))
              (is (zero? (:exit flag-res)) (:output flag-res))
              (is (str/includes? (:out flag-res) "42") (:output flag-res))
              (is (zero? (:exit stdin-res)) (:output stdin-res))
              (is (str/includes? (:out stdin-res) ":sum 10") (:output stdin-res))
              (is (str/includes? (:out stdin-res) "hello \\\"grain\\\" (world)") (:output stdin-res))))

          (testing "uses a fresh stateless session per call while allowing explicit live JVM def captures"
            (let [first-res (run-nrepl {} "eval" "--root" (str repo-dir) "-e" ":stateless-sentinel")
                  second-res (run-nrepl {} "eval" "--root" (str repo-dir) "-e" "*1")]
              (is (zero? (:exit first-res)) (:output first-res))
              (is (str/includes? (:out first-res) ":stateless-sentinel") (:output first-res))
              (is (zero? (:exit second-res)) (:output second-res))
              (is (not (str/includes? (:out second-res) ":stateless-sentinel"))
                  (str "Fresh stateless sessions must not carry *1 across invocations:\n" (:output second-res))))

            (let [def-res (run-nrepl {} "eval" "--root" (str repo-dir) "-e" "(do (def grain-capture-test* {:ok 123}) :captured)")
                  read-res (run-nrepl {} "eval" "--root" (str repo-dir) "-e" "grain-capture-test*")]
              (is (zero? (:exit def-res)) (:output def-res))
              (is (zero? (:exit read-res)) (:output read-res))
              (is (str/includes? (:out read-res) "{:ok 123}") (:output read-res))))

          (testing "never mutates JVM global *print-length* or *print-level* via set! or alter-var-root"
            (is (= [[nil nil]] (raw-nrepl-eval port "[*print-length* *print-level*]")))
            (let [res (run-nrepl {} "eval" "--root" (str repo-dir) "--print-length" "5" "--print-level" "3" "-e" "(vec (range 10))")]
              (is (zero? (:exit res)) (:output res)))
            (is (= [[nil nil]] (raw-nrepl-eval port "[*print-length* *print-level*]"))
                "Helper must use thread-local binding rather than mutating JVM globals")))))))

;; --- Bounded Printing And Output Cap Overrides ---

(deftest eval-bounded-printing-and-output-cap-overrides
  (with-temp-repo
    (fn [_ repo-dir]
      (with-nrepl-server
        (fn [port]
          (write-port-file! (fs/path repo-dir ".nrepl-port") port)

          (testing "enforces default *print-length* 100 and honors --print-length overrides"
            (let [default-res (run-nrepl {} "eval" "--root" (str repo-dir) "-e" "(vec (range 250))")
                  small-res (run-nrepl {} "eval" "--root" (str repo-dir) "--print-length" "5" "-e" "(vec (range 20))")
                  large-res (run-nrepl {} "eval" "--root" (str repo-dir) "--print-length" "250" "-e" "(vec (range 220))")]
              (is (zero? (:exit default-res)) (:output default-res))
              (is (str/includes? (:out default-res) "...") (:output default-res))
              (is (not (str/includes? (:out default-res) "249"))
                  (str "Default *print-length* 100 must truncate (vec (range 250)):\n" (:out default-res)))
              (is (zero? (:exit small-res)) (:output small-res))
              (is (str/includes? (:out small-res) "...") (:output small-res))
              (is (not (str/includes? (:out small-res) "19")) (:out small-res))
              (is (zero? (:exit large-res)) (:output large-res))
              (is (str/includes? (:out large-res) "219") (:out large-res))))

          (testing "enforces default *print-level* 20 and honors --print-level overrides"
            (let [nested-10 "(reduce (fn [acc _] [acc]) :depth-ten (range 10))"
                  nested-25 "(reduce (fn [acc _] [acc]) :too-deep (range 25))"
                  default-ok (run-nrepl {} "eval" "--root" (str repo-dir) "-e" nested-10)
                  default-cap (run-nrepl {} "eval" "--root" (str repo-dir) "-e" nested-25)
                  shallow-cap (run-nrepl {} "eval" "--root" (str repo-dir) "--print-level" "2" "-e" nested-10)]
              (is (zero? (:exit default-ok)) (:output default-ok))
              (is (str/includes? (:out default-ok) ":depth-ten") (:out default-ok))
              (is (zero? (:exit default-cap)) (:output default-cap))
              (is (str/includes? (:out default-cap) "#") (:out default-cap))
              (is (not (str/includes? (:out default-cap) ":too-deep")) (:out default-cap))
              (is (zero? (:exit shallow-cap)) (:output shallow-cap))
              (is (str/includes? (:out shallow-cap) "#") (:out shallow-cap))
              (is (not (str/includes? (:out shallow-cap) ":depth-ten")) (:out shallow-cap))))

          (testing "enforces default --max-output-chars 16000 and honors opt-in overrides"
            (let [huge-res (run-nrepl {} "eval" "--root" (str repo-dir) "-e" "(apply str (repeat 25000 \"a\"))")
                  capped-res (run-nrepl {} "eval" "--root" (str repo-dir) "--max-output-chars" "200" "-e" "(apply str (repeat 1000 \"x\"))")]
              (is (zero? (:exit huge-res)) (:output huge-res))
              (is (< (count (:out huge-res)) 17000)
                  (str "Default --max-output-chars 16000 must bound huge output, got length " (count (:out huge-res))))
              (is (zero? (:exit capped-res)) (:output capped-res))
              (is (< (count (:out capped-res)) 400)
                  (str "--max-output-chars 200 must cap output well below 1000 chars, got length " (count (:out capped-res)))))))))))

;; --- Eval Timeout Enforcement ---

(deftest eval-timeout-handling-and-override
  (with-temp-repo
    (fn [_ repo-dir]
      (with-nrepl-server
        (fn [port]
          (write-port-file! (fs/path repo-dir ".nrepl-port") port)

          (testing "times out slow evaluation cleanly with non-zero exit and stderr diagnostic"
            (let [res (run-nrepl {} "eval" "--root" (str repo-dir) "--timeout-ms" "200" "-e" "(do (Thread/sleep 2500) :slept-too-long)")]
              (is (pos? (:exit res))
                  (str "Timed-out eval must exit non-zero:\n" (:output res)))
              (is (< (:elapsed-ms res) 2000)
                  (str "Timed-out eval must return promptly before sleep completes, took " (:elapsed-ms res) "ms"))
              (is (boolean (re-find #"(?i)time.?out" (:err res)))
                  (str "Timed-out eval must emit timeout diagnostics to stderr:\n" (:err res)))
              (is (not (str/includes? (:output res) ":slept-too-long")) (:output res))))

          (testing "succeeds when opt-in --timeout-ms permits completion"
            (let [res (run-nrepl {} "eval" "--root" (str repo-dir) "--timeout-ms" "2000" "-e" "(do (Thread/sleep 150) :finished-in-time)")]
              (is (zero? (:exit res)) (:output res))
              (is (str/includes? (:out res) ":finished-in-time") (:output res)))))))))

;; --- Structured Exception And Syntax Error Diagnostics ---

(deftest eval-structured-exception-and-syntax-error-diagnostics
  (with-temp-repo
    (fn [_ repo-dir]
      (with-nrepl-server
        (fn [port]
          (write-port-file! (fs/path repo-dir ".nrepl-port") port)

          (testing "runtime exception exits non-zero and prints structured class, message, ex-data, root cause, and trimmed trace to stderr without mutating JVM globals"
            (let [publics-before (first (raw-nrepl-eval port "(set (keys (ns-publics 'user)))"))
                  code "(throw (ex-info \"outer-boom\" {:code :invalid-input :detail 42} (IllegalArgumentException. \"inner-root-cause\")))"
                  res (run-nrepl {} "eval" "--root" (str repo-dir) "-e" code)
                  err (:err res)
                  publics-after (first (raw-nrepl-eval port "(set (keys (ns-publics 'user)))"))]
              (is (pos? (:exit res))
                  (str "Runtime exception must exit non-zero:\n" (:output res)))
              (is (str/includes? err "ExceptionInfo")
                  (str "Stderr must include exception class:\n" err))
              (is (str/includes? err "outer-boom")
                  (str "Stderr must include exception message:\n" err))
              (is (and (str/includes? err ":code")
                       (str/includes? err ":invalid-input")
                       (str/includes? err ":detail")
                       (str/includes? err "42"))
                  (str "Stderr must include ex-data:\n" err))
              (is (and (str/includes? err "IllegalArgumentException")
                       (str/includes? err "inner-root-cause"))
                  (str "Stderr must include root cause class and message:\n" err))
              (is (boolean (re-find #"(?i)(?:trace|stack|at\s+)" err))
                  (str "Stderr must include stack trace diagnostics:\n" err))
              (is (< (count (str/split-lines err)) 50)
                  (str "Stderr stack trace must be trimmed rather than dumping unbounded frames (" (count (str/split-lines err)) " lines):\n" err))
              (is (= publics-before publics-after)
                  "Exception handling must never intern last-error globals in user namespace")
              (is (= [nil] (raw-nrepl-eval port "*e"))
                  "Exception handling must not leak *e into fresh sessions")
              (is (= [[nil nil]] (raw-nrepl-eval port "[*print-length* *print-level*]"))
                  "Exception handling must restore/preserve JVM *print-length* and *print-level*")))

          (testing "syntax or reader errors exit non-zero and emit diagnostics to stderr"
            (let [res (run-nrepl {} "eval" "--root" (str repo-dir) "-e" "(+ 1")]
              (is (pos? (:exit res))
                  (str "Syntax error must exit non-zero:\n" (:output res)))
              (is (not (str/blank? (:err res)))
                  "Syntax error must emit diagnostics to stderr")
              (is (boolean (re-find #"(?i)(?:eof|read|syntax|unmatched)" (:err res)))
                  (str "Syntax error stderr must identify read/syntax error:\n" (:err res))))))))))

;; --- Entrypoint ---

(defn -main [& _args]
  (let [{:keys [fail error]} (t/run-tests 'nrepl-test)]
    (if (zero? (+ fail error)) 0 1)))

(when (= *file* (System/getProperty "babashka.file"))
  (System/exit (apply -main *command-line-args*)))
