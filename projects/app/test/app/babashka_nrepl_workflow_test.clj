(ns app.babashka-nrepl-workflow-test
  "Tests verifying Issue #3 deliverables: Babashka nREPL discovery and safe
   stateless evaluation helper (scripts/nrepl.bb), its deterministic Babashka
   unit/integration suite (scripts/tests/nrepl_test.bb), planned documentation
   and skill updates, explicit non-goals, and compatibility with Issue #1
   repl_debug_skills_test."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;; --- Helpers ---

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

(defn- repo-file [relative-path]
  (io/file (repo-root) relative-path))

(defn- read-if-exists [file]
  (when (.exists file)
    (slurp file)))

(defn- run-in-repo [& args]
  (apply sh/sh (concat args [:dir (repo-root)])))

(defn- extract-yaml-frontmatter [markdown]
  (when-let [[_ frontmatter body] (re-matches #"(?s)\A---\r?\n(.*?)\r?\n---\r?\n?(.*)\z" markdown)]
    {:frontmatter frontmatter
     :body body}))

(defn- frontmatter-value [frontmatter field]
  (let [lines (str/split-lines frontmatter)
        prefix (re-pattern (str "^" field ":\\s*(.*)$"))]
    (loop [remaining lines]
      (when-let [line (first remaining)]
        (if-let [[_ raw] (re-matches prefix line)]
          (let [trimmed (str/trim raw)]
            (if (or (str/blank? trimmed)
                    (contains? #{">" ">-" ">+" "|" "|-" "|+"} trimmed))
              (->> (rest remaining)
                   (take-while #(or (str/blank? %) (re-find #"^\s+\S" %)))
                   (map str/trim)
                   (remove str/blank?)
                   (str/join " "))
              (-> trimmed
                  (str/replace #"^[\"']" "")
                  (str/replace #"[\"']$" "")
                  str/trim)))
          (recur (rest remaining)))))))

(defn- extract-h2-section [markdown heading-pattern]
  (let [lines (str/split-lines markdown)]
    (loop [remaining lines
           current []
           sections []]
      (if-let [line (first remaining)]
        (if (re-matches #"^##\s+.*" line)
          (recur (rest remaining)
                 [line]
                 (if (seq current)
                   (conj sections (str/join "\n" current))
                   sections))
          (recur (rest remaining)
                 (conj current line)
                 sections))
        (let [all-sections (cond-> sections
                             (seq current) (conj (str/join "\n" current)))]
          (first (filter #(re-find heading-pattern (or (first (str/split-lines %)) ""))
                         all-sections)))))))

;; --- Babashka Helper And Integration Suite ---

(deftest babashka-nrepl-helper-and-unit-suite-pass
  (let [script-file (repo-file "scripts/nrepl.bb")
        test-file (repo-file "scripts/tests/nrepl_test.bb")]
    (testing "scripts/nrepl.bb exists with built-in bb namespaces and zero external dependencies"
      (is (.exists script-file)
          "scripts/nrepl.bb must exist")
      (when-let [content (read-if-exists script-file)]
        (is (.canExecute script-file)
            "scripts/nrepl.bb must be executable")
        (is (= "#!/usr/bin/env bb" (first (str/split-lines content)))
            "scripts/nrepl.bb must begin with #!/usr/bin/env bb")
        (is (str/includes? content "nrepl.core")
            "scripts/nrepl.bb must use built-in nrepl.core")
        (is (str/includes? content "babashka.cli")
            "scripts/nrepl.bb must use built-in babashka.cli")
        (is (str/includes? content "babashka.fs")
            "scripts/nrepl.bb must use built-in babashka.fs")
        (is (not (str/includes? content "babashka.deps/add-deps"))
            "scripts/nrepl.bb must not declare external dependencies")))

    (testing "scripts/tests/nrepl_test.bb passes under bb"
      (is (.exists test-file)
          "scripts/tests/nrepl_test.bb must exist")
      (let [{:keys [exit out err]} (run-in-repo "bb" "scripts/tests/nrepl_test.bb")]
        (is (zero? exit)
            (str "bb scripts/tests/nrepl_test.bb must pass:\nSTDOUT:\n" out "\nSTDERR:\n" err))))))

;; --- Skill Documentation Contracts ---

(deftest clj-nrepl-skill-documents-babashka-first-workflow
  (let [skill-file (repo-file ".agents/skills/clj-nrepl/SKILL.md")
        content (read-if-exists skill-file)]
    (is (.exists skill-file)
        ".agents/skills/clj-nrepl/SKILL.md must exist")
    (when content
      (let [{:keys [frontmatter body]} (extract-yaml-frontmatter content)]
        (testing "frontmatter remains valid for clj-nrepl"
          (is (some? frontmatter))
          (when frontmatter
            (is (= "clj-nrepl" (frontmatter-value frontmatter "name")))
            (is (not (str/blank? (frontmatter-value frontmatter "description"))))))

        (when body
          (testing "makes bb scripts/nrepl.bb the primary agent/CLI nREPL discovery and evaluation path"
            (is (str/includes? body "bb scripts/nrepl.bb")
                "clj-nrepl must document bb scripts/nrepl.bb as the primary helper")
            (is (and (boolean (re-find #"scripts/nrepl\.bb\s+discover" body))
                     (boolean (re-find #"scripts/nrepl\.bb\s+eval" body)))
                "clj-nrepl must cover both discover and eval subcommands"))

          (testing "documents plain bb repl --connect for human one-liners with 1.13.232 version note"
            (is (str/includes? body "bb repl --connect")
                "clj-nrepl must document plain bb repl --connect for quick human one-liners")
            (is (str/includes? body "1.13.232")
                "clj-nrepl must note the bb >= 1.13.232 requirement for bb repl --connect"))

          (testing "keeps connected nREPL MCP optional and explains why REPL lifecycle stays outside MCP"
            (is (boolean (re-find #"(?is)optional.{0,80}\bmcp\b|\bmcp\b.{0,80}optional" body))
                "clj-nrepl must position a connected nREPL MCP server as optional")
            (is (boolean (re-find #"(?is)(?:lifecycle.{0,120}\bmcp\b|\bmcp\b.{0,120}lifecycle|outside\s+(?:any\s+)?mcp)" body))
                "clj-nrepl must explain the rationale for keeping REPL lifecycle outside MCP"))

          (testing "bounds .nrepl-port discovery strictly to the current repository/worktree root"
            (is (not (re-find #"(?i)nearest\s+parent\s+director" body))
                "clj-nrepl must remove parent-directory .nrepl-port walking")
            (is (and (boolean (re-find #"(?i)worktree" body))
                     (str/includes? body "projects/app/.nrepl-port"))
                "clj-nrepl must document worktree-bounded discovery of .nrepl-port and projects/app/.nrepl-port"))

          (testing "clarifies stateless bb sessions vs persistent *1/*e sessions and temporary live def captures"
            (is (boolean (re-find #"(?i)stateless" body))
                "clj-nrepl must explain stateless bb evaluation sessions")
            (is (and (boolean (re-find #"(?i)persistent" body))
                     (str/includes? body "*1")
                     (str/includes? body "*e"))
                "clj-nrepl must clarify that *1/*e persist only in persistent sessions")
            (is (boolean (re-find #"(?i)ex-data" body))
                "clj-nrepl must note immediate structured ex-data/cause output in stateless bb eval")
            (is (boolean (re-find #"\(def\s+\S+\*" body))
                "clj-nrepl must note that temporary live JVM def captures still work"))

          (testing "documents automatic projects/app/.nrepl-port start/stop discovery and --target disambiguation with the #4 caveat removed"
            (let [discovery-section (extract-h2-section body #"(?i)^##\s+2\.\s+JVM Clojure nREPL Discovery")]
              (is (not (re-find #"#4\b" body))
                  "clj-nrepl must remove the temporary #4 caveat once full-app .nrepl-port parity ships")
              (is (not (re-find #"(?i)temporary\s+full-app\s+caveat|does\s+not\s+yet\s+write" body))
                  "clj-nrepl must remove the temporary manual-port caveat for full-app nREPL")
              (is (not (re-find #"--port\s+7888" body))
                  "clj-nrepl must not require a manual --port 7888 workaround for full-app nREPL")
              (is (some? discovery-section)
                  "clj-nrepl must retain Section 2 covering JVM Clojure nREPL discovery and startup modes")
              (when discovery-section
                (is (str/includes? discovery-section "projects/app/.nrepl-port")
                    "clj-nrepl Section 2 must reference projects/app/.nrepl-port")
                (is (boolean (re-find #"(?is)(?:write|creat|expos).{0,220}projects/app/\.nrepl-port|projects/app/\.nrepl-port.{0,220}(?:start|write|creat)" discovery-section))
                    "clj-nrepl Section 2 must document automatic projects/app/.nrepl-port creation on start")
                (is (boolean (re-find #"(?is)(?:clean|remov|delet).{0,180}projects/app/\.nrepl-port|projects/app/\.nrepl-port.{0,220}(?:clean|remov|stop|shutdown)" discovery-section))
                    "clj-nrepl Section 2 must document automatic projects/app/.nrepl-port cleanup on stop")
                (is (and (str/includes? discovery-section "--target brick")
                         (str/includes? discovery-section "--target app"))
                    "clj-nrepl Section 2 must document explicit --target brick and --target app disambiguation when both REPLs are live")))))))))

(deftest clj-debug-skill-aligns-phase-1-and-phase-4-with-babashka-workflow
  (let [skill-file (repo-file ".agents/skills/clj-debug/SKILL.md")
        content (read-if-exists skill-file)]
    (is (.exists skill-file)
        ".agents/skills/clj-debug/SKILL.md must exist")
    (when content
      (let [phase-1 (extract-h2-section content #"(?i)^##\s+Phase 1:")
            phase-4 (extract-h2-section content #"(?i)^##\s+Phase 4:")]
        (is (some? phase-1) "clj-debug SKILL.md must contain a Phase 1 section")
        (is (some? phase-4) "clj-debug SKILL.md must contain a Phase 4 section")
        (when phase-1
          (testing "Phase 1 aligns live JVM REPL feedback loop with bb scripts/nrepl.bb"
            (is (str/includes? phase-1 "scripts/nrepl.bb")
                "clj-debug Phase 1 must reference scripts/nrepl.bb for bb-first REPL discovery/eval")
            (is (boolean (re-find #"(?i)stateless" phase-1))
                "clj-debug Phase 1 must note stateless bb evaluation")))
        (when phase-4
          (testing "Phase 4 aligns REPL inspection with immediate structured error output and persistent-session *e"
            (is (or (str/includes? phase-4 "scripts/nrepl.bb")
                    (boolean (re-find #"(?i)\bbb\b|babashka|stateless" phase-4)))
                "clj-debug Phase 4 must reference the bb stateless eval workflow")
            (is (and (boolean (re-find #"(?i)persistent" phase-4))
                     (str/includes? phase-4 "*e"))
                "clj-debug Phase 4 must clarify that *e applies to persistent sessions")
            (is (boolean (re-find #"(?i)structured" phase-4))
                "clj-debug Phase 4 must mention immediate structured exception output")))))))

;; --- Planned Documentation Updates ---

(deftest planned-docs-document-babashka-nrepl-workflow
  (testing "AGENTS.md updates REPL guidance to the bb-first scripts/nrepl.bb workflow"
    (let [agents-file (repo-file "AGENTS.md")
          content (read-if-exists agents-file)
          repl-bullet (when content
                        (first (filter #(str/includes? % "clj-nrepl")
                                       (str/split-lines content))))]
      (is (.exists agents-file) "AGENTS.md must exist")
      (is (some? repl-bullet) "AGENTS.md must have a REPL guidance bullet referencing clj-nrepl")
      (when repl-bullet
        (is (str/includes? repl-bullet "scripts/nrepl.bb")
            "AGENTS.md REPL bullet must reference scripts/nrepl.bb")
        (is (boolean (re-find #"(?i)babashka|\bbb\b" repl-bullet))
            "AGENTS.md REPL bullet must describe the Babashka .nrepl-port workflow")
        (is (boolean (re-find #"(?i)stateless" repl-bullet))
            "AGENTS.md REPL bullet must describe stateless Babashka evaluation")
        (is (boolean (re-find #"(?is)optional.{0,60}\bmcp\b|\bmcp\b.{0,60}optional" repl-bullet))
            "AGENTS.md REPL bullet must keep connected nREPL MCP as an optional accelerator alongside cold fallbacks"))))

  (testing "docs/local-development.md lists Babashka prerequisite and documents automatic projects/app/.nrepl-port start/stop discovery and --target disambiguation"
    (let [doc-file (repo-file "docs/local-development.md")
          content (read-if-exists doc-file)]
      (is (.exists doc-file) "docs/local-development.md must exist")
      (when content
        (let [intro (first (str/split content #"\r?\n##\s+"))
              nrepl-section (extract-h2-section content #"(?i)^##\s+Interactive JVM nREPL workflow\b")]
          (is (boolean (re-find #"(?i)babashka" (or intro "")))
              "docs/local-development.md prerequisites intro must list Babashka")
          (is (str/includes? content "scripts/nrepl.bb")
              "docs/local-development.md must document bb scripts/nrepl.bb discovery and evaluation")
          (is (str/includes? content "bb repl --connect")
              "docs/local-development.md must document plain bb repl --connect alongside the helper")
          (is (not (re-find #"#4\b" content))
              "docs/local-development.md must remove the temporary #4 caveat once full-app .nrepl-port parity ships")
          (is (not (re-find #"--port\s+7888" content))
              "docs/local-development.md must remove the temporary manual --port 7888 workaround")
          (is (some? nrepl-section)
              "docs/local-development.md must contain the Interactive JVM nREPL workflow section")
          (when nrepl-section
            (is (str/includes? nrepl-section "projects/app/.nrepl-port")
                "docs/local-development.md nREPL section must document projects/app/.nrepl-port")
            (is (boolean (re-find #"(?is)(?:write|creat|expos).{0,220}projects/app/\.nrepl-port|projects/app/\.nrepl-port.{0,220}(?:start|write|creat)" nrepl-section))
                "docs/local-development.md must document automatic projects/app/.nrepl-port creation on start")
            (is (boolean (re-find #"(?is)(?:clean|remov|delet).{0,180}projects/app/\.nrepl-port|projects/app/\.nrepl-port.{0,220}(?:clean|remov|stop|shutdown)" nrepl-section))
                "docs/local-development.md must document automatic projects/app/.nrepl-port cleanup on stop")
            (is (and (str/includes? nrepl-section "--target")
                     (boolean (re-find #"(?i)--target\s+(?:app|brick)" nrepl-section)))
                "docs/local-development.md must document explicit --target disambiguation when both brick and app REPLs are live"))))))

  (testing "README.md mentions Babashka .nrepl-port discovery and safe stateless evaluation under What this fork adds"
    (let [readme-file (repo-file "README.md")
          content (read-if-exists readme-file)
          section (when content (extract-h2-section content #"(?i)^##\s+What this fork adds\b"))]
      (is (.exists readme-file) "README.md must exist")
      (is (some? section) "README.md must have a '## What this fork adds' section")
      (when section
        (is (boolean (re-find #"(?i)babashka" section))
            "README.md 'What this fork adds' must mention Babashka")
        (is (and (str/includes? section ".nrepl-port")
                 (boolean (re-find #"(?i)stateless" section)))
            "README.md 'What this fork adds' must mention .nrepl-port discovery and safe stateless evaluation")))))

;; --- Explicit Non Goals Compatibility And Policy Guardrails ---

(deftest issue-3-scope-non-goals-and-policy-guardrails
  (testing "no root bb.edn is introduced"
    (is (not (.exists (repo-file "bb.edn")))
        "Root bb.edn is an explicit non-goal and must not exist"))

  (testing "no unapproved bases/ changes and scripts/nrepl.bb stays outside bases/"
    (let [{:keys [exit out err]} (run-in-repo "bb" "scripts/lint_base_changes.bb" "check")]
      (is (zero? exit)
          (str "lint_base_changes.bb check must pass:\n" out err)))
    (when-let [script-src (read-if-exists (repo-file "scripts/nrepl.bb"))]
      (is (not (str/includes? script-src "bases/"))
          "scripts/nrepl.bb must not couple to bases/")))

  (testing "existing repl_debug_skills_test remains present for compatibility"
    (is (.exists (repo-file "projects/app/test/app/repl_debug_skills_test.clj"))
        "projects/app/test/app/repl_debug_skills_test.clj must remain present and compatible"))

  (testing "repository policy lints pass on new tooling and workspace"
    (doseq [[label args]
            [["lint_allium_files.bb" ["bb" "scripts/lint_allium_files.bb"]]
             ["lint_languages.bb" ["bb" "scripts/lint_languages.bb"]]
             ["lint_code_comments.bb" ["bb" "scripts/lint_code_comments.bb"
                                       "scripts/nrepl.bb"
                                       "scripts/tests/nrepl_test.bb"
                                       "projects/app/test/app/babashka_nrepl_workflow_test.clj"]]
             ["lint_no_declare.bb" ["bb" "scripts/lint_no_declare.bb"
                                    "scripts/nrepl.bb"
                                    "scripts/tests/nrepl_test.bb"
                                    "projects/app/test/app/babashka_nrepl_workflow_test.clj"]]]]
      (let [{:keys [exit out err]} (apply run-in-repo args)]
        (is (zero? exit)
            (str label " must pass:\n" out err))))))
