(ns app.clojure-libraries-skill-test
  "Tests verifying the clojure-libraries discovery skill, cross-wiring across
   AGENTS.md and Grain/Clojure workflow skills, and scripts/lint_clojure_libraries.bb."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]])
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

(defn- write-fixture-file [root relative-path content]
  (let [file (io/file root relative-path)]
    (io/make-parents file)
    (spit file content)
    file))

(defn- with-temp-workspace [f]
  (let [dir (.toFile (Files/createTempDirectory "grain-clj-libs-lint-"
                                                (make-array FileAttribute 0)))]
    (try
      (f dir)
      (finally
        (doseq [file (reverse (file-seq dir))]
          (io/delete-file file true))))))

(defn- run-lint-in [dir]
  (sh/sh "bb" (str (repo-file "scripts/lint_clojure_libraries.bb")) :dir dir))

;; --- Skill & Cross-Wiring Contracts ---

(deftest clojure-libraries-skill-and-references-exist
  (let [skill (slurp (repo-file ".agents/skills/clojure-libraries/SKILL.md"))
        jvm-ref (slurp (repo-file ".agents/skills/clojure-libraries/references/jvm-clojure.md"))
        cljs-ref (slurp (repo-file ".agents/skills/clojure-libraries/references/clojurescript.md"))
        script (repo-file ".agents/skills/clojure-libraries/scripts/search_clojars.bb")]
    (is (str/includes? skill "name: clojure-libraries"))
    (is (str/includes? skill ":import"))
    (is (str/includes? skill "js/*"))
    (is (str/includes? skill "lint_clojure_libraries.bb"))
    (is (str/includes? jvm-ref "hato/hato"))
    (is (str/includes? jvm-ref "buddy/buddy-core"))
    (is (str/includes? jvm-ref "ring/ring-codec"))
    (is (str/includes? cljs-ref "shadow-cljs"))
    (is (str/includes? cljs-ref "lambdaisland/uri"))
    (is (.exists script))))

(deftest clojure-libraries-cross-wired-into-workflow-and-lints
  (let [agents (slurp (repo-file "AGENTS.md"))
        grain-service (slurp (repo-file ".agents/skills/grain-service/SKILL.md"))
        clj-style (slurp (repo-file ".agents/skills/clj-style/SKILL.md"))
        style-guide (slurp (repo-file ".agents/skills/clj-style/references/style-guide.md"))
        stage-prompts (slurp (repo-file ".agents/skills/clear-grain-issues/references/stage-prompts.md"))
        lint-sh (slurp (repo-file "scripts/lint.sh"))]
    (is (str/includes? agents ".agents/skills/clojure-libraries/SKILL.md"))
    (is (str/includes? agents "scripts/lint_clojure_libraries.bb"))
    (is (str/includes? grain-service "../clojure-libraries/SKILL.md"))
    (is (str/includes? clj-style "../clojure-libraries/SKILL.md"))
    (is (str/includes? clj-style "scripts/lint_clojure_libraries.bb"))
    (is (str/includes? style-guide "../../clojure-libraries/SKILL.md"))
    (is (str/includes? stage-prompts ".agents/skills/clojure-libraries/SKILL.md"))
    (is (str/includes? stage-prompts "scripts/lint_clojure_libraries.bb"))
    (is (str/includes? lint-sh "scripts/lint_clojure_libraries.bb"))))

;; --- Lint Enforcement Behavior ---

(deftest lint-rejects-new-replaceable-java-imports-and-qualified-calls
  (with-temp-workspace
    (fn [dir]
      (write-fixture-file
       dir "components/sample/src/app/sample/client.clj"
       "(ns app.sample.client\n  (:import [java.net.http HttpClient]\n           [java.net URLEncoder]\n           [java.security MessageDigest]))\n\n(defn encode [s]\n  (java.util.Base64/getEncoder))\n")
      (write-fixture-file
       dir "components/sample/test/app/sample/client_test.clj"
       "(ns app.sample.client-test\n  (:import [com.sun.net.httpserver HttpServer]))\n")
      (let [{:keys [exit out]} (run-lint-in dir)]
        (is (= 1 exit) out)
        (is (str/includes? out "java.net.http.HttpClient"))
        (is (str/includes? out "java.net.URLEncoder"))
        (is (str/includes? out "java.security.MessageDigest"))
        (is (str/includes? out "java.util.Base64"))
        (is (str/includes? out "com.sun.net.httpserver.HttpServer"))
        (is (str/includes? out ".agents/skills/clojure-libraries/SKILL.md"))))))

(deftest lint-allows-permitted-java-interop-and-quoted-or-string-mentions
  (with-temp-workspace
    (fn [dir]
      (write-fixture-file
       dir "components/sample/src/app/sample/core.clj"
       "(ns app.sample.core\n  (:import [java.nio.file Files]\n           [java.text Normalizer Normalizer$Form]\n           [java.time Instant]\n           [java.util Locale]\n           [java.util.logging Logger]))\n\n(def doc-note \"Mentioning java.net.http.HttpClient in a string is fine.\")\n(def quoted-example '(java.net.URLEncoder/encode \"x\"))\n")
      (write-fixture-file
       dir "deps.edn"
       "{:deps {hato/hato {:mvn/version \"1.0.0\"}\n        buddy/buddy-core {:mvn/version \"1.11.423\"}\n        ring/ring-codec {:mvn/version \"1.2.0\"}}}\n")
      (let [{:keys [exit out]} (run-lint-in dir)]
        (is (= 0 exit) out)
        (is (str/includes? out "OK: Clojure library policy satisfied"))))))

(deftest lint-rejects-babashka-dependencies-in-jvm-deps-edn
  (with-temp-workspace
    (fn [dir]
      (write-fixture-file
       dir "deps.edn"
       "{:aliases {:dev {:extra-deps {babashka/http-client {:mvn/version \"0.4.23\"}}}}}\n")
      (write-fixture-file
       dir "components/sample/deps.edn"
       "{:paths [\"src\"]\n :deps {babashka/fs {:mvn/version \"0.5.25\"}\n        org.babashka/process {:mvn/version \"0.6.23\"}}}\n")
      (let [{:keys [exit out]} (run-lint-in dir)]
        (is (= 1 exit) out)
        (is (str/includes? out "babashka/http-client"))
        (is (str/includes? out "babashka/fs"))
        (is (str/includes? out "org.babashka/process"))
        (is (str/includes? out "not permitted in JVM deps.edn"))))))
