(ns app.review-refactor-lsp-skills-test
  "Tests verifying Issue #2 deliverables: Grain-adapted Clojure/CLJS static
   style review (clj-style), mechanism/policy refactoring (clj-refactor),
   structural LSP/clj-kondo workflows (clj-lsp), debug-print hygiene lint,
   workflow cross-wiring, planned documentation updates, and scope guardrails."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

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

(defn- run-in-dir [dir & args]
  (apply sh/sh (concat args [:dir dir])))

(defn- run-in-repo [& args]
  (apply run-in-dir (repo-root) args))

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

(defn- write-fixture-file [root relative-path content]
  (let [file (io/file root relative-path)]
    (io/make-parents file)
    (spit file content)
    file))

(defn- with-temp-workspace [f]
  (let [dir (.toFile (Files/createTempDirectory "grain-debug-print-lint-"
                                                (make-array FileAttribute 0)))]
    (try
      (f dir)
      (finally
        (doseq [file (reverse (file-seq dir))]
          (io/delete-file file true))))))

;; --- clj-style Skill And Reference Style Guide ---

(deftest clj-style-skill-and-style-guide-contract
  (let [skill-file (repo-file ".agents/skills/clj-style/SKILL.md")
        guide-file (repo-file ".agents/skills/clj-style/references/style-guide.md")
        skill-content (read-if-exists skill-file)
        guide-content (read-if-exists guide-file)
        combined (str (or skill-content "") "\n" (or guide-content ""))]
    (is (.exists skill-file)
        ".agents/skills/clj-style/SKILL.md must exist")
    (is (.exists guide-file)
        ".agents/skills/clj-style/references/style-guide.md must exist")
    (when skill-content
      (let [{:keys [frontmatter body]} (extract-yaml-frontmatter skill-content)]
        (testing "YAML frontmatter declares clj-style name and non-empty description"
          (is (some? frontmatter)
              "clj-style SKILL.md must begin with YAML frontmatter delimited by ---")
          (when frontmatter
            (is (= "clj-style" (frontmatter-value frontmatter "name"))
                "clj-style frontmatter must declare name: clj-style")
            (is (not (str/blank? (frontmatter-value frontmatter "description")))
                "clj-style frontmatter must declare a non-empty description")))

        (when body
          (testing "attributes upstream JOLT-SKILLS-LICENSE and references style-guide.md"
            (is (str/includes? body "../JOLT-SKILLS-LICENSE")
                "clj-style SKILL.md must attribute upstream license via ../JOLT-SKILLS-LICENSE")
            (is (str/includes? body "references/style-guide.md")
                "clj-style SKILL.md must reference references/style-guide.md"))

          (testing "covers .clj, .cljc, and .cljs review across diff, directory, and workspace scopes"
            (is (and (str/includes? combined ".clj")
                     (str/includes? combined ".cljc")
                     (str/includes? combined ".cljs"))
                "clj-style must cover .clj, .cljc, and .cljs files")
            (is (and (boolean (re-find #"(?i)\bdiff\b" combined))
                     (boolean (re-find #"(?i)\bdirector(?:y|ies)\b" combined))
                     (boolean (re-find #"(?i)(?:workspace|repo(?:sitory)?)" combined)))
                "clj-style must support reviewing diffs, directories, and the workspace"))

          (testing "gives explicit precedence to AGENTS.md, repo lints, and Grain Starter rules"
            (is (and (str/includes? combined "AGENTS.md")
                     (str/includes? combined "./scripts/lint.sh"))
                "clj-style must explicitly defer to AGENTS.md and ./scripts/lint.sh")
            (is (and (boolean (re-find #"(?i)malli" combined))
                     (boolean (re-find #"(?i)(?::any|:some|concrete)" combined)))
                "clj-style must align with Grain Starter's strict Malli schema policy")
            (is (boolean (re-find #"(?i)(?:java\.util\.logging|\bjul\b)" combined))
                "clj-style must align with JUL logging instead of debug prints or generic logging")
            (is (and (boolean (re-find #"(?i)(?:event\s+modeling|event\s+store|durab)" combined))
                     (boolean (re-find #"(?is)(?:no|not|never|avoid|ban|forbid|without).{0,100}defonce|defonce.{0,100}(?:anti-pattern|avoid|never|ban|forbid|mutable|not\b)" combined)))
                "clj-style must enforce Event Modeling durability and ban top-level defonce app-state atoms")
            (is (boolean (re-find #"components/[^/\s]+/test/" combined))
                "clj-style must reflect Polylith's components/<brick>/test/ layout")
            (is (and (boolean (re-find #"(?i)docstring" combined))
                     (boolean (re-find #"(?i)framed" combined))
                     (boolean (re-find #"(?i)\(comment\b" combined)))
                "clj-style must enforce repo comment rules (docstrings/framed headers, no stray comments or bottom (comment ...) blocks in app src/)"))

          (testing "cross-references clj-nrepl, clj-refactor, clj-lsp and reminds about cljs:release"
            (is (and (str/includes? combined "clj-nrepl")
                     (str/includes? combined "clj-refactor")
                     (str/includes? combined "clj-lsp"))
                "clj-style must cross-reference clj-nrepl, clj-refactor, and clj-lsp")
            (is (str/includes? combined "npm run cljs:release")
                "clj-style must remind reviewers/authors to run npm run cljs:release when .cljs sources change")))))
    (when guide-content
      (testing "references/style-guide.md has substantive Grain-Starter-adapted content"
        (is (not (str/blank? guide-content))
            "references/style-guide.md must not be blank")
        (is (> (count (str/split-lines guide-content)) 20)
            "references/style-guide.md must contain a substantive style reference")))))

;; --- clj-refactor Skill Contract ---

(deftest clj-refactor-skill-contract
  (let [skill-file (repo-file ".agents/skills/clj-refactor/SKILL.md")
        content (read-if-exists skill-file)]
    (is (.exists skill-file)
        ".agents/skills/clj-refactor/SKILL.md must exist")
    (when content
      (let [{:keys [frontmatter body]} (extract-yaml-frontmatter content)]
        (testing "YAML frontmatter declares clj-refactor name and non-empty description"
          (is (some? frontmatter)
              "clj-refactor SKILL.md must begin with YAML frontmatter delimited by ---")
          (when frontmatter
            (is (= "clj-refactor" (frontmatter-value frontmatter "name"))
                "clj-refactor frontmatter must declare name: clj-refactor")
            (is (not (str/blank? (frontmatter-value frontmatter "description")))
                "clj-refactor frontmatter must declare a non-empty description")))

        (when body
          (testing "attributes upstream JOLT-SKILLS-LICENSE and separates mechanism from policy across Clojure and CLJS"
            (is (str/includes? body "../JOLT-SKILLS-LICENSE")
                "clj-refactor SKILL.md must attribute upstream license via ../JOLT-SKILLS-LICENSE")
            (is (and (boolean (re-find #"(?i)\bmechanism\b" body))
                     (boolean (re-find #"(?i)\bpolicy\b" body)))
                "clj-refactor must teach mechanism vs. policy separation")
            (is (and (boolean (re-find #"(?i)clojure\b" body))
                     (boolean (re-find #"(?i)(?:clojurescript|\bcljs\b|\.cljs)" body)))
                "clj-refactor must cover both JVM Clojure and ClojureScript"))

          (testing "respects Polylith brick interfaces, Grain core/logic vs declarations/views, and service/base gates"
            (is (and (boolean (re-find #"(?i)polylith" body))
                     (boolean (re-find #"(?i)\binterface\b" body)))
                "clj-refactor must explicitly respect Polylith brick interfaces")
            (is (and (str/includes? body "core/logic.clj")
                     (str/includes? body "views.clj")
                     (boolean (re-find #"(?i)(?:declaration|commands\.clj|queries\.clj|events\.clj)" body)))
                "clj-refactor must respect Grain's core/logic.clj vs declaration/views.clj separation")
            (is (str/includes? body "decide-new-or-existing-service")
                "clj-refactor must respect decide-new-or-existing-service boundaries")
            (is (str/includes? body "reconsider-base-change")
                "clj-refactor must respect reconsider-base-change boundaries")))))))

;; --- clj-lsp Skill Contract ---

(deftest clj-lsp-skill-contract
  (let [skill-file (repo-file ".agents/skills/clj-lsp/SKILL.md")
        content (read-if-exists skill-file)]
    (is (.exists skill-file)
        ".agents/skills/clj-lsp/SKILL.md must exist")
    (when content
      (let [{:keys [frontmatter body]} (extract-yaml-frontmatter content)]
        (testing "YAML frontmatter declares clj-lsp name and non-empty description"
          (is (some? frontmatter)
              "clj-lsp SKILL.md must begin with YAML frontmatter delimited by ---")
          (when frontmatter
            (is (= "clj-lsp" (frontmatter-value frontmatter "name"))
                "clj-lsp frontmatter must declare name: clj-lsp")
            (is (not (str/blank? (frontmatter-value frontmatter "description")))
                "clj-lsp frontmatter must declare a non-empty description")))

        (when body
          (testing "attributes upstream JOLT-SKILLS-LICENSE and provides MCP-agnostic clojure-lsp workflow across .clj/.cljc/.cljs"
            (is (str/includes? body "../JOLT-SKILLS-LICENSE")
                "clj-lsp SKILL.md must attribute upstream license via ../JOLT-SKILLS-LICENSE")
            (is (and (str/includes? body "clojure-lsp")
                     (boolean (re-find #"(?i)\bmcp\b" body))
                     (boolean (re-find #"(?i)\bcli\b" body)))
                "clj-lsp must be workflow-first and MCP-agnostic across clojure-lsp MCP and CLI")
            (is (and (str/includes? body ".clj")
                     (str/includes? body ".cljc")
                     (str/includes? body ".cljs"))
                "clj-lsp must cover .clj, .cljc, and .cljs"))

          (testing "pairs clojure-lsp with clj-kondo, ./scripts/lint.sh, and clojure -M:poly check"
            (is (str/includes? body "clj-kondo --lint bases components projects development")
                "clj-lsp must integrate clj-kondo --lint bases components projects development")
            (is (str/includes? body "./scripts/lint.sh")
                "clj-lsp must integrate ./scripts/lint.sh")
            (is (str/includes? body "clojure -M:poly check")
                "clj-lsp must integrate clojure -M:poly check"))

          (testing "covers structural navigation, impact analysis, diagnostics, syntax checking, and safe refactors"
            (is (boolean (re-find #"(?i)(?:navigat|definition)" body))
                "clj-lsp must cover structural navigation")
            (is (boolean (re-find #"(?i)(?:impact|references|callers)" body))
                "clj-lsp must cover impact/reference analysis")
            (is (boolean (re-find #"(?i)diagnostic" body))
                "clj-lsp must cover diagnostics")
            (is (boolean (re-find #"(?i)syntax" body))
                "clj-lsp must cover syntax checking")
            (is (boolean (re-find #"(?i)refactor" body))
                "clj-lsp must cover safe structural refactors"))

          (testing "strictly honours Grain Starter's ban on declare"
            (is (boolean (re-find #"(?is)(?:ban\w*|forbid\w*|never|prohibit\w*|no\b).{0,100}\bdeclare\b|\bdeclare\b.{0,100}(?:ban\w*|forbid\w*|never|prohibit\w*|not\s+allowed)" body))
                "clj-lsp must strictly honour Grain Starter's ban on declare")))))))

;; --- Debug Print Hygiene Lint Contract ---

(deftest debug-print-hygiene-lint-contract
  (let [lint-script (repo-file "scripts/lint_no_debug_prints.bb")
        lint-sh (repo-file "scripts/lint.sh")
        lint-sh-content (read-if-exists lint-sh)]
    (testing "scripts/lint_no_debug_prints.bb exists and is wired into scripts/lint.sh"
      (is (.exists lint-script)
          "scripts/lint_no_debug_prints.bb must exist")
      (is (and (some? lint-sh-content)
               (str/includes? lint-sh-content "scripts/lint_no_debug_prints.bb"))
          "scripts/lint.sh must run scripts/lint_no_debug_prints.bb"))

    (when (.exists lint-script)
      (let [script-path (.getAbsolutePath lint-script)]
        (testing "passes on the existing repository with zero false positives"
          (let [{:keys [exit out err]} (run-in-repo "bb" "scripts/lint_no_debug_prints.bb")]
            (is (zero? exit)
                (str "lint_no_debug_prints.bb must pass on the repo: " out err))))

        (testing "rejects banned debug prints in bases/*/src, components/*/src, and projects/*/src across .clj, .cljc, and .cljs"
          (doseq [[label rel-path source]
                  [["println in bases/*/src (.clj)"
                    "bases/web-api/src/app/web_api/fixture.clj"
                    "(ns app.web-api.fixture)\n(defn f [x] (println x) x)\n"]
                   ["prn in components/*/src (.clj)"
                    "components/demo/src/app/demo/fixture.clj"
                    "(ns app.demo.fixture)\n(defn f [x] (prn x) x)\n"]
                   ["tap> in components/*/src (.clj)"
                    "components/demo/src/app/demo/fixture.clj"
                    "(ns app.demo.fixture)\n(defn f [x] (tap> x) x)\n"]
                   ["clojure.core/println in projects/*/src (.clj)"
                    "projects/app/src/app/fixture.clj"
                    "(ns app.fixture)\n(defn f [x] (clojure.core/println x) x)\n"]
                   ["cljs.core/println in components/*/src (.cljc)"
                    "components/demo/src/app/demo/shared.cljc"
                    "(ns app.demo.shared)\n(defn f [x] (cljs.core/println x) x)\n"]
                   ["js/console.log in components/*/src (.cljs)"
                    "components/demo/src/app/demo/client/app.cljs"
                    "(ns app.demo.client.app)\n(defn init [] (js/console.log \"debug\"))\n"]
                   ["println in components/*/src (.cljs)"
                    "components/demo/src/app/demo/client/app.cljs"
                    "(ns app.demo.client.app)\n(defn init [] (println \"debug\"))\n"]]]
            (with-temp-workspace
              (fn [tmp]
                (write-fixture-file tmp rel-path source)
                (let [{:keys [exit out err]} (run-in-dir tmp "bb" script-path)]
                  (is (pos? exit)
                      (str "Expected non-zero exit for " label ", got exit=" exit " out=" out " err=" err))
                  (is (str/includes? (str out err) rel-path)
                      (str "Expected diagnostic to report " rel-path " for " label ": " out err)))))))

        (testing "allows debug prints in development/, */test/, projects/app/build.clj, and string or quoted data"
          (with-temp-workspace
            (fn [tmp]
              (write-fixture-file
               tmp
               "development/src/dev.clj"
               "(ns dev)\n(defn inspect [x] (println x) (prn x) (tap> x))\n")
              (write-fixture-file
               tmp
               "components/demo/test/app/demo/core_test.clj"
               "(ns app.demo.core-test)\n(defn debug-helper [x] (println x) (prn x) (tap> x))\n")
              (write-fixture-file
               tmp
               "projects/app/test/app/sample_test.clj"
               "(ns app.sample-test)\n(defn debug-helper [x] (clojure.core/println x) (js/console.log x))\n")
              (write-fixture-file
               tmp
               "projects/app/build.clj"
               "(ns build)\n(defn uber [_] (println \"Built\" \"target/app.jar\"))\n")
              (write-fixture-file
               tmp
               "components/demo/src/app/demo/clean.clj"
               (str "(ns app.demo.clean)\n"
                    "(def banned-names \"println prn tap> clojure.core/println cljs.core/println js/console.log\")\n"
                    "(def quoted-forms '(println prn tap> clojure.core/println cljs.core/println js/console.log))\n"
                    "(def kw-map {:println true :prn true :tap> true})\n"))
              (let [{:keys [exit out err]} (run-in-dir tmp "bb" script-path)]
                (is (zero? exit)
                    (str "Exempt locations and string/quoted data must pass with default roots: " out err)))
              (let [{:keys [exit out err]} (run-in-dir tmp "bb" script-path ".")]
                (is (zero? exit)
                    (str "Exempt locations and string/quoted data must pass when scanning workspace root '.': " out err))))))))))

;; --- Workflow Cross-Wiring ---

(deftest workflow-hooks-wire-clj-lsp-style-and-refactor
  (testing "grain-service SKILL.md cross-wires clj-lsp and review/refactor skills without breaking isolation"
    (let [skill-file (repo-file ".agents/skills/grain-service/SKILL.md")
          content (read-if-exists skill-file)]
      (is (.exists skill-file)
          ".agents/skills/grain-service/SKILL.md must exist")
      (when content
        (is (str/includes? content "clj-lsp")
            "grain-service SKILL.md must point to clj-lsp")
        (is (str/includes? content "clj-style")
            "grain-service SKILL.md must point to clj-style")
        (is (str/includes? content "clj-refactor")
            "grain-service SKILL.md must point to clj-refactor")
        (is (and (str/includes? content "clj-nrepl")
                 (str/includes? content "clj-debug"))
            "grain-service SKILL.md must preserve clj-nrepl and clj-debug pointers")
        (is (not (str/includes? content "event-modeling-patterns"))
            "grain-service SKILL.md must remain isolated from repo-local event-modeling-patterns"))))

  (testing "clear-grain-issues Stage 3 (implement) points to clj-lsp, clj-style, and clj-refactor"
    (let [prompts-file (repo-file ".agents/skills/clear-grain-issues/references/stage-prompts.md")
          content (read-if-exists prompts-file)
          stage-3 (when content (extract-h2-section content #"(?i)^##\s+Stage 3:"))]
      (is (.exists prompts-file)
          ".agents/skills/clear-grain-issues/references/stage-prompts.md must exist")
      (is (some? stage-3)
          "stage-prompts.md must contain a Stage 3 section")
      (when stage-3
        (is (str/includes? stage-3 "clj-lsp")
            "Stage 3 prompt must point implementers to clj-lsp")
        (is (str/includes? stage-3 "clj-style")
            "Stage 3 prompt must point implementers to clj-style")
        (is (str/includes? stage-3 "clj-refactor")
            "Stage 3 prompt must point implementers to clj-refactor")
        (is (and (str/includes? stage-3 "clj-nrepl")
                 (str/includes? stage-3 "clj-debug")
                 (str/includes? stage-3 "grain-service")
                 (str/includes? stage-3 "event-modeling-patterns"))
            "Stage 3 prompt must preserve existing clj-nrepl, clj-debug, grain-service, and event-modeling-patterns guidance")))))

;; --- Planned Documentation Updates ---

(deftest planned-docs-document-review-refactor-lsp-and-debug-print-lint
  (testing "AGENTS.md extends contributor workflow pointers to clj-style, clj-refactor, clj-lsp, and debug-print hygiene"
    (let [agents-file (repo-file "AGENTS.md")
          content (read-if-exists agents-file)]
      (is (.exists agents-file) "AGENTS.md must exist")
      (when content
        (is (str/includes? content "clj-style")
            "AGENTS.md must point contributors to clj-style")
        (is (str/includes? content "clj-refactor")
            "AGENTS.md must point contributors to clj-refactor")
        (is (str/includes? content "clj-lsp")
            "AGENTS.md must point contributors to clj-lsp")
        (is (boolean (re-find #"(?i)(?:debug[- ]print|lint_no_debug_prints|println.*prn|js/console\.log)" content))
            "AGENTS.md must document the debug-print hygiene guardrail"))))

  (testing "README.md extends 'What this fork adds' with clj-style, clj-refactor, clj-lsp, and debug-print hygiene"
    (let [readme-file (repo-file "README.md")
          content (read-if-exists readme-file)
          section (when content (extract-h2-section content #"(?i)^##\s+What this fork adds\b"))]
      (is (.exists readme-file) "README.md must exist")
      (is (some? section) "README.md must have a '## What this fork adds' section")
      (when section
        (is (and (str/includes? section "clj-style")
                 (str/includes? section "clj-refactor")
                 (str/includes? section "clj-lsp"))
            "README.md 'What this fork adds' must mention clj-style, clj-refactor, and clj-lsp")
        (is (and (str/includes? section "clj-nrepl")
                 (str/includes? section "clj-debug"))
            "README.md 'What this fork adds' must preserve clj-nrepl and clj-debug")
        (is (boolean (re-find #"(?i)(?:debug[- ]print|lint_no_debug_prints)" section))
            "README.md 'What this fork adds' must mention the debug-print hygiene guardrail")))))

;; --- Scope Licensing And Language Guardrails ---

(deftest issue-2-scope-license-and-language-guardrails
  (let [skills-dir (repo-file ".agents/skills")
        skill-subdirs (->> (.listFiles skills-dir)
                           (filter #(.isDirectory %))
                           (map #(.getName %))
                           set)
        issue-2-dirs [(repo-file ".agents/skills/clj-style")
                      (repo-file ".agents/skills/clj-refactor")
                      (repo-file ".agents/skills/clj-lsp")]]
    (testing "JOLT-SKILLS-LICENSE is preserved and root LICENSE remains MIT"
      (is (.exists (repo-file ".agents/skills/JOLT-SKILLS-LICENSE"))
          ".agents/skills/JOLT-SKILLS-LICENSE must remain present")
      (let [root-license (read-if-exists (repo-file "LICENSE"))]
        (is (and (some? root-license)
                 (str/includes? root-license "MIT License")
                 (not (re-find #"(?i)Eclipse Public License|EPL-2\.0" root-license)))
            "Root LICENSE must remain MIT")))

    (testing "all three Issue #2 skill directories exist and contain zero Python or Ruby files"
      (doseq [dir issue-2-dirs]
        (is (.isDirectory dir)
            (str "Skill directory must exist: " (.getPath dir)))
        (doseq [file (skill-files dir)]
          (let [name (.getName file)
                first-line (or (first (str/split-lines (slurp file))) "")]
            (is (not (re-find #"(?i)\.(?:py|pyw|pyi|rb|rake|gemspec)$" name))
                (str "Skill file must not be Python or Ruby: " (.getPath file)))
            (is (not (re-find #"(?i)^#!.*\b(?:python|pypy|ruby|jruby|truffleruby)" first-line))
                (str "Skill file must not use a Python or Ruby shebang: " (.getPath file)))))))

    (testing "out-of-scope skills remain absent"
      (is (not (contains? skill-subdirs "clj-watch"))
          "Standalone clj-watch skill is out of scope and must not exist")
      (is (empty? (filter #(re-find #"(?i)^jolt" %) skill-subdirs))
          "No jolt* skill directories may exist under .agents/skills/"))

    (testing "single root app.allium and repository language lints pass"
      (is (.exists (repo-file "app.allium"))
          "Root app.allium must exist")
      (let [{:keys [exit out err]} (run-in-repo "bb" "scripts/lint_allium_files.bb")]
        (is (zero? exit) (str "lint_allium_files.bb must pass: " out err)))
      (let [{:keys [exit out err]} (run-in-repo "bb" "scripts/lint_languages.bb")]
        (is (zero? exit) (str "lint_languages.bb must pass: " out err))))))
