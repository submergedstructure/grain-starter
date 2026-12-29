#!/usr/bin/env bb

(ns nrepl
  "Worktree-bounded JVM nREPL discovery and safe stateless evaluation CLI.
   Uses Babashka built-ins (nrepl.core, babashka.cli, babashka.fs) with zero
   external dependencies. Never auto-starts a JVM and never deletes or mutates
   stale .nrepl-port files.

   Usage:
     bb scripts/nrepl.bb discover [--root <dir>] [--target brick|app] [--edn]
     bb scripts/nrepl.bb eval [--root <dir>] [--target brick|app]
                              [--host 127.0.0.1] [--port <n>]
                              [--timeout-ms 10000] [--print-length 100]
                              [--print-level 20] [--max-output-chars 16000]
                              [--stdin | -e <code> | <code>]"
  (:require [babashka.cli :as cli]
            [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [nrepl.core :as nrepl])
  (:import [java.net InetSocketAddress Socket]
           [java.util UUID]))

;; --- Constants ---

(def ^:private default-host "127.0.0.1")
(def ^:private default-timeout-ms 10000)
(def ^:private default-print-length 100)
(def ^:private default-print-level 20)
(def ^:private default-max-output-chars 16000)
(def ^:private default-probe-timeout-ms 250)
(def ^:private default-max-trace-frames 15)
(def ^:private max-ex-data-chars 2000)

(def ^:private brick-start-command
  "clojure -M:dev:test:nrepl")

(def ^:private app-start-command
  "(cd projects/app && NREPL_PORT=7888 clojure -M:run)")

(def ^:private valid-targets
  #{"brick" "app"})

;; --- Worktree Root And Target Discovery ---

(defn- repo-root-marker?
  "Return true when dir marks a repository or worktree boundary."
  [dir]
  (or (and (fs/exists? (fs/path dir "workspace.edn"))
           (fs/exists? (fs/path dir "deps.edn")))
      (fs/exists? (fs/path dir ".git"))))

(defn- resolve-repo-root
  "Resolve the current repository/worktree root without scanning parent
   directories above the worktree boundary."
  [explicit-root]
  (if explicit-root
    (fs/canonicalize explicit-root)
    (let [start-dir (fs/canonicalize (fs/cwd))]
      (loop [dir start-dir]
        (cond
          (nil? dir) start-dir
          (repo-root-marker? dir) dir
          :else (recur (fs/parent dir)))))))

(defn- target-specs
  "Return the fixed worktree-scoped JVM nREPL target definitions."
  [repo-root]
  [{:target :brick
    :name "brick"
    :relative-path ".nrepl-port"
    :path (str (fs/path repo-root ".nrepl-port"))
    :start-command brick-start-command}
   {:target :app
    :name "app"
    :relative-path "projects/app/.nrepl-port"
    :path (str (fs/path repo-root "projects" "app" ".nrepl-port"))
    :start-command app-start-command}])

(defn- read-port-number
  "Read and validate a TCP port number from a .nrepl-port file without mutating it."
  [path]
  (try
    (let [raw (str/trim (slurp path))
          port (parse-long raw)]
      (when (and port (<= 1 port 65535))
        port))
    (catch Exception _
      nil)))

(defn- tcp-listening?
  "Perform a read-only TCP connect probe against host:port."
  [host port timeout-ms]
  (try
    (with-open [sock (Socket.)]
      (.connect sock (InetSocketAddress. ^String host (int port)) (int timeout-ms))
      true)
    (catch Exception _
      false)))

(defn- probe-target
  "Inspect a single .nrepl-port target strictly read-only, distinguishing live,
   stale, and missing states."
  [{:keys [path] :as spec}]
  (if-not (fs/exists? path)
    (assoc spec :status :missing :host default-host :port nil)
    (let [port (read-port-number path)]
      (if (and port (tcp-listening? default-host port default-probe-timeout-ms))
        (assoc spec :status :live :host default-host :port port)
        (assoc spec :status :stale :host default-host :port port)))))

(defn- discover-targets
  "Probe worktree-local nREPL targets, optionally filtered to a single target."
  [repo-root target-filter]
  (let [specs (cond->> (target-specs repo-root)
                target-filter (filter #(= target-filter (:name %))))]
    (mapv probe-target specs)))

;; --- Output Formatting And Diagnostics ---

(defn- truncate-text
  "Bound text output to max-chars with an explicit truncation notice."
  [text max-chars]
  (if (and (string? text) (> (count text) max-chars))
    (str (subs text 0 max-chars)
         "\n... [output truncated at " max-chars " chars; pass --max-output-chars to adjust]")
    text))

(defn- format-target-line
  "Format a single target discovery status line."
  [{:keys [name status host port relative-path start-command]}]
  (case status
    :live
    (format "%-6s %-7s %s:%d (%s)" name "live" host port relative-path)

    :stale
    (format "%-6s %-7s %s (%s) - stale port file left untouched; start with: %s"
            name "stale" (if port (str host ":" port) "invalid-port") relative-path start-command)

    :missing
    (format "%-6s %-7s (%s) - start with: %s" name "missing" relative-path start-command)))

(defn- format-discovery-report
  "Render human-readable discovery output including startup guidance when no
   live target is listening."
  [repo-root probed]
  (let [live (filter #(= :live (:status %)) probed)
        lines (into [(str "Worktree root: " repo-root)]
                    (map format-target-line probed))]
    (if (seq live)
      (str/join "\n" lines)
      (str/join "\n"
                (concat lines
                        [""
                         "No live JVM nREPL target found in this worktree (read-only check; stale files left untouched)."
                         "Start a JVM nREPL explicitly before evaluating:"]
                        (map (fn [{:keys [name start-command]}]
                               (str "  " name ": " start-command))
                             probed))))))

(defn- format-ambiguous-targets
  "Render fail-fast diagnostics when both brick and app targets are live."
  [repo-root live-targets]
  (str/join "\n"
            (concat [(str "Ambiguous nREPL target in worktree " repo-root ": multiple live JVM nREPL servers detected.")
                     "Refusing to evaluate automatically. Live targets:"]
                    (map (fn [{:keys [name host port relative-path]}]
                           (format "  - %s: %s:%d (%s)" name host port relative-path))
                         live-targets)
                    ["Specify --target brick, --target app, or --port <port> explicitly."])))

(defn- format-exception-report
  "Format structured remote exception diagnostics cleanly for stderr."
  [{:grain.nrepl/keys [class message ex-data root-class root-message trace]}]
  (let [lines (cond-> [(str "Error: " (or class "Throwable"))]
                (some? message)
                (conj (str "Message: " message))

                (some? ex-data)
                (conj (str "Ex-Data: " (truncate-text ex-data max-ex-data-chars)))

                (or root-class root-message)
                (conj (str "Root Cause: "
                           (or root-class "Throwable")
                           (when (some? root-message)
                             (str ": " root-message))))

                (seq trace)
                (into (cons (str "Stack Trace (top " (count trace) " frames):")
                            (map #(str "  at " %) trace))))]
    (str/join "\n" lines)))

;; --- Safe Stateless Evaluation ---

(defn- build-eval-wrapper
  "Wrap user code so evaluation runs with thread-local *print-length* and
   *print-level* bindings, bounded value serialization, zero JVM global
   mutation, and structured exception capture."
  [code {:keys [print-length print-level max-output-chars max-trace-frames]}]
  (let [remote-cap (+ (long max-output-chars) 64)]
    (str "(let [res* (binding [*print-length* " (long print-length)
         " *print-level* " (long print-level) "] "
         "(try "
         "(let [val* (load-string " (pr-str code) ") "
         "formatted* (pr-str val*) "
         "truncated?* (> (count formatted*) " remote-cap ") "
         "bounded* (if truncated?* (subs formatted* 0 " remote-cap ") formatted*)] "
         "{:grain.nrepl/status :ok "
         ":grain.nrepl/value bounded* "
         ":grain.nrepl/truncated? truncated?*}) "
         "(catch Throwable raw-t* "
         "(let [t* (if (and (= \"clojure.lang.Compiler$CompilerException\" (.getName (class raw-t*))) "
         "(= :execution (:clojure.error/phase (ex-data raw-t*))) "
         "(.getCause raw-t*)) "
         "(.getCause raw-t*) "
         "raw-t*) "
         "root* (loop [e* t*] (if-let [c* (.getCause e*)] (recur c*) e*)) "
         "distinct-root?* (not (identical? root* t*)) "
         "ex-data-str* (when-let [d* (ex-data t*)] "
         "(let [s* (pr-str d*)] "
         "(if (> (count s*) " max-ex-data-chars ") "
         "(str (subs s* 0 " max-ex-data-chars ") \"...\") "
         "s*)))] "
         "{:grain.nrepl/status :error "
         ":grain.nrepl/class (.getName (class t*)) "
         ":grain.nrepl/message (or (ex-message t*) (.getMessage t*)) "
         ":grain.nrepl/ex-data ex-data-str* "
         ":grain.nrepl/root-class (when distinct-root?* (.getName (class root*))) "
         ":grain.nrepl/root-message (when distinct-root?* (or (ex-message root*) (.getMessage root*))) "
         ":grain.nrepl/trace (mapv str (take " (long max-trace-frames) " (.getStackTrace t*)))}))))] "
         "(binding [*print-length* nil *print-level* nil] (pr-str res*)))")))

(defn- collect-nrepl-responses
  "Consume nREPL responses until a done status arrives or timeout-ms elapses."
  [client msg timeout-ms]
  (let [deadline-ms (+ (System/currentTimeMillis) (long timeout-ms))]
    (loop [s (seq (nrepl/message client msg))
           acc []]
      (cond
        (nil? s)
        {:responses acc
         :done? false
         :timed-out? true}

        :else
        (let [resp (first s)
              acc' (conj acc resp)
              statuses (set (:status resp))]
          (cond
            (contains? statuses "done")
            {:responses acc'
             :done? true
             :timed-out? false}

            (>= (System/currentTimeMillis) deadline-ms)
            {:responses acc'
             :done? false
             :timed-out? true}

            :else
            (recur (next s) acc')))))))

(defn- decode-envelope
  "Decode the pr-str encoded result envelope returned by the remote wrapper."
  [raw-value]
  (when (string? raw-value)
    (try
      (let [first-pass (edn/read-string raw-value)]
        (if (string? first-pass)
          (edn/read-string first-pass)
          first-pass))
      (catch Exception _
        nil))))

(defn- send-best-effort!
  "Send a fire-and-forget cleanup/interrupt message without masking the primary
   evaluation outcome."
  [conn msg]
  (try
    (let [quick-client (nrepl/client conn 250)]
      (doall (nrepl/message quick-client msg)))
    (catch Exception _
      nil)))

(defn- evaluate-remote!
  "Evaluate code in a fresh stateless nREPL session against host:port."
  [host port code {:keys [timeout-ms print-length print-level max-output-chars]}]
  (try
    (with-open [conn (nrepl/connect :host host :port port)]
      (let [client (nrepl/client conn (long timeout-ms))
            session (nrepl/new-session client)
            eval-id (str (UUID/randomUUID))
            wrapped (build-eval-wrapper code {:print-length print-length
                                              :print-level print-level
                                              :max-output-chars max-output-chars
                                              :max-trace-frames default-max-trace-frames})
            {:keys [responses done? timed-out?]}
            (collect-nrepl-responses client
                                     {:op "eval"
                                      :session session
                                      :id eval-id
                                      :code wrapped}
                                     timeout-ms)]
        (if (or timed-out? (not done?))
          (do
            (send-best-effort! conn {:op "interrupt"
                                     :session session
                                     :interrupt-id eval-id})
            (binding [*out* *err*]
              (println (str "Error: nREPL evaluation timed out after " timeout-ms
                            " ms against " host ":" port
                            " (pass --timeout-ms to allow longer evaluations).")))
            1)
          (do
            (send-best-effort! conn {:op "close" :session session})
            (let [out-text (apply str (keep :out responses))
                  err-text (apply str (keep :err responses))
                  raw-value (some :value responses)
                  envelope (decode-envelope raw-value)]
              (when (seq err-text)
                (binding [*out* *err*]
                  (print (truncate-text err-text max-output-chars))
                  (flush)))
              (cond
                (= :ok (:grain.nrepl/status envelope))
                (let [combined (str out-text
                                    (when (and (seq out-text)
                                               (not (str/ends-with? out-text "\n")))
                                      "\n")
                                    (:grain.nrepl/value envelope))]
                  (println (truncate-text combined max-output-chars))
                  0)

                (= :error (:grain.nrepl/status envelope))
                (do
                  (when (seq out-text)
                    (print (truncate-text out-text max-output-chars))
                    (flush))
                  (binding [*out* *err*]
                    (println (format-exception-report envelope)))
                  1)

                :else
                (do
                  (binding [*out* *err*]
                    (println (str "Error: nREPL evaluation failed against " host ":" port))
                    (when-let [ex-name (some :ex responses)]
                      (println (str "Exception: " ex-name)))
                    (when-let [root-ex (some :root-ex responses)]
                      (println (str "Root Exception: " root-ex)))
                    (when (and (str/blank? err-text) raw-value)
                      (println (truncate-text raw-value max-output-chars))))
                  1)))))))
    (catch Exception e
      (binding [*out* *err*]
        (println (str "Error: Failed to connect or evaluate against nREPL at " host ":" port))
        (println (str "Message: " (or (ex-message e) (.getMessage e)))))
      1)))

;; --- CLI Option Validation And Commands ---

(def ^:private discover-cli-opts
  {:no-keyword-opts true
   :restrict [:root :target :edn :help]
   :alias {:h :help}
   :coerce {:root :string
            :target :string
            :edn :boolean
            :help :boolean}})

(def ^:private eval-cli-opts
  {:no-keyword-opts true
   :restrict [:root :target :host :port :timeout-ms :print-length :print-level
              :max-output-chars :stdin :eval :help]
   :alias {:e :eval
           :h :help}
   :coerce {:root :string
            :target :string
            :host :string
            :port :long
            :timeout-ms :long
            :print-length :long
            :print-level :long
            :max-output-chars :long
            :stdin :boolean
            :eval :string
            :help :boolean}})

(defn- usage-text
  "Return top-level CLI usage documentation."
  []
  (str/join
   "\n"
   ["Usage:"
    "  bb scripts/nrepl.bb discover [--root <dir>] [--target brick|app] [--edn]"
    "  bb scripts/nrepl.bb eval [--root <dir>] [--target brick|app]"
    "                           [--host 127.0.0.1] [--port <n>]"
    "                           [--timeout-ms 10000] [--print-length 100]"
    "                           [--print-level 20] [--max-output-chars 16000]"
    "                           [--stdin | -e <code> | <code>]"
    ""
    "Worktree targets (never walks parent directories above worktree root):"
    (str "  brick  .nrepl-port               start: " brick-start-command)
    (str "  app    projects/app/.nrepl-port  start: " app-start-command)]))

(defn- validate-target!
  "Ensure --target, when supplied, is either brick or app."
  [target]
  (when (and (some? target) (not (contains? valid-targets target)))
    (throw (ex-info (str "Invalid --target value: " (pr-str target) " (expected brick or app)")
                    {:target target}))))

(defn- validate-int-bound!
  "Ensure numeric CLI option satisfies min-val."
  [flag value min-val]
  (when (or (nil? value) (< (long value) (long min-val)))
    (throw (ex-info (str "Invalid " flag " value: " (pr-str value) " (must be >= " min-val ")")
                    {:flag flag :value value}))))

(defn- run-discover
  "Execute the discover subcommand."
  [raw-args]
  (let [{:keys [opts args]} (cli/parse-args raw-args discover-cli-opts)]
    (cond
      (:help opts)
      (do (println (usage-text)) 0)

      (seq args)
      (throw (ex-info (str "Unexpected positional arguments for discover: " (str/join " " args))
                      {:args args}))

      :else
      (do
        (validate-target! (:target opts))
        (let [repo-root (resolve-repo-root (:root opts))
              probed (discover-targets repo-root (:target opts))
              live (vec (filter #(= :live (:status %)) probed))]
          (if (:edn opts)
            (prn {:root (str repo-root)
                  :targets (mapv #(select-keys % [:target :status :host :port :path :relative-path :start-command]) probed)
                  :live (mapv #(select-keys % [:target :host :port :path]) live)})
            (println (format-discovery-report repo-root probed)))
          (if (seq live) 0 1))))))

(defn- resolve-eval-code
  "Resolve Clojure source string from --stdin, -e/--eval, or positional args."
  [opts positional-args]
  (let [stdin? (boolean (:stdin opts))
        expr (:eval opts)
        has-positional? (boolean (seq positional-args))
        sources-count (+ (if stdin? 1 0)
                         (if (some? expr) 1 0)
                         (if has-positional? 1 0))]
    (when (> sources-count 1)
      (throw (ex-info "Provide only one code source: --stdin, -e <code>, or positional <code>" {})))
    (when (zero? sources-count)
      (throw (ex-info "No Clojure code provided. Pass -e <code>, positional <code>, or --stdin." {})))
    (let [code (cond
                 stdin? (slurp *in*)
                 (some? expr) expr
                 :else (str/join "\n" positional-args))]
      (when (str/blank? code)
        (throw (ex-info "Clojure code input is empty." {})))
      code)))

(defn- resolve-eval-endpoint
  "Resolve target host and port using explicit --port, --target, or unambiguous
   single-live worktree discovery."
  [{:keys [root target host port]}]
  (if (some? port)
    (do
      (validate-int-bound! "--port" port 1)
      (when (> (long port) 65535)
        (throw (ex-info (str "Invalid --port value: " port " (must be <= 65535)") {:port port})))
      {:ok? true
       :host (or host default-host)
       :port (long port)})
    (let [repo-root (resolve-repo-root root)
          probed (discover-targets repo-root target)
          live (vec (filter #(= :live (:status %)) probed))]
      (cond
        (= 1 (count live))
        (let [chosen (first live)]
          {:ok? true
           :host (or host (:host chosen) default-host)
           :port (long (:port chosen))})

        (> (count live) 1)
        {:ok? false
         :error-message (format-ambiguous-targets repo-root live)}

        :else
        {:ok? false
         :error-message (format-discovery-report repo-root probed)}))))

(defn- run-eval
  "Execute the eval subcommand."
  [raw-args]
  (let [{:keys [opts args]} (cli/parse-args raw-args eval-cli-opts)]
    (if (:help opts)
      (do (println (usage-text)) 0)
      (do
        (validate-target! (:target opts))
        (let [timeout-ms (or (:timeout-ms opts) default-timeout-ms)
              print-length (if (contains? opts :print-length) (:print-length opts) default-print-length)
              print-level (if (contains? opts :print-level) (:print-level opts) default-print-level)
              max-output-chars (or (:max-output-chars opts) default-max-output-chars)]
          (validate-int-bound! "--timeout-ms" timeout-ms 1)
          (validate-int-bound! "--print-length" print-length 0)
          (validate-int-bound! "--print-level" print-level 0)
          (validate-int-bound! "--max-output-chars" max-output-chars 1)
          (let [code (resolve-eval-code opts args)
                endpoint (resolve-eval-endpoint opts)]
            (if-not (:ok? endpoint)
              (do
                (binding [*out* *err*]
                  (println (:error-message endpoint)))
                1)
              (evaluate-remote! (:host endpoint)
                                (:port endpoint)
                                code
                                {:timeout-ms timeout-ms
                                 :print-length print-length
                                 :print-level print-level
                                 :max-output-chars max-output-chars}))))))))

(defn -main
  "CLI entrypoint dispatching discover and eval subcommands."
  [& args]
  (try
    (let [[cmd & rest-args] args]
      (case cmd
        "discover" (run-discover rest-args)
        "eval" (run-eval rest-args)
        ("help" "--help" "-h") (do (println (usage-text)) 0)
        nil (do
              (binding [*out* *err*]
                (println "Error: missing subcommand (expected discover or eval).")
                (println (usage-text)))
              1)
        (do
          (binding [*out* *err*]
            (println (str "Error: unknown subcommand " (pr-str cmd) " (expected discover or eval)."))
            (println (usage-text)))
          1)))
    (catch Exception e
      (binding [*out* *err*]
        (println (str "Error: " (or (ex-message e) (.getMessage e)))))
      1)))

(when (= *file* (System/getProperty "babashka.file"))
  (System/exit (apply -main *command-line-args*)))
