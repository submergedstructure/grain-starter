(ns app.repl-debug-skills-test
  "Tests verifying Issue #1 deliverables: Grain-adapted Clojure/CLJS REPL
   (clj-nrepl) and debugging (clj-debug) skills, upstream licensing, workflow
   hooks, planned documentation updates, and scope guardrails."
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

(defn- skill-files [dir]
  (when (.isDirectory dir)
    (->> (file-seq dir)
         (filter #(.isFile %))
         sort)))

;; --- Upstream Licensing And Attribution ---

(deftest jolt-skills-license-and-root-mit-preservation
  (testing ".agents/skills/JOLT-SKILLS-LICENSE preserves upstream EPL-2.0 and MIT notices"
    (let [license-file (repo-file ".agents/skills/JOLT-SKILLS-LICENSE")
          content (read-if-exists license-file)]
      (is (.exists license-file)
          ".agents/skills/JOLT-SKILLS-LICENSE must exist")
      (when content
        (is (boolean (re-find #"(?i)jlt-commons/jolt-skills" content))
            "JOLT-SKILLS-LICENSE must attribute upstream jlt-commons/jolt-skills")
        (is (and (boolean (re-find #"(?i)Eclipse Public License" content))
                 (boolean (re-find #"(?i)(?:2\.0|EPL-2\.0)" content))
                 (boolean (re-find #"(?i)Secondary Licenses" content)))
            "JOLT-SKILLS-LICENSE must include the Eclipse Public License 2.0 text")
        (is (boolean (re-find #"(?i)\bMIT\b" content))
            "JOLT-SKILLS-LICENSE must include MIT third-party attribution notices")
        (is (and (boolean (re-find #"(?i)clojure-agent-starter" content))
                 (boolean (re-find #"(?i)JoinIn" content)))
            "JOLT-SKILLS-LICENSE must attribute clojure-agent-starter / JoinIn AI")
        (is (boolean (re-find #"(?i)humorless/clj-native-agent" content))
            "JOLT-SKILLS-LICENSE must attribute humorless/clj-native-agent")
        (is (boolean (re-find #"(?i)Matt Pocock" content))
            "JOLT-SKILLS-LICENSE must attribute Matt Pocock"))))

  (testing "root LICENSE remains MIT without EPL-2.0 replacement"
    (let [root-license (repo-file "LICENSE")
          content (read-if-exists root-license)]
      (is (.exists root-license) "Root LICENSE must exist")
      (when content
        (is (str/includes? content "MIT License")
            "Root LICENSE must remain MIT License")
        (is (str/includes? content "Copyright (c) 2026 ObneyAI")
            "Root LICENSE must preserve ObneyAI copyright")
        (is (not (re-find #"(?i)Eclipse Public License|EPL-2\.0" content))
            "Root LICENSE must not be altered with EPL-2.0 terms")))))

;; --- clj-nrepl Skill Contract ---

(deftest clj-nrepl-skill-contract
  (let [skill-file (repo-file ".agents/skills/clj-nrepl/SKILL.md")
        content (read-if-exists skill-file)]
    (is (.exists skill-file)
        ".agents/skills/clj-nrepl/SKILL.md must exist")
    (when content
      (let [{:keys [frontmatter body]} (extract-yaml-frontmatter content)]
        (testing "YAML frontmatter declares clj-nrepl name and non-empty description"
          (is (some? frontmatter)
              "clj-nrepl SKILL.md must begin with YAML frontmatter delimited by ---")
          (when frontmatter
            (is (= "clj-nrepl" (frontmatter-value frontmatter "name"))
                "clj-nrepl frontmatter must declare name: clj-nrepl")
            (is (not (str/blank? (frontmatter-value frontmatter "description")))
                "clj-nrepl frontmatter must declare a non-empty description")))

        (when body
          (testing "is workflow-first and MCP-agnostic with CLI/Polylith/shadow-cljs fallbacks"
            (is (boolean (re-find #"(?i)\bmcp\b" body))
                "clj-nrepl must address connected nREPL MCP usage")
            (is (boolean (re-find #"(?i)fallback" body))
                "clj-nrepl must document concrete non-MCP fallbacks")
            (is (and (boolean (re-find #"(?i)polylith" body))
                     (boolean (re-find #"(?i)shadow-cljs" body)))
                "clj-nrepl fallbacks must cover Polylith and shadow-cljs CLI workflows"))

          (testing "covers .nrepl-port discovery for brick-level and full-app loopback nREPL"
            (is (str/includes? body ".nrepl-port")
                "clj-nrepl must document .nrepl-port discovery")
            (is (and (str/includes? body ":nrepl")
                     (boolean (re-find #"(?i)\bbrick" body)))
                "clj-nrepl must cover lightweight brick-level nREPL (:nrepl alias)")
            (is (and (str/includes? body "NREPL_PORT")
                     (str/includes? body "clojure -M:run"))
                "clj-nrepl must cover full-app loopback nREPL via NREPL_PORT and clojure -M:run"))

          (testing "enforces edited-namespace reload and restart on Grain registration or routing changes"
            (is (and (boolean (re-find #"(?i)reload" body))
                     (boolean (re-find #"(?i)namespace" body)))
                "clj-nrepl must document reloading only edited namespaces")
            (is (and (boolean (re-find #"(?i)restart" body))
                     (boolean (re-find #"(?i)(?:registrat|rout)" body)))
                "clj-nrepl must require restarting when Grain registration or routing changes"))

          (testing "follows the official shadow-cljs User's Guide for CLJS watch, REPL, and release"
            (is (str/includes? body "https://shadow-cljs.github.io/docs/UsersGuide.html")
                "clj-nrepl must reference the official shadow-cljs User's Guide URL")
            (is (str/includes? body ".shadow-cljs/nrepl.port")
                "clj-nrepl must document .shadow-cljs/nrepl.port discovery")
            (is (str/includes? body "shadow.cljs.devtools.api/nrepl-select")
                "clj-nrepl must document shadow.cljs.devtools.api/nrepl-select")
            (is (str/includes? body ":cljs/quit")
                "clj-nrepl must document returning from a CLJS REPL with :cljs/quit")
            (is (boolean (re-find #"shadow-cljs\s+cljs-repl" body))
                "clj-nrepl must document shadow-cljs cljs-repl <build-id>")
            (is (boolean (re-find #"shadow-cljs\s+watch" body))
                "clj-nrepl must document shadow-cljs watch")
            (is (and (str/includes? body "auth-sign-in")
                     (str/includes? body "umami-analytics")
                     (str/includes? body "webmcp"))
                "clj-nrepl must name Grain Starter's CLJS builds (auth-sign-in, umami-analytics, webmcp)")
            (is (str/includes? body "npm run cljs:release")
                "clj-nrepl must require npm run cljs:release before final verification"))

          (testing "respects Grain Event Modeling durability without Integrant or defonce mutable app state"
            (is (boolean (re-find #"(?i)(?:event\s+store|on-?disk|durab|event\s+modeling)" body))
                "clj-nrepl must connect REPL hygiene to Grain Event Modeling on-disk durability")
            (is (boolean (re-find #"(?is)(?:no|not|never|avoid|without|does not use|doesn't use|do not use)\b.{0,100}\bintegrant|\bintegrant\b.{0,100}(?:not used|unused|avoid|anti-pattern|never|no\b)" body))
                "clj-nrepl must explicitly note that Grain Starter does not use Integrant lifecycle")
            (is (boolean (re-find #"(?is)(?:no|not|never|avoid|without|ban|forbid|anti-pattern).{0,100}defonce|defonce.{0,100}(?:anti-pattern|avoid|never|ban|forbid|mutable|not\b)" body))
                "clj-nrepl must warn against defonce mutable application-state anti-patterns"))

          (testing "requires finishing with cold Polylith test verification"
            (is (str/includes? body "clojure -M:poly test")
                "clj-nrepl must require running clojure -M:poly test")
            (is (boolean (re-find #"(?i)\bcold\b" body))
                "clj-nrepl must explain cold verification so REPL session state cannot hide load bugs")))))))

;; --- clj-debug Skill And HITL Template Contract ---

(deftest clj-debug-skill-and-hitl-template-contract
  (let [skill-file (repo-file ".agents/skills/clj-debug/SKILL.md")
        content (read-if-exists skill-file)
        template-file (repo-file ".agents/skills/clj-debug/scripts/hitl-loop.template.sh")
        template-content (read-if-exists template-file)]
    (testing "clj-debug SKILL.md exists with valid frontmatter and disciplined diagnosis workflow"
      (is (.exists skill-file)
          ".agents/skills/clj-debug/SKILL.md must exist")
      (when content
        (let [{:keys [frontmatter body]} (extract-yaml-frontmatter content)]
          (is (some? frontmatter)
              "clj-debug SKILL.md must begin with YAML frontmatter delimited by ---")
          (when frontmatter
            (is (= "clj-debug" (frontmatter-value frontmatter "name"))
                "clj-debug frontmatter must declare name: clj-debug")
            (is (not (str/blank? (frontmatter-value frontmatter "description")))
                "clj-debug frontmatter must declare a non-empty description"))
          (when body
            (is (boolean (re-find #"(?i)(?:red[- ]capable|feedback\s+loop)" body))
                "clj-debug must establish a red-capable feedback loop before editing")
            (is (and (boolean (re-find #"(?i)\brepl\b" body))
                     (boolean (re-find #"(?i)polylith" body))
                     (boolean (re-find #"(?i)playwright" body))
                     (boolean (re-find #"(?i)shadow-cljs" body)))
                "clj-debug must cover REPL, Polylith, Playwright, and shadow-cljs feedback loops")
            (is (and (boolean (re-find #"(?i)hypothes" body))
                     (boolean (re-find #"(?i)(?:rank|falsifi)" body)))
                "clj-debug must require ranked falsifiable hypotheses")
            (is (boolean (re-find #"(?i)minimal\s+repro" body))
                "clj-debug must cover minimal repros")
            (is (boolean (re-find #"(?i)(?:one[- ]variable|single[- ]variable|one\s+variable)" body))
                "clj-debug must cover one-variable probes")
            (is (boolean (re-find #"(?i)regression\s+test" body))
                "clj-debug must require capturing fixes in regression tests")
            (is (str/includes? body "hitl-loop.template.sh")
                "clj-debug must reference scripts/hitl-loop.template.sh")))))

    (testing "hitl-loop.template.sh exists, passes sh -n, and contains zero Python or Ruby"
      (is (.exists template-file)
          ".agents/skills/clj-debug/scripts/hitl-loop.template.sh must exist")
      (when template-content
        (is (not (str/blank? template-content))
            "hitl-loop.template.sh must not be blank")
        (is (boolean (re-find #"^#!\s*/(?:usr/bin/env\s+(?:sh|bash|bb)|bin/(?:sh|bash))\b"
                              (or (first (str/split-lines template-content)) "")))
            "hitl-loop.template.sh must use a POSIX sh, bash, or Babashka shebang")
        (is (not (re-find #"(?i)\b(?:python[0-9.]*|pypy|ruby|jruby|truffleruby|pip[0-9.]*|pytest|bundle|gem)\b"
                          template-content))
            "hitl-loop.template.sh must contain zero Python or Ruby commands")
        (let [{:keys [exit out err]} (run-in-repo "sh" "-n" ".agents/skills/clj-debug/scripts/hitl-loop.template.sh")]
          (is (zero? exit)
              (str "sh -n must succeed on hitl-loop.template.sh: " out err)))))))

;; --- Workflow Hooks ---

(deftest workflow-hooks-wire-clj-nrepl-and-clj-debug
  (testing "grain-service SKILL.md points to clj-nrepl and clj-debug without breaking isolation"
    (let [skill-file (repo-file ".agents/skills/grain-service/SKILL.md")
          content (read-if-exists skill-file)]
      (is (.exists skill-file)
          ".agents/skills/grain-service/SKILL.md must exist")
      (when content
        (is (str/includes? content "clj-nrepl")
            "grain-service SKILL.md must point to clj-nrepl")
        (is (str/includes? content "clj-debug")
            "grain-service SKILL.md must point to clj-debug")
        (is (and (str/includes? content "defevent")
                 (str/includes? content "grain-command-handler")
                 (str/includes? content "event-model"))
            "grain-service SKILL.md must preserve existing Grain service guidance")
        (is (not (str/includes? content "event-modeling-patterns"))
            "grain-service SKILL.md must remain isolated from repo-local event-modeling-patterns"))))

  (testing "clear-grain-issues Stage 3 (implement) points to clj-nrepl and clj-debug"
    (let [prompts-file (repo-file ".agents/skills/clear-grain-issues/references/stage-prompts.md")
          content (read-if-exists prompts-file)
          stage-3 (when content (extract-h2-section content #"(?i)^##\s+Stage 3:"))]
      (is (.exists prompts-file)
          ".agents/skills/clear-grain-issues/references/stage-prompts.md must exist")
      (is (some? stage-3)
          "stage-prompts.md must contain a Stage 3 section")
      (when stage-3
        (is (str/includes? stage-3 "clj-nrepl")
            "Stage 3 prompt must point implementers to clj-nrepl")
        (is (str/includes? stage-3 "clj-debug")
            "Stage 3 prompt must point implementers to clj-debug")
        (is (and (str/includes? stage-3 "grain-service")
                 (str/includes? stage-3 "event-modeling-patterns"))
            "Stage 3 prompt must preserve grain-service and event-modeling-patterns guidance")))))

;; --- Planned Documentation Updates ---

(deftest planned-docs-document-repl-and-debug-workflows
  (testing "AGENTS.md adds a concise REPL-first workflow rule pointing to clj-nrepl and clj-debug"
    (let [agents-file (repo-file "AGENTS.md")
          content (read-if-exists agents-file)]
      (is (.exists agents-file) "AGENTS.md must exist")
      (when content
        (is (str/includes? content "clj-nrepl")
            "AGENTS.md must point agents to clj-nrepl")
        (is (str/includes? content "clj-debug")
            "AGENTS.md must point agents to clj-debug for non-obvious failures")
        (is (str/includes? content ".nrepl-port")
            "AGENTS.md must mention .nrepl-port discovery")
        (is (and (str/includes? content "shadow-cljs")
                 (boolean (re-find #"(?i)(?:cljs\s+repl|shadow-cljs\s+watch|UsersGuide)" content)))
            "AGENTS.md must cover shadow-cljs CLJS REPL/watch guidance")
        (is (and (boolean (re-find #"(?i)\bcold\b" content))
                 (str/includes? content "clojure -M:poly test")
                 (str/includes? content "cljs:release"))
            "AGENTS.md must require cold Polylith and cljs:release verification"))))

  (testing "docs/local-development.md documents MCP-agnostic JVM nREPL and shadow-cljs REPL usage"
    (let [doc-file (repo-file "docs/local-development.md")
          content (read-if-exists doc-file)]
      (is (.exists doc-file) "docs/local-development.md must exist")
      (when content
        (is (str/includes? content ".nrepl-port")
            "docs/local-development.md must document .nrepl-port discovery")
        (is (and (str/includes? content ":nrepl")
                 (str/includes? content "NREPL_PORT")
                 (str/includes? content "clojure -M:run"))
            "docs/local-development.md must cover both brick-level (:nrepl) and full-app (NREPL_PORT + clojure -M:run) JVM nREPL startup")
        (is (boolean (re-find #"(?i)\bmcp\b" content))
            "docs/local-development.md must note MCP-agnostic nREPL connectivity")
        (is (str/includes? content "https://shadow-cljs.github.io/docs/UsersGuide.html")
            "docs/local-development.md must link to the official shadow-cljs User's Guide")
        (is (str/includes? content ".shadow-cljs/nrepl.port")
            "docs/local-development.md must mention .shadow-cljs/nrepl.port")
        (is (boolean (re-find #"shadow\.cljs\.devtools\.api/nrepl-select|shadow-cljs\s+cljs-repl" content))
            "docs/local-development.md must document shadow-cljs CLJS REPL attachment (nrepl-select or cljs-repl)"))))

  (testing "README.md notes the Clojure/CLJS REPL and debugging skills under What this fork adds"
    (let [readme-file (repo-file "README.md")
          content (read-if-exists readme-file)
          section (when content (extract-h2-section content #"(?i)^##\s+What this fork adds\b"))]
      (is (.exists readme-file) "README.md must exist")
      (is (some? section) "README.md must have a '## What this fork adds' section")
      (when section
        (is (and (str/includes? section "clj-nrepl")
                 (str/includes? section "clj-debug"))
            "README.md 'What this fork adds' must mention clj-nrepl and clj-debug")
        (is (and (boolean (re-find #"(?i)\brepl\b" section))
                 (boolean (re-find #"(?i)debug" section)))
            "README.md 'What this fork adds' must describe the REPL and debugging workflow skills")))))

;; --- Out Of Scope And Policy Guardrails ---

(deftest issue-1-scope-and-language-guardrails
  (let [skills-dir (repo-file ".agents/skills")
        skill-subdirs (->> (.listFiles skills-dir)
                           (filter #(.isDirectory %))
                           (map #(.getName %))
                           set)
        clj-nrepl-dir (repo-file ".agents/skills/clj-nrepl")
        clj-debug-dir (repo-file ".agents/skills/clj-debug")]
    (testing "both Issue #1 skill directories exist and contain zero Python or Ruby files"
      (is (.isDirectory clj-nrepl-dir)
          ".agents/skills/clj-nrepl directory must exist")
      (is (.isDirectory clj-debug-dir)
          ".agents/skills/clj-debug directory must exist")
      (doseq [file (concat (skill-files clj-nrepl-dir)
                           (skill-files clj-debug-dir))]
        (let [name (.getName file)
              first-line (or (first (str/split-lines (slurp file))) "")]
          (is (not (re-find #"(?i)\.(?:py|pyw|pyi|rb|rake|gemspec)$" name))
              (str "Skill file must not be Python or Ruby: " (.getPath file)))
          (is (not (re-find #"(?i)^#!.*\b(?:python|pypy|ruby|jruby|truffleruby)" first-line))
              (str "Skill file must not use a Python or Ruby shebang: " (.getPath file))))))

    (testing "deferred and out-of-scope skills are absent"
      (is (not (contains? skill-subdirs "clj-watch"))
          "Standalone clj-watch skill is out of scope and must not exist")
      (is (empty? (filter #(re-find #"(?i)^jolt" %) skill-subdirs))
          "No jolt* skill directories may exist under .agents/skills/")
      (doseq [issue-2-skill ["clj-style" "clj-refactor" "clj-lsp"]]
        (is (not (contains? skill-subdirs issue-2-skill))
            (str "Issue #2 skill is out of scope for Issue #1: " issue-2-skill))))

    (testing "single root app.allium and repository language lints pass"
      (is (.exists (repo-file "app.allium"))
          "Root app.allium must exist")
      (let [{:keys [exit out err]} (run-in-repo "bb" "scripts/lint_allium_files.bb")]
        (is (zero? exit) (str "lint_allium_files.bb must pass: " out err)))
      (let [{:keys [exit out err]} (run-in-repo "bb" "scripts/lint_languages.bb")]
        (is (zero? exit) (str "lint_languages.bb must pass: " out err))))))
