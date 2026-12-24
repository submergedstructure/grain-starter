#!/usr/bin/env bb

(ns gh-ownership
  "Manage Grain orchestrator task ownership markers on GitHub issues in the current repository.
   Uses standard `gh` CLI by default (set GRAIN_GH_CLI=gh-axi to use gh-axi as a drop-in wrapper).

   Usage:
     bb gh_ownership.bb frontier [--repo OWNER/REPO] [--label LABEL] [--allow-upstream]
     bb gh_ownership.bb inspect ISSUE [--repo OWNER/REPO] [--allow-upstream]
     bb gh_ownership.bb claim ISSUE --task-id ID --stage STAGE [--branch BRANCH] [--orchestrator ID] [--force] [--repo OWNER/REPO] [--allow-upstream]
     bb gh_ownership.bb handoff ISSUE --from-task OLD --to-task NEW --stage STAGE [--branch BRANCH] [--orchestrator ID] [--repo OWNER/REPO] [--allow-upstream]
     bb gh_ownership.bb release ISSUE [--expected-task-id ID] [--comment TEXT] [--repo OWNER/REPO] [--allow-upstream]
     bb gh_ownership.bb self-test"
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.time Instant]))

(def protected-upstream-repo "ObneyAI/grain-starter")
(def default-label "grain:feature")
(def json-line-prefix "JSON:")
(def start-marker "<!-- grain-orchestrator:start -->")
(def end-marker "<!-- grain-orchestrator:end -->")
(def claim-prefix "<!-- grain-orchestrator:claim ")
(def claim-suffix " -->")

(def block-pattern
  (re-pattern
    (str "(?s)\\n*"
         (java.util.regex.Pattern/quote start-marker)
         ".*?"
         (java.util.regex.Pattern/quote end-marker)
         "\\s*")))

(def claim-json-pattern
  (re-pattern
    (str (java.util.regex.Pattern/quote claim-prefix)
         "(\\{[^\\n]*\\})"
         (java.util.regex.Pattern/quote claim-suffix))))

(defn gh-bin
  "Return the GitHub CLI binary name (defaults to `gh`; honours GRAIN_GH_CLI)."
  []
  (let [configured (System/getenv "GRAIN_GH_CLI")]
    (if (and (string? configured) (not (str/blank? configured)))
      (str/trim configured)
      "gh")))

(defn gh-axi?
  "Return true when the active GitHub CLI binary is gh-axi."
  [bin]
  (let [base (fs/file-name bin)]
    (or (= "gh-axi" base) (str/starts-with? (str base) "gh-axi"))))

(defn parse-github-remote
  "Extract OWNER/REPO from an SSH or HTTPS GitHub remote URL, or return nil."
  [raw-url]
  (when (and (string? raw-url) (not (str/blank? raw-url)))
    (let [trimmed (str/trim raw-url)]
      (when-let [[_ owner repo]
                 (or (re-matches #"(?:ssh://)?git@github\.com[:/]([A-Za-z0-9._-]+)/([A-Za-z0-9._-]+?)(?:\.git)?/?" trimmed)
                     (re-matches #"https?://(?:[^@]+@)?github\.com/([A-Za-z0-9._-]+)/([A-Za-z0-9._-]+?)(?:\.git)?/?" trimmed))]
        (str owner "/" repo)))))

(defn detect-repo!
  "Auto-detect OWNER/REPO via `gh repo view` or `git remote get-url origin`."
  []
  (let [bin (gh-bin)
        gh-res (process/shell {:out :string :err :string :continue true}
                              bin "repo" "view" "--json" "nameWithOwner" "-q" ".nameWithOwner")]
    (if (and (zero? (:exit gh-res))
             (not (str/blank? (:out gh-res)))
             (re-matches #"[A-Za-z0-9._-]+/[A-Za-z0-9._-]+" (str/trim (:out gh-res))))
      (str/trim (:out gh-res))
      (let [git-res (process/shell {:out :string :err :string :continue true}
                                   "git" "remote" "get-url" "origin")
            parsed (when (zero? (:exit git-res))
                     (parse-github-remote (:out git-res)))]
        (if parsed
          parsed
          (throw (ex-info "Could not auto-detect GitHub repository. Pass --repo OWNER/REPO."
                          {:gh-err (str/trim (or (:err gh-res) ""))
                           :git-err (str/trim (or (:err git-res) ""))})))))))

(defn validate-repo!
  "Ensure OWNER/REPO is well-formed and guard against writing to the upstream template repo by accident."
  [repo {:keys [allow-upstream]}]
  (when-not (and (string? repo) (re-matches #"[A-Za-z0-9._-]+/[A-Za-z0-9._-]+" repo))
    (throw (ex-info (str "Invalid repository identifier: " (pr-str repo) " (expected OWNER/REPO).")
                    {:repo repo})))
  (when (and (not allow-upstream)
             (= (str/lower-case protected-upstream-repo) (str/lower-case repo)))
    (throw (ex-info (str "Refusing to target upstream template repository " repo
                         ". Pass --allow-upstream only if you intentionally own it.")
                    {:repo repo :protected protected-upstream-repo}))))

(defn resolve-repo!
  "Resolve and validate the target OWNER/REPO from explicit --repo or dynamic detection."
  [{:keys [repo] :as opts}]
  (let [resolved (if (and (string? repo) (not (str/blank? repo)))
                   (str/trim repo)
                   (detect-repo!))]
    (validate-repo! resolved opts)
    resolved))

(defn validate-no-double-dash!
  "Ensure HTML comment delimiters cannot be corrupted by '--' inside claim values."
  [claim-map]
  (doseq [[k v] claim-map]
    (when (and (string? v) (str/includes? v "--"))
      (throw (ex-info (str "Claim field " (name k) " must not contain '--' (breaks HTML comments).")
                      {:field k :value v})))))

(defn parse-claim
  "Extract the claim map from an issue body, or return nil if unclaimed."
  [body]
  (when (string? body)
    (when-let [block (re-find block-pattern body)]
      (when-let [[_ raw-json] (re-find claim-json-pattern block)]
        (json/parse-string raw-json true)))))

(defn strip-claim-block
  "Remove any trailing grain-orchestrator ownership block while preserving the original brief."
  [body]
  (let [cleaned (str/replace (or body "") block-pattern "")]
    (str/trimr cleaned)))

(defn format-claim-block
  "Render the canonical delimited trailing ownership block."
  [{:keys [task_id stage branch orchestrator_thread claimed_at] :as claim}]
  (validate-no-double-dash! claim)
  (let [payload (cond-> {:task_id task_id
                         :stage stage
                         :claimed_at claimed_at}
                  (and branch (not (str/blank? branch))) (assoc :branch branch)
                  (and orchestrator_thread (not (str/blank? orchestrator_thread)))
                  (assoc :orchestrator_thread orchestrator_thread))
        json-line (json/generate-string payload)
        details (str/join ", "
                          (remove nil?
                                  [(str "`" stage "`")
                                   (when (and branch (not (str/blank? branch)))
                                     (str "branch `" branch "`"))]))]
    (str start-marker "\n"
         claim-prefix json-line claim-suffix "\n"
         "> **In progress (automated):** Claimed by task `" task_id "` (" details ").\n"
         end-marker)))

(defn attach-claim-block
  "Return body with the canonical ownership block appended cleanly at the end."
  [body claim]
  (let [base (strip-claim-block body)
        block (format-claim-block claim)]
    (if (str/blank? base)
      (str block "\n")
      (str base "\n\n" block "\n"))))

(defn run-gh!
  "Run a GitHub CLI command (`gh` by default, or `GRAIN_GH_CLI`) and return stdout."
  [& args]
  (let [bin (gh-bin)
        {:keys [exit out err]} (apply process/shell {:out :string :err :string :continue true}
                                      bin args)]
    (when-not (zero? exit)
      (throw (ex-info (str bin " failed: " (str/trim (or err out "")))
                      {:bin bin :args args :exit exit :stderr err :stdout out})))
    out))

(defn api-args
  "Build `gh api` arguments, adding `--full` only when running through `gh-axi`."
  [endpoint & extra]
  (concat ["api" endpoint]
          (when (gh-axi? (gh-bin)) ["--full"])
          extra))

(defn parse-prefixed-json-lines
  "Parse newline-delimited JSON objects emitted via `gh api --jq` with a leading JSON: prefix."
  [raw]
  (->> (str/split-lines (or raw ""))
       (remove str/blank?)
       (mapv (fn [line]
               (when-not (str/starts-with? line json-line-prefix)
                 (throw (ex-info "Unexpected non-JSON line from gh api"
                                 {:line (subs line 0 (min 120 (count line)))})))
               (json/parse-string (subs line (count json-line-prefix)) true)))))

(defn parse-prefixed-json
  "Parse a single JSON object emitted via `gh api --jq '\"JSON:\" + (@json)'`."
  [raw]
  (let [items (parse-prefixed-json-lines raw)]
    (when (not= 1 (count items))
      (throw (ex-info (str "Expected exactly 1 JSON object from gh api, got " (count items))
                      {:count (count items)})))
    (first items)))

(defn url-encode
  "Percent-encode a query parameter value."
  [s]
  (-> (java.net.URLEncoder/encode (str s) "UTF-8")
      (str/replace "+" "%20")))

(defn fetch-issue-json
  "Fetch a single GitHub issue via REST API so body and dependency summary are exact."
  [repo issue-num opts]
  (validate-repo! repo opts)
  (let [raw (apply run-gh! (api-args (str "/repos/" repo "/issues/" issue-num)
                                     "--jq" "\"JSON:\" + (@json)"))]
    (parse-prefixed-json raw)))

(defn update-issue-body!
  "Write an updated issue body via a temporary file and `gh issue edit`."
  [repo issue-num new-body opts]
  (validate-repo! repo opts)
  (let [tmp (fs/create-temp-file {:prefix "grain-claim-" :suffix ".md"})]
    (try
      (spit (fs/file tmp) new-body)
      (run-gh! "issue" "edit" (str issue-num) "-R" repo "--body-file" (str tmp))
      (finally
        (fs/delete-if-exists tmp)))))

(defn post-issue-comment!
  "Post an audit comment on a GitHub issue via `gh issue comment`."
  [repo issue-num text opts]
  (validate-repo! repo opts)
  (let [tmp (fs/create-temp-file {:prefix "grain-comment-" :suffix ".md"})]
    (try
      (spit (fs/file tmp) text)
      (run-gh! "issue" "comment" (str issue-num) "-R" repo "--body-file" (str tmp))
      (finally
        (fs/delete-if-exists tmp)))))

(defn summarize-issue
  "Build a compact frontier record from a raw GitHub REST issue map."
  [issue]
  (let [claim (parse-claim (:body issue))
        deps (:issue_dependencies_summary issue)
        blocked-by (or (:blocked_by deps) 0)
        blocking (or (:blocking deps) 0)]
    {:number (:number issue)
     :title (:title issue)
     :url (:html_url issue)
     :labels (mapv :name (:labels issue))
     :blocked_by blocked-by
     :blocking blocking
     :claim claim}))

(defn cmd-frontier
  "Query open issues with the target label and partition into unblocked_unclaimed, claimed, and blocked."
  [{:keys [label] :as opts}]
  (let [repo (resolve-repo! opts)
        endpoint (str "/repos/" repo "/issues?state=open"
                      (when-not (str/blank? label)
                        (str "&labels=" (url-encode label)))
                      "&per_page=100")
        raw (apply run-gh! (api-args endpoint "--paginate" "--jq" ".[] | \"JSON:\" + (@json)"))
        issues (->> (parse-prefixed-json-lines raw)
                    (remove :pull_request)
                    (map summarize-issue)
                    (sort-by :number)
                    vec)
        unblocked-unclaimed (filterv #(and (zero? (:blocked_by %)) (nil? (:claim %))) issues)
        claimed (filterv #(some? (:claim %)) issues)
        blocked (filterv #(and (pos? (:blocked_by %)) (nil? (:claim %))) issues)]
    (println (json/generate-string
               {:repo repo
                :label label
                :total_open (count issues)
                :unblocked_unclaimed unblocked-unclaimed
                :claimed claimed
                :blocked blocked}
               {:pretty true}))))

(defn cmd-inspect
  "Inspect a single issue's dependency count and current claim state."
  [issue-num opts]
  (let [repo (resolve-repo! opts)
        issue (fetch-issue-json repo issue-num opts)]
    (println (json/generate-string (summarize-issue issue) {:pretty true}))))

(defn cmd-claim
  "Claim an unclaimed issue (or force-reclaim) with the active task_id and stage."
  [issue-num {:keys [task-id stage branch orchestrator force] :as opts}]
  (when (or (str/blank? task-id) (str/blank? stage))
    (throw (ex-info "claim requires --task-id and --stage" {})))
  (let [repo (resolve-repo! opts)
        issue (fetch-issue-json repo issue-num opts)
        existing (parse-claim (:body issue))]
    (when (not= "open" (:state issue))
      (throw (ex-info (str "Issue #" issue-num " is not open (state: " (:state issue) ").")
                      {:issue issue-num :state (:state issue)})))
    (when (and existing (not force) (not= (:task_id existing) task-id))
      (throw (ex-info (str "Issue #" issue-num " is already claimed by task " (:task_id existing)
                           " (stage " (:stage existing) "). Pass --force only after confirming the task is dead.")
                      {:issue issue-num :existing existing})))
    (let [claim {:task_id task-id
                 :stage stage
                 :branch branch
                 :orchestrator_thread orchestrator
                 :claimed_at (str (Instant/now))}
          updated (attach-claim-block (:body issue) claim)]
      (update-issue-body! repo issue-num updated opts)
      (println (json/generate-string {:status "claimed" :repo repo :issue issue-num :claim claim} {:pretty true})))))

(defn cmd-handoff
  "Transition an existing claim atomically from one task_id/stage to the next."
  [issue-num {:keys [from-task to-task stage branch orchestrator] :as opts}]
  (when (or (str/blank? from-task) (str/blank? to-task) (str/blank? stage))
    (throw (ex-info "handoff requires --from-task, --to-task, and --stage" {})))
  (let [repo (resolve-repo! opts)
        issue (fetch-issue-json repo issue-num opts)
        existing (parse-claim (:body issue))]
    (when (nil? existing)
      (throw (ex-info (str "Issue #" issue-num " is currently unclaimed; cannot handoff from " from-task ".")
                      {:issue issue-num})))
    (when (not= (:task_id existing) from-task)
      (throw (ex-info (str "Ownership mismatch on issue #" issue-num ": expected " from-task
                           " but found " (:task_id existing) ".")
                      {:issue issue-num :expected from-task :actual (:task_id existing)})))
    (let [claim {:task_id to-task
                 :stage stage
                 :branch (or branch (:branch existing))
                 :orchestrator_thread (or orchestrator (:orchestrator_thread existing))
                 :claimed_at (str (Instant/now))}
          updated (attach-claim-block (:body issue) claim)]
      (update-issue-body! repo issue-num updated opts)
      (println (json/generate-string {:status "handed_off" :repo repo :issue issue-num :from from-task :claim claim}
                                     {:pretty true})))))

(defn cmd-release
  "Release ownership by stripping the delimited block and optionally posting an audit comment."
  [issue-num {:keys [expected-task-id comment] :as opts}]
  (let [repo (resolve-repo! opts)
        issue (fetch-issue-json repo issue-num opts)
        existing (parse-claim (:body issue))]
    (when (and expected-task-id existing (not= (:task_id existing) expected-task-id))
      (throw (ex-info (str "Ownership mismatch on issue #" issue-num ": expected " expected-task-id
                           " but found " (:task_id existing) ".")
                      {:issue issue-num :expected expected-task-id :actual (:task_id existing)})))
    (let [cleaned (str (strip-claim-block (:body issue)) "\n")]
      (when (some? existing)
        (update-issue-body! repo issue-num cleaned opts))
      (when (and comment (not (str/blank? comment)))
        (post-issue-comment! repo issue-num comment opts))
      (println (json/generate-string
                 {:status (if existing "released" "already_unclaimed")
                  :repo repo
                  :issue issue-num
                  :released_claim existing}
                 {:pretty true})))))

(defn cmd-self-test
  "Verify claim formatting, parsing, round-trip stripping, remote parsing, upstream guard, and double-dash validation offline."
  []
  (let [brief "## Outcome & User Value\n\nDeliver something useful.\n\n## Next Step in Grain\n\nRun grain."
        claim-1 {:task_id "task:abc123"
                 :stage "spec-topology"
                 :branch "feat/issue-42"
                 :orchestrator_thread "session-1"
                 :claimed_at "2026-12-20T07:30:00Z"}
        with-claim (attach-claim-block brief claim-1)
        parsed-1 (parse-claim with-claim)
        claim-2 (assoc claim-1 :task_id "task:def456" :stage "implement")
        updated (attach-claim-block with-claim claim-2)
        parsed-2 (parse-claim updated)
        stripped (strip-claim-block updated)
        bad-rejected? (try
                        (attach-claim-block brief (assoc claim-1 :branch "bad--branch"))
                        false
                        (catch clojure.lang.ExceptionInfo _ true))
        upstream-rejected? (try
                             (validate-repo! "ObneyAI/grain-starter" {})
                             false
                             (catch clojure.lang.ExceptionInfo _ true))
        custom-repo-ok? (nil? (validate-repo! "acme-org/my-app" {}))
        ssh-parsed (parse-github-remote "git@github.com:acme-org/my-app.git")
        https-parsed (parse-github-remote "https://github.com/acme-org/my-app.git")
        parsed-single (parse-prefixed-json "JSON:{\"number\":42,\"state\":\"open\"}\n")
        parsed-multi (parse-prefixed-json-lines
                       "JSON:{\"number\":1}\n\nJSON:{\"number\":2}\n")
        parsed-empty (parse-prefixed-json-lines "\n")
        non-json-rejected? (try
                             (parse-prefixed-json-lines "[1]:\n  - number: 42\n")
                             false
                             (catch clojure.lang.ExceptionInfo _ true))]
    (assert (= claim-1 parsed-1) (str "Expected round-trip claim-1, got " parsed-1))
    (assert (= claim-2 parsed-2) (str "Expected round-trip claim-2, got " parsed-2))
    (assert (= brief stripped) (str "Expected exact brief restore, got " (pr-str stripped)))
    (assert (nil? (parse-claim brief)) "Expected unclaimed brief to parse as nil")
    (assert bad-rejected? "Expected '--' in claim value to be rejected")
    (assert upstream-rejected? "Expected ObneyAI/grain-starter upstream repo to be guarded by default")
    (assert custom-repo-ok? "Expected arbitrary valid OWNER/REPO to be accepted")
    (assert (= "acme-org/my-app" ssh-parsed) (str "Expected SSH remote parse, got " ssh-parsed))
    (assert (= "acme-org/my-app" https-parsed) (str "Expected HTTPS remote parse, got " https-parsed))
    (assert (= {:number 42 :state "open"} parsed-single) "Expected single prefixed JSON object to parse")
    (assert (= [{:number 1} {:number 2}] parsed-multi) "Expected paginated prefixed JSON lines to parse")
    (assert (= [] parsed-empty) "Expected empty output to parse as empty vector")
    (assert non-json-rejected? "Expected unprefixed output to be rejected")
    (println "OK: gh_ownership.bb self-test passed (13/13 assertions).")))

(defn parse-flags
  "Parse --flag value and boolean flags into a map."
  [args]
  (loop [remaining args
         opts {:repo nil :label default-label :allow-upstream false}]
    (if (empty? remaining)
      opts
      (let [[flag & more] remaining]
        (case flag
          "--force" (recur more (assoc opts :force true))
          "--allow-upstream" (recur more (assoc opts :allow-upstream true))
          "--repo" (recur (rest more) (assoc opts :repo (first more)))
          "--label" (recur (rest more) (assoc opts :label (first more)))
          "--task-id" (recur (rest more) (assoc opts :task-id (first more)))
          "--stage" (recur (rest more) (assoc opts :stage (first more)))
          "--branch" (recur (rest more) (assoc opts :branch (first more)))
          "--orchestrator" (recur (rest more) (assoc opts :orchestrator (first more)))
          "--from-task" (recur (rest more) (assoc opts :from-task (first more)))
          "--to-task" (recur (rest more) (assoc opts :to-task (first more)))
          "--expected-task-id" (recur (rest more) (assoc opts :expected-task-id (first more)))
          "--comment" (recur (rest more) (assoc opts :comment (first more)))
          (throw (ex-info (str "Unknown flag: " flag) {:flag flag})))))))

(defn parse-issue-number
  "Parse a positive integer issue number from CLI input."
  [raw]
  (when-not (and raw (re-matches #"[0-9]+" raw))
    (throw (ex-info (str "Invalid issue number: " raw) {:raw raw})))
  (Long/parseLong raw))

(defn -main [& args]
  (try
    (let [[cmd & rest-args] args]
      (case cmd
        "frontier" (cmd-frontier (parse-flags rest-args))
        "inspect" (cmd-inspect (parse-issue-number (first rest-args)) (parse-flags (rest rest-args)))
        "claim" (cmd-claim (parse-issue-number (first rest-args)) (parse-flags (rest rest-args)))
        "handoff" (cmd-handoff (parse-issue-number (first rest-args)) (parse-flags (rest rest-args)))
        "release" (cmd-release (parse-issue-number (first rest-args)) (parse-flags (rest rest-args)))
        "self-test" (cmd-self-test)
        (throw (ex-info "Usage: gh_ownership.bb <frontier|inspect|claim|handoff|release|self-test> ..." {:cmd cmd})))
      0)
    (catch Exception e
      (binding [*out* *err*]
        (println "FAIL:" (ex-message e)))
      1)))

(when (= *file* (System/getProperty "babashka.file"))
  (System/exit (apply -main *command-line-args*)))
