(ns app.contribution-test
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn command [dir & args]
  (apply sh/sh (concat args [:dir dir])))

(defn checked [dir & args]
  (let [{:keys [exit err out]} (apply command dir args)]
    (when-not (zero? exit)
      (throw (ex-info (str out err) {:command args :exit exit})))
    out))

(defn write-file [repo path content]
  (let [file (io/file repo path)]
    (io/make-parents file)
    (spit file content)))

(defn copy-tools [repo]
  (doseq [path (concat ["workspace.edn" ".githooks/pre-commit"]
                       (map str (filter #(.isFile %) (file-seq (io/file "scripts")))))]
    (let [dest (io/file repo path)]
      (io/make-parents dest)
      (io/copy (io/file path) dest)))
  (.setExecutable (io/file repo ".githooks/pre-commit") true))

(defn with-repository [f]
  (let [repo (.toFile (Files/createTempDirectory "grain hook " (make-array FileAttribute 0)))]
    (try
      (copy-tools repo)
      (write-file repo "app.allium" "-- allium: 3\n")
      (.mkdirs (io/file repo "components"))
      (checked repo "git" "init" "--quiet")
      (checked repo "git" "config" "user.name" "Fixture")
      (checked repo "git" "config" "user.email" "fixture@example.invalid")
      (checked repo "git" "config" "commit.gpgsign" "false")
      (checked repo "sh" "scripts/install-hooks.sh")
      (checked repo "git" "add" ".")
      (f repo)
      (finally
        (doseq [file (reverse (file-seq repo))] (io/delete-file file))))))

(defn commit-result [repo]
  (let [{:keys [out err exit]} (command repo "git" "commit" "--quiet" "-m" "fixture")]
    [exit (str out err)]))

(deftest hook-checks-index
  (with-repository
    (fn [repo]
      (let [path "development/subscriptions.clj"
            invalid "(def subscriptions {:grain/read-models {:fixture/items 2}})"
            valid "(def subscriptions {:grain/read-models {:fixture/items 1}})"]
        (write-file repo path invalid)
        (checked repo "git" "add" path)
        (write-file repo path valid)
        (let [[exit report] (commit-result repo)]
          (is (pos? exit))
          (is (str/includes? report "must use literal version 1") report)
          (is (= valid (slurp (io/file repo path))))
          (is (= invalid (checked repo "git" "show" (str ":" path)))))
        (checked repo "git" "add" path)
        (write-file repo "unstaged.py" "")
        (is (zero? (first (commit-result repo))))
        (testing "a forbidden staged path outside the application is checked"
          (write-file repo "Gemfile" "")
          (write-file repo "runner" "#!/usr/bin/env ruby\n")
          (checked repo "git" "add" "unstaged.py" "Gemfile" "runner")
          (io/delete-file (io/file repo "unstaged.py"))
          (let [[exit report] (commit-result repo)]
            (is (pos? exit))
            (is (str/includes? report "Gemfile") report)
            (is (str/includes? report "runner") report)
            (is (str/includes? report "unstaged.py") report)))))))

(deftest base-review-covers-exact-staged-change
  (with-repository
    (fn [repo]
      (let [path "bases/fixture/deps.edn"]
        (write-file repo path "{}")
        (checked repo "git" "add" path)
        (let [[exit report] (commit-result repo)
              fingerprint (second (re-find #"Review fingerprint: ([0-9a-f]{64})" report))]
          (is (pos? exit))
          (is (some? fingerprint) report)
          (when fingerprint
            (checked repo "bb" "scripts/lint_base_changes.bb" "approve" fingerprint
                     "Fixture reviewer" "Fixture wiring")
            (write-file repo path "{:paths []}")
            (checked repo "git" "add" path)
            (is (pos? (first (commit-result repo))))
            (write-file repo path "{}")
            (checked repo "git" "add" path)
            (is (zero? (first (commit-result repo))))))))))

(deftest read-model-versions
  (with-repository
    (fn [repo]
      (doseq [[source expected] [["(r/defreadmodel :sample rows {:version 1} [s e] s)" 0]
                                 ["(r/defreadmodel :sample rows {:version 2} [s e] s)" 1]
                                 ["{:grain/read-models (r/query-models query)}" 0]
                                 ["{:grain/read-models {:sample/rows current-version}}" 1]]]
        (write-file repo "fixture.clj" source)
        (is (= expected (:exit (command repo "bb" "scripts/lint_read_model_versions.bb"
                                        "fixture.clj"))) source)))))

(deftest lint-diagnostics-across-forms
  (with-repository
    (fn [repo]
      (doseq [[lint source diagnostic]
              [["lint_no_declare.bb"
                "(ns fixture)\n(do (require '[clojure.core :rename {declare ahead}]))\n(do\n  (ahead f))"
                "fixture.clj:4:4: error: declare is banned"]
               ["lint_explicit_dependencies.bb"
                "(ns fixture (:refer-clojure :rename {requiring-resolve lookup}))\n(lookup 'fixture/f)"
                "fixture.clj:2:2: error: requiring-resolve is banned"]
               ["lint_code_comments.bb"
                "(ns fixture (:refer-clojure :rename {comment aside}))\n(aside ignored)"
                "fixture.clj:2:1: error: Comment forms are banned"]
               ["lint_no_sql_delete.bb"
                "(ns fixture)\n  (str \"\\u0044EL\" ; split literal\n       (str \"ETE\" \" FRO\") \"M records\")"
                "fixture.clj:2:3: error: SQL DELETE statements are banned"]
               ["lint_no_declare.bb" "(ns fixture" "Cannot lint source"]]]
        (write-file repo "fixture.clj" source)
        (let [{:keys [exit out]} (command repo "bb" (str "scripts/" lint) "fixture.clj")]
          (is (pos? exit) lint)
          (is (str/includes? out diagnostic) out))))))

(deftest exactly-one-workspace-specification
  (with-repository
    (fn [repo]
      (let [extra ".tooling/extra.ALLIUM"
            lint #(command repo "bb" "scripts/lint_allium_files.bb")]
        (write-file repo extra "-- allium: 3\n")
        (is (pos? (:exit (lint))))
        (is (zero? (first (commit-result repo))) "The index has only the canonical spec")
        (checked repo "git" "add" extra)
        (io/delete-file (io/file repo extra))
        (is (zero? (:exit (lint))))
        (let [[exit report] (commit-result repo)]
          (is (pos? exit))
          (is (str/includes? report extra) report))
        (checked repo "git" "add" "-u")
        (checked repo "git" "mv" "app.allium" "renamed.allium")
        (is (pos? (first (commit-result repo))) "A single spec at the wrong path is rejected")
        (checked repo "git" "rm" "-f" "renamed.allium")
        (let [[exit report] (commit-result repo)]
          (is (pos? exit))
          (is (str/includes? report "(none)") report))))))

(deftest malli-schema-policy
  (with-repository
    (fn [repo]
      (let [dir "components/status-service/src/app/status_service/interface/"
            path (str dir "schemas.clj")
            source (fn [schema]
                     (str "(ns app.status-service.interface.schemas)\n"
                          "(def helper " (pr-str schema) ")\n"
                          "(defschemas schemas {:fixture/data helper})\n"))
            lint #(command repo "bb" "scripts/lint_no_any_schemas.bb" dir)
            invalid (concat [:any :some :map :map-of :vector :set :sequential :seqable :every]
                           '[any? some? associative? coll? empty? indexed? list? map?
                             seq? seqable? sequential? set? vector?]
                           [[:map] [:map nil] [:map {:closed false}] [:map-of :keyword] [:every {:min 1}]
                            [:fn 'clojure.core/map?] '(quote coll?) '(malli.core/schema [:map])])
            registry (into {} (map-indexed (fn [i value]
                                             [(keyword "bad" (str "case-" i)) [:vector value]]) invalid))]
        (write-file repo path (str "(defschemas schemas " (pr-str registry) ")"))
        (let [{:keys [exit out]} (lint)]
          (is (pos? exit))
          (doseq [k (keys registry)]
            (is (str/includes? out (str " " k " uses generic Malli schema")) (str k))))
        (let [valid [:map [:any :string] [:map [:map-of :keyword [:set :int]]]
                     [:tags [:enum :any :map]] [:flag [:= :some]]
                     [:items [:every :int]] [:queue [:seqable :uuid]]
                     [:order [:sequential :int]] [:coords [:vector [:tuple :int :int]]]
                     [:empty [:map {:closed true}]] [:unit [:tuple]]]]
          (write-file repo path (source [:map [:payload [:maybe :some]]]))
          (checked repo "git" "add" path)
          (write-file repo path (source valid))
          (is (zero? (:exit (lint))))
          (let [[exit report] (commit-result repo)]
            (is (pos? exit))
            (is (str/includes? report ":fixture/data uses generic Malli schema :some") report))
          (checked repo "git" "add" path)
          (is (zero? (first (commit-result repo)))))))))

;; --- Event Modeling Guardrails ---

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

(deftest event-modeling-patterns-skill-contract
  (let [skill-file (repo-file ".agents/skills/event-modeling-patterns/SKILL.md")
        content (read-if-exists skill-file)]
    (is (.exists skill-file)
        ".agents/skills/event-modeling-patterns/SKILL.md must exist")
    (when content
      (let [{:keys [frontmatter body]} (extract-yaml-frontmatter content)]
        (testing "YAML frontmatter declares skill name and non-empty description"
          (is (some? frontmatter)
              "SKILL.md must begin with YAML frontmatter delimited by ---")
          (when frontmatter
            (is (= "event-modeling-patterns" (frontmatter-value frontmatter "name"))
                "SKILL.md frontmatter must declare name: event-modeling-patterns")
            (is (not (str/blank? (frontmatter-value frontmatter "description")))
                "SKILL.md frontmatter must declare a non-empty description")))

        (when body
          (let [command-section (extract-h2-section body #"(?i)^##\s+(?:1\.\s+)?Command\b")
                automation-section (extract-h2-section body #"(?i)^##\s+(?:3\.\s+)?Automation\b")
                translation-section (extract-h2-section body #"(?i)^##\s+(?:4\.\s+)?Translation\b")
                shutdown-section (extract-h2-section body #"(?i)^##\s+(?:5\.\s+)?.*shutdown")]
            (testing "codifies the Command pattern with validation reads, Allium links, and concrete Grain Do/Never rules"
              (is (some? command-section)
                  "SKILL.md must include a Command Pattern section")
              (is (boolean (re-find #"(?i)\bcommand\b" body))
                  "SKILL.md must cover the Command pattern")
              (is (str/includes? body "defcommand")
                  "Command pattern rules must reference defcommand")
              (is (boolean (re-find #"(?i)(command\s*(?:→|->|calls?)\s*command|invoke\s+another\s+command|command-to-command)" body))
                  "Command pattern rules must prohibit Command-calls-Command invocations")
              (is (str/includes? body "es/append")
                  "Command pattern rules must prohibit raw es/append command bypasses")
              (is (boolean (re-find #"(?i)(pre-commit|before\b.*commit)" body))
                  "Command pattern rules must prohibit irreversible pre-commit external mutations")
              (is (boolean (re-find #"(?i)(AuthProvider|EmailSender|Stytch|Resend|SES)" body))
                  "Command pattern rules must name concrete external providers such as AuthProvider/EmailSender/Stytch/Resend/SES")
              (when command-section
                (is (and (boolean (re-find #"(?i)\bscreen\b" command-section))
                         (boolean (re-find #"(?i)\bprocessor\b" command-section))
                         (boolean (re-find #"(?i)\btranslator\b" command-section)))
                    "Command section must align with Screen / Processor / Translator callers")
                (is (boolean (re-find #"(?i)(read\s+model\s*(?:→|->)\s*command|command\s*\([^)]*read\s+model[^)]*\)|reads?\s+.*read\s+model)" command-section))
                    "Command section must document validation reads from Read Models into Command")
                (is (str/includes? command-section ":grain.event-model/reads")
                    "Command section must require :grain.event-model/reads declarations")
                (is (str/includes? command-section ":grain.event-model/produces")
                    "Command section must require :grain.event-model/produces declarations")
                (is (str/includes? command-section ":grain/allium")
                    "Command section must require :grain/allium rule links")))

            (testing "codifies the View pattern with strictly read-only defquery rules"
              (is (boolean (re-find #"(?i)\bview\b" body))
                  "SKILL.md must cover the View pattern")
              (is (str/includes? body "defquery")
                  "View pattern rules must reference defquery")
              (is (boolean (re-find #"(?i)read-only" body))
                  "View pattern rules must require queries to be strictly read-only")
              (is (and (boolean (re-find #"(?i)\bget\b" body))
                       (boolean (re-find #"(?i)(write\s+command|mutat\w*\s+.*state|state\s+mutation)" body)))
                  "View pattern rules must ban write commands or state mutation during query/GET render"))

            (testing "codifies the Automation pattern with To-Do Query grammar, 3 processor shapes, and stateless defperiodic rules"
              (is (some? automation-section)
                  "SKILL.md must include an Automation Pattern section")
              (is (boolean (re-find #"(?i)\bautomation\b" body))
                  "SKILL.md must cover the Automation pattern")
              (is (str/includes? body "defprocessor")
                  "Automation pattern rules must reference defprocessor")
              (is (str/includes? body "defperiodic")
                  "Automation pattern rules must reference defperiodic")
              (is (and (boolean (re-find #"(?i)(one\s+owning\s+processor|single\s+own)" body))
                       (boolean (re-find #"(?i)to-?do\s+read\s+model" body)))
                  "Automation pattern rules must enforce a single owning processor per To-Do Read Model / work-item state partition")
              (is (str/includes? body ":reads #{}")
                  "Automation pattern rules must explicitly ban :reads #{}")
              (is (boolean (re-find #"(?i)anomal" body))
                  "Automation pattern rules must ban silently ignoring/dropping command anomalies")
              (is (str/includes? body ":result/effect")
                  "Automation pattern rules must require :result/effect for external I/O processors")
              (is (str/includes? body ":result/checkpoint")
                  "Automation pattern rules must require :result/checkpoint for external I/O processors")
              (is (and (str/includes? body ":after")
                       (str/includes? body ":before")
                       (boolean (re-find #"(?i)idempoten" body)))
                  "Automation pattern rules must explain :after with idempotency keys and explicit :before trade-offs")
              (is (str/includes? body ":result/cas")
                  "Automation pattern rules must require disjoint defperiodic triggers guarded by :result/cas")
              (is (not (re-find #"(?i)emit(?:ting)?\s+zero\s+events\s+when\s+idle" body))
                  "SKILL.md must not mandate blanket 'emit zero events when idle' on defperiodic triggers")
              (when automation-section
                (let [automation-heading (or (first (str/split-lines automation-section)) "")]
                  (is (not (re-find #"(?i)external\s+api" automation-heading))
                      "Automation heading arrow must not force External API into the universal Automation pattern"))
                (is (str/includes? automation-section "emv/connection-grammar")
                    "Automation section must enforce emv/connection-grammar")
                (is (boolean (re-find #"(?i)read-model\s*(?:→|->)\s*query\s*(?:→|->)\s*todo-processor" automation-section))
                    "Automation section must require read-model -> query -> todo-processor")
                (is (and (str/includes? automation-section ":flow/illegal-connection")
                         (boolean (re-find #"(?i)read-model\s*(?:→|->)\s*todo-processor" automation-section))
                         (boolean (re-find #"(?i)event\s*(?:→|->)\s*todo-processor" automation-section)))
                    "Automation section must flag read-model -> todo-processor and event -> todo-processor as :flow/illegal-connection")
                (is (and (str/includes? automation-section "emv/intent-edges")
                         (str/includes? automation-section ":reads")
                         (str/includes? automation-section ":query")
                         (boolean (re-find #":subscribes|:topics" automation-section)))
                    "Automation section must explain emv/intent-edges :reads naming a To-Do :query vs :subscribes/:topics wake-up wiring")
                (is (and (boolean (re-find #"(?i)internal\s+workflow" automation-section))
                         (boolean (re-find #"(?i)(outbound\s+external|external\s+integration|external\s+api)" automation-section)))
                    "Automation section must cover both pure internal workflows and outbound external integrations")
                (is (str/includes? automation-section ":result/events")
                    "Automation section must document the pure {:result/events [...]} processor return shape")
                (is (and (str/includes? automation-section "::anom/busy")
                         (boolean (re-find #"(?i)(StorageFailureIsNotCheckpointSuccess|never\s+checkpoint\w*\s+.*:busy|not\s+checkpoint\w*\s+.*:busy)" automation-section)))
                    "Automation section must document internal command dispatch with ::anom/busy propagation and never checkpointing :busy / StorageFailureIsNotCheckpointSuccess")
                (is (and (str/includes? automation-section ":result/on-success")
                         (str/includes? automation-section ":result/on-failure"))
                    "Automation section must document :result/on-success and :result/on-failure on external I/O processors")
                (is (and (boolean (re-find #"(?i)(catch\s+Exception|swallow\w*\s+exceptions?)" automation-section))
                         (boolean (re-find #"(?i)(TodoFailed|:result/on-failure)" automation-section)))
                    "Automation section must explicitly forbid swallowing exceptions inside :result/effect hiding TodoFailed/:result/on-failure")
                (is (and (boolean (re-find #"(?i)stateless" automation-section))
                         (boolean (re-find #"\[tenant-id\s+tick\]" automation-section))
                         (boolean (re-find #"(?i)(periodic-task\.allium|TriggerHandler\.DeterministicPerFire)" automation-section)))
                    "Automation section must require pure stateless [tenant-id tick] defperiodic triggers per periodic-task.allium / TriggerHandler.DeterministicPerFire")
                (is (and (boolean (re-find #"(?i)coarse" automation-section))
                         (boolean (re-find #"(?i)(processor\w*.*`?\{\}`?|return(?:ing)?\s+`?\{\}`?\s+when\s+idle)" automation-section)))
                    "Automation section must default defperiodic to coarse cadences with :result/cas, letting processors return {} when idle")
                (is (and (boolean (re-find #"(?i)high-?frequency" automation-section))
                         (boolean (re-find #"(?i)(?:adr|docs/adr)" automation-section))
                         (boolean (re-find #"(?i)(webhook|translation|coarser)" automation-section)))
                    "Automation section must reserve ADR-backed idle-quiet guards strictly for high-frequency external polling while preferring webhooks/Translation or coarser intervals")))

            (testing "codifies the Translation pattern directly into internal Commands and documents two-step async ingestion"
              (is (some? translation-section)
                  "SKILL.md must include a Translation Pattern section")
              (is (boolean (re-find #"(?i)\btranslation\b" body))
                  "SKILL.md must cover the Translation pattern")
              (is (boolean (re-find #"(?i)(webhook|external\s+event|inbound\s+external)" body))
                  "Translation pattern rules must address inbound external webhooks/notifications")
              (is (boolean (re-find #"(?i)translat" body))
                  "Translation pattern rules must require translating inbound notifications into internal Commands/Events")
              (is (not (re-find #"(?i)external\s+event\s*/\s*webhook\s*(?:→|->)\s*read\s+model\s*(?:→|->)\s*translator" body))
                  "SKILL.md must not depict External Event/Webhook -> Read Model -> Translator")
              (when translation-section
                (is (boolean (re-find #"(?i)external\s+event\s*/\s*webhook\s*(?:→|->)\s*translator\s*(?:→|->)\s*command\s*(?:→|->)\s*internal\s+event" translation-section))
                    "Translation section must use External Event/Webhook -> Translator -> Command -> Internal Event")
                (is (and (boolean (re-find #"(?i)(external\s+systems?\s+(?:never|do\s+not|don't|cannot)\s+write\b.*read\s+model|never\s+write\s+.*external.*read\s+model)" translation-section))
                         (boolean (re-find #"(?i)read\s+models?\s+(?:only\s+)?(?:consume|project|read)\s+(?:only\s+)?internal\s+(?:domain\s+)?events" translation-section)))
                    "Translation section must state external systems never write into internal Read Models (Read Models only consume internal events)")
                (is (and (boolean (re-find #"(?i)(two-step|2-step|async\w*\s+ingestion)" translation-section))
                         (boolean (re-find #"(?i)webhook\s*(?:→|->)\s*command\s*(?:→|->)\s*raw\s*event" translation-section))
                         (boolean (re-find #"(?i)raw\s*event\s*(?:→|->)\s*read\s+model\s*(?:→|->)\s*query\s*(?:→|->)\s*(?:todo-?)?processor\s*(?:→|->)\s*command\s*(?:→|->)\s*domain\s*event" translation-section)))
                    "Translation section must document two-step async ingestion as Translation (Webhook -> Command -> RawEvent) + Automation (RawEvent -> Read Model -> Query -> Processor -> Command -> DomainEvent)")))

            (testing "codifies the 'What is left on disk after a shutdown?' rule distinguishing Event Store from disposable LMDB caches"
              (is (some? shutdown-section)
                  "SKILL.md must include a Section 5 shutdown durability section")
              (is (boolean (re-find #"(?i)what is left on disk after a shutdown\??" body))
                  "SKILL.md must state the 'What is left on disk after a shutdown?' rule")
              (is (boolean (re-find #"(?i)\batom\b" body))
                  "Shutdown rule must address mutable in-process atom state")
              (is (str/includes? body "docs/adr/")
                  "Shutdown rule must require explicit docs/adr/ justification for ephemeral atom exceptions")
              (when shutdown-section
                (is (and (boolean (re-find #"(?i)event\s+store" shutdown-section))
                         (str/includes? shutdown-section ":grain/todo-processor-checkpoint")
                         (boolean (re-find #"(?i)(sole\s+durable|source\s+of\s+truth)" shutdown-section)))
                    "Shutdown section must identify the Event Store (domain events + :grain/todo-processor-checkpoint) as the sole durable source of truth on disk")
                (is (and (boolean (re-find #"(?i)\blmdb\b" shutdown-section))
                         (boolean (re-find #"(?i)(disposable|wipeable|derived\s+cache)" shutdown-section))
                         (boolean (re-find #"(?i)rebuil[td]\b.*event\s+history" shutdown-section)))
                    "Shutdown section must distinguish disposable/wipeable LMDB read-model caches rebuilt from event history on restart")))

            (testing "includes concrete Do/Never guidance and an anti-pattern checklist covering core failure modes"
              (is (and (boolean (re-find #"(?i)\bdo\b" body))
                       (boolean (re-find #"(?i)\bnever\b" body)))
                  "SKILL.md must include concrete Do/Never rules")
              (is (boolean (re-find #"(?i)(anti-?pattern|checklist)" body))
                  "SKILL.md must include an anti-pattern checklist")
              (is (and (boolean (re-find #"(?i)overlapping\s+automation" body))
                       (boolean (re-find #"(?i)pre-commit\s+external\s+deletion" body))
                       (boolean (re-find #"(?i)hidden\s+mutable\s+`?atom`?" body)))
                  "Anti-pattern checklist must cover overlapping automation ownership, pre-commit external deletion, and hidden mutable atom state"))))))))

(deftest agents-md-event-modeling-invariants-section
  (let [agents-file (repo-file "AGENTS.md")
        content (read-if-exists agents-file)
        section (when content
                  (extract-h2-section content #"(?i)^##\s+Event Modeling invariants\b"))]
    (is (.exists agents-file) "AGENTS.md must exist")
    (is (some? section)
        "AGENTS.md must contain a '## Event Modeling invariants' section")
    (when section
      (is (str/includes? section ".agents/skills/event-modeling-patterns/SKILL.md")
          "AGENTS.md Event Modeling invariants section must link to .agents/skills/event-modeling-patterns/SKILL.md")
      (is (and (boolean (re-find #"(?i)(command\s*(?:→|->|calls?)\s*command|invoke\s+another\s+command|command-to-command)" section))
               (boolean (re-find #"(?i)(es/append|pre-commit|before\b.*commit|irreversible\s+external)" section)))
          "AGENTS.md must summarize Command invariants (no Command->Command, no raw es/append or pre-commit external side effects)")
      (is (boolean (re-find #"(?i)(defquery|read-only\s+quer|queries?\b.*read-only|no\s+write.*(?:query|get))" section))
          "AGENTS.md must summarize the read-only View/query invariant")
      (is (and (boolean (re-find #"(?i)(one\s+owning\s+processor|single\s+own|to-?do\s+read\s+model)" section))
               (str/includes? section ":reads #{}")
               (str/includes? section ":result/effect")
               (str/includes? section ":result/checkpoint")
               (str/includes? section ":result/cas"))
          "AGENTS.md must summarize Automation invariants (single owner, no :reads #{}, :result/effect, :result/checkpoint, :result/cas)")
      (is (and (boolean (re-find #"(?i)to-?do\s+:?query" section))
               (boolean (re-find #"(?i)read-model\s*(?:→|->)\s*query\s*(?:→|->)\s*todo-processor" section)))
          "AGENTS.md must cover To-Do Query (read-model -> query -> todo-processor / To-Do :query)")
      (is (and (str/includes? section ":result/events")
               (str/includes? section "::anom/busy")
               (boolean (re-find #"(?i)(swallow\w*\s+exceptions?|catch\s+exception|silent\w*\s+(?:catch|swallow))" section)))
          "AGENTS.md must cover Grain's 3 processor shapes (:result/events, internal dispatch with ::anom/busy propagation, and :result/effect without silent exception swallowing)")
      (is (and (boolean (re-find #"(?i)stateless" section))
               (boolean (re-find #"\[tenant-id\s+tick\]" section))
               (boolean (re-find #"(?i)coarse" section))
               (boolean (re-find #"(?i)high-?frequency" section))
               (boolean (re-find #"(?i)(?:adr|docs/adr)" section)))
          "AGENTS.md must specify pure stateless coarse-cadence defperiodic [tenant-id tick] with :result/cas by default and ADR-backed idle guards only for high-frequency polling")
      (is (not (re-find #"(?i)emit(?:ting)?\s+zero\s+events\s+when\s+idle" section))
          "AGENTS.md must not mandate blanket 'emit zero events when idle' on defperiodic triggers")
      (is (boolean (re-find #"(?i)(translat|webhook|inbound)" section))
          "AGENTS.md must summarize the Translation invariant for inbound external events/webhooks")
      (is (boolean (re-find #"(?i)external\s+event\s*/\s*webhook\s*(?:→|->)\s*translator\s*(?:→|->)\s*command\s*(?:→|->)\s*internal\s+event" section))
          "AGENTS.md must state External Event/Webhook -> Translator -> Command -> Internal Event")
      (is (not (re-find #"(?i)external\s+event\s*/\s*webhook\s*(?:→|->)\s*read\s+model\s*(?:→|->)\s*translator" section))
          "AGENTS.md must not depict External Event/Webhook -> Read Model -> Translator")
      (is (and (boolean (re-find #"(?i)\batom\b" section))
               (boolean (re-find #"(?i)(docs/adr/|shutdown|on disk)" section)))
          "AGENTS.md must summarize the on-disk/shutdown atom state invariant"))))

(deftest clear-grain-issues-stage-prompts-wire-event-modeling-patterns
  (let [prompts-file (repo-file ".agents/skills/clear-grain-issues/references/stage-prompts.md")
        content (read-if-exists prompts-file)]
    (is (.exists prompts-file)
        ".agents/skills/clear-grain-issues/references/stage-prompts.md must exist")
    (when content
      (let [stage-1 (extract-h2-section content #"(?i)^##\s+Stage 1:")
            stage-3 (extract-h2-section content #"(?i)^##\s+Stage 3:")
            stage-4 (extract-h2-section content #"(?i)^##\s+Stage 4:")]
        (testing "Stage 1 (spec-topology) loads event-modeling-patterns and audits topology before finalizing event_model.clj"
          (is (some? stage-1) "Stage 1 section must exist")
          (when stage-1
            (is (str/includes? stage-1 ".agents/skills/event-modeling-patterns/SKILL.md")
                "Stage 1 must require loading .agents/skills/event-modeling-patterns/SKILL.md")
            (is (str/includes? stage-1 "event-model-elicit")
                "Stage 1 must keep event-model-elicit alongside event-modeling-patterns")
            (is (and (boolean (re-find #"(?i)\bcommand\b" stage-1))
                     (boolean (re-find #"(?i)\bview\b" stage-1))
                     (boolean (re-find #"(?i)\bautomation\b" stage-1))
                     (boolean (re-find #"(?i)\btranslation\b" stage-1))
                     (boolean (re-find #"(?i)periodic" stage-1)))
                "Stage 1 must audit Command, View, Automation, Translation, and Periodic Task flows")
            (is (boolean (re-find #"(?i)to-?do\s+read\s+model" stage-1))
                "Stage 1 must audit single-owner To-Do Read Models")
            (is (boolean (re-find #"(?i)disjoint" stage-1))
                "Stage 1 must audit disjoint triggers/automations")
            (is (and (boolean (re-find #"(?i)command\s*(?:→|->|calls?)\s*command" stage-1))
                     (boolean (re-find #"(?i)(?:query|view)\s*(?:→|->|calls?)\s*command" stage-1)))
                "Stage 1 must audit for zero Command->Command and Query->Command arrows")
            (is (and (str/includes? stage-1 "emv/connection-grammar")
                     (boolean (re-find #"(?i)read-model\s*(?:→|->)\s*query\s*(?:→|->)\s*todo-processor" stage-1)))
                "Stage 1 must enforce emv/connection-grammar (read-model -> query -> todo-processor)")
            (is (and (boolean (re-find #"(?i)stateless" stage-1))
                     (boolean (re-find #"(?i)coarse" stage-1))
                     (str/includes? stage-1 ":result/cas")
                     (str/includes? stage-1 "defperiodic"))
                "Stage 1 must enforce stateless coarse-cadence :result/cas defperiodic triggers")))

        (testing "Stage 3 (implement) loads event-modeling-patterns alongside grain-service"
          (is (some? stage-3) "Stage 3 section must exist")
          (when stage-3
            (is (str/includes? stage-3 ".agents/skills/event-modeling-patterns/SKILL.md")
                "Stage 3 must require loading .agents/skills/event-modeling-patterns/SKILL.md")
            (is (str/includes? stage-3 "grain-service")
                "Stage 3 must keep grain-service alongside event-modeling-patterns")
            (is (and (str/includes? stage-3 "defquery")
                     (str/includes? stage-3 "defcommand")
                     (str/includes? stage-3 "defprocessor")
                     (str/includes? stage-3 ":result/effect")
                     (str/includes? stage-3 ":result/checkpoint")
                     (str/includes? stage-3 "defperiodic")
                     (str/includes? stage-3 ":result/cas"))
                "Stage 3 must enforce read-only defquery, pure defcommand, :result/effect + :result/checkpoint on defprocessor, and :result/cas on defperiodic")
            (is (and (str/includes? stage-3 ":result/events")
                     (str/includes? stage-3 "::anom/busy")
                     (boolean (re-find #"(?i)(silent\w*\s+(?:catch|swallow)|catch\s+exception|swallow\w*\s+exceptions?)" stage-3)))
                "Stage 3 must enforce all 3 processor shapes (pure :result/events, checked internal dispatch with ::anom/busy propagation, and :result/effect + :result/checkpoint without silent exception swallowing)")
            (is (and (boolean (re-find #"(?i)stateless" stage-3))
                     (boolean (re-find #"\[tenant-id\s+tick\]" stage-3))
                     (boolean (re-find #"(?i)coarse" stage-3)))
                "Stage 3 must enforce stateless coarse-cadence [tenant-id tick] :result/cas defperiodic triggers")
            (is (not (re-find #"(?i)emit(?:ting)?\s+zero\s+events\s+when\s+idle" stage-3))
                "Stage 3 must not mandate blanket 'emitting zero events when idle' on defperiodic triggers")))

        (testing "Stage 4 (validate-witness) adds event-modeling-patterns to both checklist and checks[] JSON schema"
          (is (some? stage-4) "Stage 4 section must exist")
          (when stage-4
            (let [[checklist-part schema-part] (str/split stage-4 #"### Output JSON Schema" 2)]
              (is (some? schema-part) "Stage 4 must include ### Output JSON Schema")
              (is (str/includes? checklist-part ".agents/skills/event-modeling-patterns/SKILL.md")
                  "Stage 4 checklist must reference .agents/skills/event-modeling-patterns/SKILL.md")
              (is (str/includes? checklist-part "event-modeling-patterns")
                  "Stage 4 checklist must include an explicit event-modeling-patterns check")
              (is (and (str/includes? checklist-part "topology_drift")
                       (str/includes? checklist-part "code_bug"))
                  "Stage 4 event-modeling-patterns check must fail with topology_drift or code_bug on violations")
              (is (and (str/includes? checklist-part "emv/connection-grammar")
                       (boolean (re-find #"(?i)read-model\s*(?:→|->)\s*query\s*(?:→|->)\s*todo-processor" checklist-part)))
                  "Stage 4 checklist must enforce emv/connection-grammar (read-model -> query -> todo-processor)")
              (is (and (str/includes? checklist-part ":result/events")
                       (str/includes? checklist-part "::anom/busy")
                       (boolean (re-find #"(?i)(silent\w*\s+(?:catch|swallow)|catch\s+exception|swallow\w*\s+exceptions?)" checklist-part)))
                  "Stage 4 checklist must enforce all 3 processor shapes (:result/events, ::anom/busy propagation, and :result/effect without silent exception swallowing)")
              (is (and (boolean (re-find #"(?i)stateless" checklist-part))
                       (boolean (re-find #"(?i)coarse" checklist-part))
                       (str/includes? checklist-part ":result/cas"))
                  "Stage 4 checklist must enforce stateless coarse-cadence :result/cas defperiodic triggers")
              (is (not (re-find #"(?i)emit(?:ting)?\s+zero\s+events\s+when\s+idle" checklist-part))
                  "Stage 4 checklist must not mandate blanket 'emitting zero events when idle' on defperiodic triggers")
              (is (boolean (re-find #"(?i)external\s+event\s*/\s*webhook\s*(?:→|->)\s*translator\s*(?:→|->)\s*command\s*(?:→|->)\s*internal\s+event" checklist-part))
                  "Stage 4 checklist must enforce External Event/Webhook -> Translator -> Command -> Internal Event")
              (when schema-part
                (is (boolean (re-find #"\"name\":\s*\"[^\"]*\bevent-modeling-patterns\b[^\"]*\"" schema-part))
                    "Stage 4 Output JSON Schema checks[].name enum must include event-modeling-patterns")))))))))

(deftest vendored-upstream-skills-stay-isolated-from-repo-event-modeling-patterns
  (let [upstream-skills ["grain"
                         "grain-command-handler"
                         "grain-event"
                         "grain-periodic-task"
                         "grain-query-handler"
                         "grain-read-model"
                         "grain-schema"
                         "grain-service"
                         "grain-todo-processor"
                         "grain-ui-component"
                         "grain-view"
                         "event-model"
                         "event-model-distill"
                         "event-model-elicit"
                         "event-model-propagate"
                         "event-model-tend"
                         "event-model-weed"
                         "allium"
                         "distill"
                         "elicit"
                         "tend"
                         "propagate"
                         "weed"
                         "witness"]]
    (doseq [skill upstream-skills]
      (let [skill-dir (repo-file (str ".agents/skills/" skill))
            skill-file (io/file skill-dir "SKILL.md")]
        (is (.exists skill-file)
            (str "Vendored upstream skill must remain intact: " skill))
        (doseq [file (filter #(.isFile %) (file-seq skill-dir))]
          (is (not (str/includes? (slurp file) "event-modeling-patterns"))
              (str "Vendored upstream skill file must not be edited with repo-local event-modeling-patterns: "
                   (.getPath file))))))))

(deftest event-modeling-lint
  (testing "Babashka unit test suite for scripts/lint_event_modeling.bb passes"
    (let [{:keys [exit out err]} (command "." "bb" "scripts/tests/lint_event_modeling_test.bb")]
      (is (zero? exit) (str out err))))
  (testing "pre-commit hook blocks staged Event Modeling violations"
    (with-repository
      (fn [repo]
        (let [path "components/status-service/src/app/status_service/core/queries.clj"
              invalid (str "(ns app.status-service.core.queries\n"
                           "  (:require [ai.obney.grain.command-processor-v2.interface :as cp]\n"
                           "            [ai.obney.grain.query-processor.interface :refer [defquery]]))\n"
                           "(defquery :status bad-page [ctx] (cp/process-command ctx))\n")
              valid (str "(ns app.status-service.core.queries\n"
                         "  (:require [ai.obney.grain.query-processor.interface :refer [defquery]]))\n"
                         "(defquery :status good-page [_ctx] {:ok true})\n")]
          (write-file repo "components/status-service/src/app/status_service/interface/schemas.clj"
                      "(ns app.status-service.interface.schemas)\n")
          (write-file repo path invalid)
          (checked repo "git" "add" "components/status-service")
          (let [[exit report] (commit-result repo)]
            (is (pos? exit) report)
            (is (str/includes? report ":view/command-in-query") report)
            (is (str/includes? report ".agents/skills/event-modeling-patterns/SKILL.md") report))
          (write-file repo path valid)
          (checked repo "git" "add" path)
          (is (zero? (first (commit-result repo)))))))))
