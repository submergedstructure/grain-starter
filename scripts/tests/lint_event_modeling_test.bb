#!/usr/bin/env bb

(ns lint-event-modeling-test
  "Deterministic unit and contract tests for scripts/lint_event_modeling.bb."
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]])
  (:import [java.util.regex Pattern]))

;; --- Test Helpers ---

(def repo-root
  (str (fs/canonicalize (fs/path (fs/parent *file*) ".." ".."))))

(def lint-script
  (str (fs/path repo-root "scripts" "lint_event_modeling.bb")))

(def skill-reference
  ".agents/skills/event-modeling-patterns/SKILL.md")

(defn run-lint
  "Invoke scripts/lint_event_modeling.bb in dir with extra CLI args."
  [dir & args]
  (let [res (apply process/shell
                   {:dir (str dir)
                    :out :string
                    :err :string
                    :continue true}
                   "bb"
                   lint-script
                   args)]
    (assoc res :output (str (:out res) (:err res)))))

(defn with-fixture
  "Create a temporary repository tree with files and an optional EDN allowlist, then run f."
  [files allowlist f]
  (let [tmp-root (fs/create-temp-dir {:prefix "grain-em-lint-"})
        repo-dir (fs/path tmp-root "repo")
        allowlist-file (when (some? allowlist)
                         (str (fs/path tmp-root "allowlist.edn")))]
    (try
      (fs/create-dirs (fs/path repo-dir "components"))
      (doseq [[rel-path content] files]
        (let [target (fs/path repo-dir rel-path)]
          (fs/create-dirs (fs/parent target))
          (spit (str target) content)))
      (when allowlist-file
        (spit allowlist-file (pr-str allowlist)))
      (f repo-dir allowlist-file)
      (finally
        (fs/delete-tree tmp-root)))))

(defn lint-fixture
  "Run scripts/lint_event_modeling.bb against a synthetic fixture tree."
  ([files]
   (lint-fixture files [] []))
  ([files allowlist]
   (lint-fixture files allowlist []))
  ([files allowlist extra-args]
   (with-fixture
     files
     allowlist
     (fn [repo-dir allowlist-file]
       (apply run-lint
              repo-dir
              (concat (when allowlist-file ["--allowlist-file" allowlist-file])
                      extra-args))))))

(defn assert-rule-violation
  "Assert non-zero exit and diagnostic citing rule, file:row:col, and SKILL.md."
  [result rule file-path]
  (let [output (:output result)
        loc-pattern (re-pattern (str (Pattern/quote file-path) ":\\d+:\\d+:"))]
    (is (pos? (:exit result)) (str "Expected failure for " rule " but exited 0:\n" output))
    (is (str/includes? output (str rule))
        (str "Expected rule " rule " in output:\n" output))
    (is (some? (re-find loc-pattern output))
        (str "Expected file:row:col for " file-path " in output:\n" output))
    (is (str/includes? output skill-reference)
        (str "Expected skill reference " skill-reference " in output:\n" output))))

(defn assert-clean
  "Assert zero exit code with diagnostic output on failure."
  [result label]
  (is (zero? (:exit result))
      (str "Expected clean pass for " label " but failed:\n" (:output result))))

(defn assert-external-io-violation
  "Assert :automation/processor-imperative-bare-return with external I/O diagnostic text."
  [result file-path]
  (assert-rule-violation result :automation/processor-imperative-bare-return file-path)
  (is (boolean (re-find #"(?i)external\s+i/o" (:output result)))
      (str "Expected external I/O diagnostic text in output:\n" (:output result))))

(defn assert-todo-query-empty-reads-violation
  "Assert :automation/processor-empty-reads citing To-Do Query and read-model -> query -> todo-processor."
  [result file-path]
  (assert-rule-violation result :automation/processor-empty-reads file-path)
  (is (boolean (re-find #"(?i)to-?do\s+query" (:output result)))
      (str "Expected To-Do Query diagnostic text in output:\n" (:output result)))
  (is (str/includes? (:output result) "read-model -> query -> todo-processor")
      (str "Expected 'read-model -> query -> todo-processor' in output:\n" (:output result))))

;; --- Rule 1 View Command In Query ---

(deftest view-command-in-query-rule
  (let [path "components/demo-service/src/app/demo_service/core/queries.clj"]
    (testing "rejects cp/process-command inside defquery"
      (let [src (str "(ns app.demo-service.core.queries\n"
                     "  (:require [ai.obney.grain.command-processor-v2.interface :as cp]\n"
                     "            [ai.obney.grain.query-processor.interface :refer [defquery]]))\n"
                     "(defquery :demo bad-page\n"
                     "  [ctx]\n"
                     "  (cp/process-command (assoc ctx :command {:command/name :demo/ack}))\n"
                     "  {:ok true})\n")]
        (assert-rule-violation (lint-fixture {path src}) :view/command-in-query path)))

    (testing "rejects referred process-command inside defquery"
      (let [src (str "(ns app.demo-service.core.queries\n"
                     "  (:require [ai.obney.grain.command-processor-v2.interface :refer [process-command]]\n"
                     "            [ai.obney.grain.query-processor.interface :refer [defquery]]))\n"
                     "(defquery :demo bad-referred\n"
                     "  [ctx]\n"
                     "  (process-command ctx)\n"
                     "  {:ok true})\n")]
        (assert-rule-violation (lint-fixture {path src}) :view/command-in-query path)))

    (testing "rejects core.commands/* calls inside defquery"
      (let [src (str "(ns app.demo-service.core.queries\n"
                     "  (:require [ai.obney.grain.query-processor.interface :refer [defquery]]\n"
                     "            [app.demo-service.core.commands :as commands]))\n"
                     "(defquery :demo page-with-write\n"
                     "  [ctx]\n"
                     "  (commands/acknowledge-notification! ctx {:id \"1\"})\n"
                     "  {:ok true})\n")]
        (assert-rule-violation (lint-fixture {path src}) :view/command-in-query path)))

    (testing "rejects cross-service interface ! command helpers inside defquery"
      (let [src (str "(ns app.demo-service.core.queries\n"
                     "  (:require [ai.obney.grain.query-processor.interface :refer [defquery]]\n"
                     "            [app.billing-service.interface :as billing]))\n"
                     "(defquery :demo cross-service-write\n"
                     "  [ctx]\n"
                     "  (billing/submit-invoice! ctx {:id \"1\"})\n"
                     "  {:ok true})\n")]
        (assert-rule-violation (lint-fixture {path src}) :view/command-in-query path)))

    (testing "allows reads/* ! helpers, non-! interface helpers, logic, and quoted symbols"
      (let [src (str "(ns app.demo-service.core.queries\n"
                     "  (:require [ai.obney.grain.query-processor.interface :refer [defquery]]\n"
                     "            [app.demo-service.core.logic :as logic]\n"
                     "            [app.demo-service.core.read-models :as reads]\n"
                     "            [app.billing-service.interface :as billing]))\n"
                     "(defquery :demo clean-page\n"
                     "  [ctx]\n"
                     "  (let [lookup (reads/evaluate-profile-lookup! ctx \"item-1\")\n"
                     "        ids (billing/active-ids ctx)\n"
                     "        note 'commands/not-a-call]\n"
                     "    (logic/render-data lookup ids note)))\n")]
        (assert-clean (lint-fixture {path src}) "clean defquery with read helpers")))))

;; --- Rule 2 Command In Command ---

(deftest command-in-command-rule
  (let [path "components/demo-service/src/app/demo_service/core/commands.clj"]
    (testing "rejects cp/process-command inside defcommand"
      (let [src (str "(ns app.demo-service.core.commands\n"
                     "  (:require [ai.obney.grain.command-processor-v2.interface :as cp :refer [defcommand]]))\n"
                     "(defcommand :demo outer-cmd\n"
                     "  [ctx]\n"
                     "  (cp/process-command (assoc ctx :command {:command/name :demo/inner}))\n"
                     "  {:result/events []})\n")]
        (assert-rule-violation (lint-fixture {path src}) :command/command-in-command path)))

    (testing "rejects local invoke wrapper call inside defcommand"
      (let [src (str "(ns app.demo-service.core.commands\n"
                     "  (:require [ai.obney.grain.command-processor-v2.interface :as cp :refer [defcommand]]))\n"
                     "(defn- invoke [ctx cmd payload]\n"
                     "  (cp/process-command (assoc ctx :command (assoc payload :command/name cmd))))\n"
                     "(defcommand :demo nested-invoke\n"
                     "  [ctx]\n"
                     "  (invoke ctx :demo/other {:id \"1\"})\n"
                     "  {:result/events []})\n")]
        (assert-rule-violation (lint-fixture {path src}) :command/command-in-command path)))

    (testing "rejects cross-service interface ! command helper inside defcommand"
      (let [src (str "(ns app.demo-service.core.commands\n"
                     "  (:require [ai.obney.grain.command-processor-v2.interface :refer [defcommand]]\n"
                     "            [app.billing-service.interface :as billing]))\n"
                     "(defcommand :demo confirm-order\n"
                     "  [ctx]\n"
                     "  (billing/submit-invoice! ctx {:id \"1\"})\n"
                     "  {:result/events []})\n")]
        (assert-rule-violation (lint-fixture {path src}) :command/command-in-command path)))

    (testing "rejects other-service core.commands/* call inside defcommand"
      (let [src (str "(ns app.demo-service.core.commands\n"
                     "  (:require [ai.obney.grain.command-processor-v2.interface :refer [defcommand]]\n"
                     "            [app.other-service.core.commands :as other-cmds]))\n"
                     "(defcommand :demo cross-core-cmd\n"
                     "  [ctx]\n"
                     "  (other-cmds/do-work! ctx {:id \"1\"})\n"
                     "  {:result/events []})\n")]
        (assert-rule-violation (lint-fixture {path src}) :command/command-in-command path)))

    (testing "allows top-level invoke/defn wrappers outside defcommand and logic ! helpers inside"
      (let [src (str "(ns app.demo-service.core.commands\n"
                     "  (:require [ai.obney.grain.command-processor-v2.interface :as cp :refer [defcommand]]\n"
                     "            [app.demo-service.core.logic :as logic]\n"
                     "            [app.demo-service.core.read-models :as reads]\n"
                     "            [app.billing-service.interface :as billing]))\n"
                     "(defn- invoke [ctx cmd payload]\n"
                     "  (cp/process-command (assoc ctx :command (assoc payload :command/name cmd))))\n"
                     "(defcommand :demo complete-reply\n"
                     "  [ctx]\n"
                     "  (let [_rec (reads/item-record ctx \"1\")\n"
                     "        _ids (billing/active-ids ctx)]\n"
                     "    (logic/clear-reply-streaming-buffer! \"u1\" \"t1\" \"m1\")\n"
                     "    {:result/events []}))\n"
                     "(defn complete-reply! [ctx payload]\n"
                     "  (invoke ctx :demo/complete-reply payload))\n")]
        (assert-clean (lint-fixture {path src}) "clean defcommand with top-level wrappers and logic helper")))))

;; --- Rule 3 Raw Event Store Append ---

(deftest raw-event-store-append-rule
  (let [cmd-path "components/demo-service/src/app/demo_service/core/commands.clj"
        proc-path "components/demo-service/src/app/demo_service/core/processors.clj"]
    (testing "rejects direct es/append in service commands.clj"
      (let [src (str "(ns app.demo-service.core.commands\n"
                     "  (:require [ai.obney.grain.event-store-v3.interface :as es]))\n"
                     "(defn seed-items! [ctx events]\n"
                     "  (es/append (:event-store ctx) {:tenant-id :default :events events}))\n")]
        (assert-rule-violation (lint-fixture {cmd-path src}) :command/raw-event-store-append cmd-path)))

    (testing "rejects referred append from event-store interface in processors.clj"
      (let [src (str "(ns app.demo-service.core.processors\n"
                     "  (:require [ai.obney.grain.event-store-v3.interface :refer [append]]))\n"
                     "(defn sneaky-write! [ctx events]\n"
                     "  (append (:event-store ctx) {:tenant-id :default :events events}))\n")]
        (assert-rule-violation (lint-fixture {proc-path src}) :command/raw-event-store-append proc-path)))

    (testing "rejects event-store-v2 append inside defcommand"
      (let [src (str "(ns app.demo-service.core.commands\n"
                     "  (:require [ai.obney.grain.command-processor-v2.interface :refer [defcommand]]\n"
                     "            [ai.obney.grain.event-store-v2.interface :as es]))\n"
                     "(defcommand :demo bypass-cmd\n"
                     "  [ctx]\n"
                     "  (es/append (:event-store ctx) {:events []})\n"
                     "  {:result/events []})\n")]
        (assert-rule-violation (lint-fixture {cmd-path src}) :command/raw-event-store-append cmd-path)))

    (testing "allows es/->event, es/read, and non-event-store append functions"
      (let [src (str "(ns app.demo-service.core.commands\n"
                     "  (:require [ai.obney.grain.event-store-v3.interface :as es]\n"
                     "            [app.demo-service.core.logic :as logic]))\n"
                     "(defn- append [xs x] (conj xs x))\n"
                     "(defn build-events [ctx]\n"
                     "  (let [_prev (es/read (:event-store ctx) {:limit 1})\n"
                     "        ev (es/->event {:type :demo/created :tags #{} :body {}})]\n"
                     "    (logic/append-streaming-delta! \"u\" \"t\" \"m\" \"hi\")\n"
                     "    (append [] ev)))\n")]
        (assert-clean (lint-fixture {cmd-path src}) "es/->event, es/read, and local append")))

    (testing "allows explicitly allowlisted seed exception via --allowlist-file"
      (let [src (str "(ns app.demo-service.core.commands\n"
                     "  (:require [ai.obney.grain.event-store-v3.interface :as es]))\n"
                     "(defn import-seed! [ctx events]\n"
                     "  (es/append (:event-store ctx) {:tenant-id :default :events events}))\n")
            allowlist [{:rule :command/raw-event-store-append
                        :file cmd-path
                        :target 'import-seed!
                        :issue :seed-exception}]]
        (assert-clean (lint-fixture {cmd-path src} allowlist) "allowlisted import-seed!")))))

;; --- Rule 4 Processor Empty Reads ---

(deftest processor-empty-reads-rule
  (let [proc-path "components/demo-service/src/app/demo_service/core/processors.clj"
        em-path "components/demo-service/src/app/demo_service/core/event_model.clj"]
    (testing "rejects defprocessor with explicit :grain.event-model/reads #{} and cites To-Do Query guidance"
      (let [src (str "(ns app.demo-service.core.processors\n"
                     "  (:require [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]))\n"
                     "(defprocessor :demo erase-data\n"
                     "  {:topics #{:user/deleted}\n"
                     "   :grain.event-model/reads #{}\n"
                     "   :grain.event-model/produces #{:demo/erase}}\n"
                     "  [ctx]\n"
                     "  {:result/effect (fn [] nil) :result/checkpoint :after})\n")]
        (assert-todo-query-empty-reads-violation (lint-fixture {proc-path src}) proc-path)))

    (testing "rejects defprocessor with explicit :grain.event-model/reads nil"
      (let [src (str "(ns app.demo-service.core.processors\n"
                     "  (:require [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]))\n"
                     "(defprocessor :demo erase-data\n"
                     "  {:topics #{:user/deleted}\n"
                     "   :grain.event-model/reads nil\n"
                     "   :grain.event-model/produces #{:demo/erase}}\n"
                     "  [ctx]\n"
                     "  {:result/effect (fn [] nil) :result/checkpoint :after})\n")]
        (assert-todo-query-empty-reads-violation (lint-fixture {proc-path src}) proc-path)))

    (testing "rejects defprocessor with explicit empty :grain.event-model/reads #{} even when defeventmodel declares :reads"
      (let [proc-src (str "(ns app.demo-service.core.processors\n"
                          "  (:require [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]))\n"
                          "(defprocessor :demo erase-data\n"
                          "  {:topics #{:user/deleted}\n"
                          "   :grain.event-model/reads #{}\n"
                          "   :grain.event-model/produces #{:demo/erase}}\n"
                          "  [ctx]\n"
                          "  {:result/effect (fn [] nil) :result/checkpoint :after})\n")
            em-src (str "(ns app.demo-service.core.event-model\n"
                        "  (:require [ai.obney.grain.event-model.interface :refer [defeventmodel]]))\n"
                        "(defeventmodel :demo\n"
                        "  {:read-models {:demo/erasures-rm {:consumes #{:user/deleted} :version 1}}\n"
                        "   :queries {:demo/pending-erasures {:reads #{:demo/erasures-rm}}}\n"
                        "   :todo-processors\n"
                        "   {:demo/erase-data\n"
                        "    {:subscribes #{:user/deleted}\n"
                        "     :reads #{:demo/pending-erasures}\n"
                        "     :produces #{:demo/erase}}}})\n")]
        (assert-todo-query-empty-reads-violation (lint-fixture {proc-path proc-src em-path em-src}) proc-path)))

    (testing "rejects defprocessor omitting :grain.event-model/reads when no defeventmodel supplies :reads"
      (let [src (str "(ns app.demo-service.core.processors\n"
                     "  (:require [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]))\n"
                     "(defprocessor :demo missing-reads\n"
                     "  {:topics #{:demo/created}\n"
                     "   :grain.event-model/produces #{:demo/next}}\n"
                     "  [ctx]\n"
                     "  {:result/effect (fn [] nil) :result/checkpoint :after})\n")]
        (assert-todo-query-empty-reads-violation (lint-fixture {proc-path src}) proc-path)))

    (testing "allows defprocessor omitting :grain.event-model/reads when sibling defeventmodel :todo-processors declares non-empty To-Do Query :reads"
      (let [proc-src (str "(ns app.demo-service.core.processors\n"
                          "  (:require [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]))\n"
                          "(defprocessor :demo good-proc\n"
                          "  {:topics #{:demo/created}\n"
                          "   :grain.event-model/produces #{:demo/complete}}\n"
                          "  [ctx]\n"
                          "  {:result/effect (fn [] nil) :result/checkpoint :after})\n")
            em-src (str "(ns app.demo-service.core.event-model\n"
                        "  (:require [ai.obney.grain.event-model.interface :refer [defeventmodel]]))\n"
                        "(defeventmodel :demo\n"
                        "  {:read-models {:demo/jobs-rm {:consumes #{:demo/created} :version 1}}\n"
                        "   :queries {:demo/pending-jobs {:reads #{:demo/jobs-rm}}}\n"
                        "   :todo-processors\n"
                        "   {:demo/good-proc\n"
                        "    {:subscribes #{:demo/created}\n"
                        "     :reads #{:demo/pending-jobs}\n"
                        "     :produces #{:demo/complete}}}})\n")]
        (assert-clean (lint-fixture {proc-path proc-src em-path em-src})
                      "omitted defprocessor :reads backed by sibling defeventmodel :todo-processors :reads")
        (assert-clean (lint-fixture {proc-path proc-src em-path em-src} [] [proc-path])
                      "standalone processors.clj scan backed by sibling defeventmodel :todo-processors :reads")))

    (testing "rejects defeventmodel :todo-processors with empty or missing :reads"
      (let [empty-em (str "(ns app.demo-service.core.event-model\n"
                          "  (:require [ai.obney.grain.event-model.interface :refer [defeventmodel]]))\n"
                          "(defeventmodel :demo\n"
                          "  {:todo-processors\n"
                          "   {:demo/erase-data\n"
                          "    {:subscribes #{:user/deleted}\n"
                          "     :reads #{}\n"
                          "     :produces #{:demo/erase}}}})\n")
            missing-em (str "(ns app.demo-service.core.event-model\n"
                            "  (:require [ai.obney.grain.event-model.interface :refer [defeventmodel]]))\n"
                            "(defeventmodel :demo\n"
                            "  {:todo-processors\n"
                            "   {:demo/erase-data\n"
                            "    {:subscribes #{:user/deleted}\n"
                            "     :produces #{:demo/erase}}}})\n")]
        (assert-todo-query-empty-reads-violation (lint-fixture {em-path empty-em}) em-path)
        (assert-todo-query-empty-reads-violation (lint-fixture {em-path missing-em}) em-path)))

    (testing "avoids duplicate findings when both defprocessor and defeventmodel declare empty :reads"
      (let [proc-src (str "(ns app.demo-service.core.processors\n"
                          "  (:require [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]))\n"
                          "(defprocessor :demo erase-data\n"
                          "  {:topics #{:user/deleted}\n"
                          "   :grain.event-model/reads #{}\n"
                          "   :grain.event-model/produces #{:demo/erase}}\n"
                          "  [ctx]\n"
                          "  {:result/effect (fn [] nil) :result/checkpoint :after})\n")
            em-src (str "(ns app.demo-service.core.event-model\n"
                        "  (:require [ai.obney.grain.event-model.interface :refer [defeventmodel]]))\n"
                        "(defeventmodel :demo\n"
                        "  {:todo-processors\n"
                        "   {:demo/erase-data\n"
                        "    {:subscribes #{:user/deleted}\n"
                        "     :reads #{}\n"
                        "     :produces #{:demo/erase}}}})\n")
            res (lint-fixture {proc-path proc-src em-path em-src})
            allowlist [{:rule :automation/processor-empty-reads
                        :file proc-path
                        :target :demo/erase-data
                        :issue :tracked-cleanup}]]
        (assert-todo-query-empty-reads-violation res proc-path)
        (is (= 1 (count (re-seq #":automation/processor-empty-reads" (:output res))))
            (str "Expected single deduplicated finding across processors.clj and event_model.clj:\n" (:output res)))
        (is (not (str/includes? (:output res) em-path))
            (str "Did not expect duplicate finding at event_model.clj:\n" (:output res)))
        (assert-clean (lint-fixture {proc-path proc-src em-path em-src} allowlist [em-path])
                      "single-file event_model.clj scan stays consistent with sibling processors.clj")))

    (testing "rejects defeventmodel :todo-processors :reads targeting a :read-model instead of a :query"
      (let [bad-em (str "(ns app.demo-service.core.event-model\n"
                        "  (:require [ai.obney.grain.event-model.interface :refer [defeventmodel]]))\n"
                        "(defeventmodel :demo\n"
                        "  {:read-models {:demo/pending-jobs {:consumes #{:demo/created} :version 1}}\n"
                        "   :queries {:demo/other-query {:reads #{:demo/pending-jobs}}}\n"
                        "   :todo-processors\n"
                        "   {:demo/bad-reads\n"
                        "    {:subscribes #{:demo/created}\n"
                        "     :reads #{:demo/pending-jobs}\n"
                        "     :produces #{:demo/complete}}}})\n")]
        (assert-todo-query-empty-reads-violation (lint-fixture {em-path bad-em}) em-path)))

    (testing "allows defprocessor with non-empty :grain.event-model/reads"
      (let [src (str "(ns app.demo-service.core.processors\n"
                     "  (:require [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]))\n"
                     "(defprocessor :demo good-proc\n"
                     "  {:topics #{:demo/created}\n"
                     "   :grain.event-model/reads #{:demo/pending-jobs}\n"
                     "   :grain.event-model/produces #{:demo/complete}}\n"
                     "  [{:keys [event] :as ctx}]\n"
                     "  (if-let [id (:id event)]\n"
                     "    {:result/effect (fn [] (run-job! ctx id))\n"
                     "     :result/checkpoint :after}\n"
                     "    {}))\n")]
        (assert-clean (lint-fixture {proc-path src}) "defprocessor with explicit reads")))))

;; --- Rule 5 Processor Imperative Bare Return ---

(deftest processor-imperative-bare-return-rule
  (let [path "components/demo-service/src/app/demo_service/core/processors.clj"]
    (testing "allows defprocessor calling commands/* internally and returning {}"
      (let [src (str "(ns app.demo-service.core.processors\n"
                     "  (:require [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]\n"
                     "            [app.demo-service.core.commands :as commands]))\n"
                     "(defprocessor :demo erase-account\n"
                     "  {:topics #{:user/deleted}\n"
                     "   :grain.event-model/reads #{:demo/pending-erasures}\n"
                     "   :grain.event-model/produces #{:demo/erase}}\n"
                     "  [{:keys [event] :as ctx}]\n"
                     "  (when-let [uid (:user-id event)]\n"
                     "    (commands/erase-account-data! ctx uid))\n"
                     "  {})\n")]
        (assert-clean (lint-fixture {path src}) "internal commands/* dispatch returning {}")))

    (testing "allows defprocessor calling cp/process-command internally and returning {}"
      (let [src (str "(ns app.demo-service.core.processors\n"
                     "  (:require [ai.obney.grain.command-processor-v2.interface :as cp]\n"
                     "            [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]))\n"
                     "(defprocessor :demo direct-cp\n"
                     "  {:topics #{:demo/requested}\n"
                     "   :grain.event-model/reads #{:demo/pending}\n"
                     "   :grain.event-model/produces #{:demo/done}}\n"
                     "  [ctx]\n"
                     "  (cp/process-command (assoc ctx :command {:command/name :demo/done}))\n"
                     "  {})\n")]
        (assert-clean (lint-fixture {path src}) "internal cp/process-command dispatch returning {}")))

    (testing "allows defprocessor calling referred process-command internally and returning {}"
      (let [src (str "(ns app.demo-service.core.processors\n"
                     "  (:require [ai.obney.grain.command-processor-v2.interface :refer [process-command]]\n"
                     "            [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]))\n"
                     "(defprocessor :demo referred-cp\n"
                     "  {:topics #{:demo/requested}\n"
                     "   :grain.event-model/reads #{:demo/pending}\n"
                     "   :grain.event-model/produces #{:demo/done}}\n"
                     "  [ctx]\n"
                     "  (process-command (assoc ctx :command {:command/name :demo/done}))\n"
                     "  {})\n")]
        (assert-clean (lint-fixture {path src}) "referred process-command dispatch returning {}")))

    (testing "allows defprocessor dispatching internal command with checked ::anom/busy propagation"
      (let [src (str "(ns app.demo-service.core.processors\n"
                     "  (:require [ai.obney.grain.command-processor-v2.interface :as cp]\n"
                     "            [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]\n"
                     "            [cognitect.anomalies :as anom]))\n"
                     "(defprocessor :demo checked-busy-proc\n"
                     "  {:topics #{:demo/requested}\n"
                     "   :grain.event-model/reads #{:demo/pending}\n"
                     "   :grain.event-model/produces #{:demo/done}}\n"
                     "  [ctx]\n"
                     "  (let [res (cp/process-command (assoc ctx :command {:command/name :demo/done}))]\n"
                     "    (if (= ::anom/busy (::anom/category res))\n"
                     "      res\n"
                     "      {})))\n")]
        (assert-clean (lint-fixture {path src}) "internal command dispatch with checked ::anom/busy propagation")))

    (testing "allows defprocessor calling cross-service *-service.interface/*! command helper returning {}"
      (let [src (str "(ns app.demo-service.core.processors\n"
                     "  (:require [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]\n"
                     "            [app.billing-service.interface :as billing]))\n"
                     "(defprocessor :demo cross-service-cmd\n"
                     "  {:topics #{:demo/order-confirmed}\n"
                     "   :grain.event-model/reads #{:demo/pending-orders}\n"
                     "   :grain.event-model/produces #{:billing/submit-invoice}}\n"
                     "  [{:keys [event] :as ctx}]\n"
                     "  (when-let [payload (:payload event)]\n"
                     "    (billing/submit-invoice! ctx payload))\n"
                     "  {})\n")]
        (assert-clean (lint-fixture {path src}) "cross-service *-service.interface/*! dispatch returning {}")))

    (testing "allows defprocessor calling local non-! helper wrapping only internal command dispatch"
      (let [src (str "(ns app.demo-service.core.processors\n"
                     "  (:require [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]\n"
                     "            [app.demo-service.core.commands :as commands]))\n"
                     "(defn- dispatch-erasure [ctx uid]\n"
                     "  (commands/erase-account-data! ctx uid))\n"
                     "(defprocessor :demo erase-via-wrapper\n"
                     "  {:topics #{:user/deleted}\n"
                     "   :grain.event-model/reads #{:demo/pending-erasures}\n"
                     "   :grain.event-model/produces #{:demo/erase}}\n"
                     "  [{:keys [event] :as ctx}]\n"
                     "  (when-let [uid (:user-id event)]\n"
                     "    (dispatch-erasure ctx uid))\n"
                     "  {})\n")]
        (assert-clean (lint-fixture {path src}) "local non-! internal-command wrapper returning {}")))

    (testing "rejects defprocessor calling local ! helper and returning bare {}"
      (let [src (str "(ns app.demo-service.core.processors\n"
                     "  (:require [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]))\n"
                     "(defn poll-jobs! [ctx] nil)\n"
                     "(defprocessor :demo poll-jobs\n"
                     "  {:topics #{:demo/poll-triggered}\n"
                     "   :grain.event-model/reads #{:demo/in-flight-jobs}\n"
                     "   :grain.event-model/produces #{:demo/complete}}\n"
                     "  [ctx]\n"
                     "  (poll-jobs! ctx)\n"
                     "  {})\n")]
        (assert-external-io-violation (lint-fixture {path src}) path)))

    (testing "rejects defprocessor calling direct external provider ! helpers and returning bare {}"
      (doseq [[label req-form call-form]
              [["email/send-email!"
                "[app.email.interface :as email]"
                "(email/send-email! (:email/sender ctx) {:to \"a@example.invalid\"})"]
               ["blob-store/delete-object!"
                "[app.blob-store.interface :as blob-store]"
                "(blob-store/delete-object! (:blob-store ctx) \"obj-1\")"]
               ["auth-provider/delete-user!"
                "[app.auth-provider.interface :as auth-provider]"
                "(auth-provider/delete-user! (:auth/provider ctx) \"u1\")"]
               ["logic/stream-external-reply!"
                "[app.demo-service.core.logic :as logic]"
                "(logic/stream-external-reply! (:demo/client ctx) {} identity)"]]]
        (testing label
          (let [src (str "(ns app.demo-service.core.processors\n"
                         "  (:require [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]\n"
                         "            " req-form "))\n"
                         "(defprocessor :demo external-io-proc\n"
                         "  {:topics #{:demo/triggered}\n"
                         "   :grain.event-model/reads #{:demo/pending-jobs}\n"
                         "   :grain.event-model/produces #{:demo/complete}}\n"
                         "  [ctx]\n"
                         "  " call-form "\n"
                         "  {})\n")]
            (assert-external-io-violation (lint-fixture {path src}) path)))))

    (testing "rejects defprocessor calling HTTP client functions directly and returning bare {}"
      (doseq [[label req-form call-form]
              [["clj-http.client/post"
                "[clj-http.client :as http]"
                "(http/post \"https://example.invalid/webhook\" {:body \"{}\"})"]
               ["hato.client/get"
                "[hato.client :as hato]"
                "(hato/get \"https://example.invalid/status\")"]]]
        (testing label
          (let [src (str "(ns app.demo-service.core.processors\n"
                         "  (:require [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]\n"
                         "            " req-form "))\n"
                         "(defprocessor :demo http-io-proc\n"
                         "  {:topics #{:demo/triggered}\n"
                         "   :grain.event-model/reads #{:demo/pending-jobs}\n"
                         "   :grain.event-model/produces #{:demo/complete}}\n"
                         "  [_ctx]\n"
                         "  " call-form "\n"
                         "  {})\n")]
            (assert-external-io-violation (lint-fixture {path src}) path)))))

    (testing "rejects defprocessor calling local non-! helper that transitively calls external I/O"
      (let [src (str "(ns app.demo-service.core.processors\n"
                     "  (:require [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]\n"
                     "            [app.email.interface :as email]))\n"
                     "(defn- send-notification [ctx msg]\n"
                     "  (email/send-email! (:email/sender ctx) msg))\n"
                     "(defn- dispatch-notification [ctx msg]\n"
                     "  (send-notification ctx msg))\n"
                     "(defprocessor :demo transitive-io-proc\n"
                     "  {:topics #{:demo/completed}\n"
                     "   :grain.event-model/reads #{:demo/pending-notifications}\n"
                     "   :grain.event-model/produces #{:demo/record-sent}}\n"
                     "  [ctx]\n"
                     "  (dispatch-notification ctx {:to \"a@example.invalid\"})\n"
                     "  {})\n")]
        (assert-external-io-violation (lint-fixture {path src}) path)))

    (testing "rejects mixed defprocessor calling both internal command and external I/O returning bare {}"
      (let [src (str "(ns app.demo-service.core.processors\n"
                     "  (:require [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]\n"
                     "            [app.demo-service.core.commands :as commands]\n"
                     "            [app.email.interface :as email]))\n"
                     "(defprocessor :demo mixed-cmd-and-io\n"
                     "  {:topics #{:demo/completed}\n"
                     "   :grain.event-model/reads #{:demo/pending-notifications}\n"
                     "   :grain.event-model/produces #{:demo/claim-email :demo/record-email}}\n"
                     "  [{:keys [event] :as ctx}]\n"
                     "  (commands/claim-email! ctx (:id event))\n"
                     "  (email/send-email! (:email/sender ctx) {:to \"a@example.invalid\"})\n"
                     "  {})\n")]
        (assert-external-io-violation (lint-fixture {path src}) path)))

    (testing "rejects defprocessor returning :result/effect without :result/checkpoint"
      (let [src (str "(ns app.demo-service.core.processors\n"
                     "  (:require [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]))\n"
                     "(defn dispatch! [ctx id] nil)\n"
                     "(defprocessor :demo missing-checkpoint\n"
                     "  {:topics #{:demo/submitted}\n"
                     "   :grain.event-model/reads #{:demo/item}\n"
                     "   :grain.event-model/produces #{:demo/complete}}\n"
                     "  [{:keys [event] :as ctx}]\n"
                     "  (if-let [id (:id event)]\n"
                     "    {:result/effect (fn [] (dispatch! ctx id))}\n"
                     "    {}))\n")
            res (lint-fixture {path src})]
        (assert-rule-violation res :automation/processor-imperative-bare-return path)
        (is (str/includes? (:output res) ":result/checkpoint") (:output res))))

    (testing "allows :result/effect + :result/checkpoint :after and pure {} guard"
      (let [src (str "(ns app.demo-service.core.processors\n"
                     "  (:require [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]))\n"
                     "(defn dispatch-job-processing! [ctx id] nil)\n"
                     "(defprocessor :demo dispatch-job-processing\n"
                     "  {:topics #{:demo/job-submitted}\n"
                     "   :grain.event-model/reads #{:demo/pending-job}\n"
                     "   :grain.event-model/produces #{:demo/record-progress}}\n"
                     "  \"Dispatch via :result/effect + :result/checkpoint :after.\"\n"
                     "  [{:keys [event] :as ctx}]\n"
                     "  (if-let [id (:job-id event)]\n"
                     "    {:result/effect (fn []\n"
                     "                      (dispatch-job-processing! ctx id))\n"
                     "     :result/checkpoint :after}\n"
                     "    {}))\n")]
        (assert-clean (lint-fixture {path src}) ":result/effect + :result/checkpoint pattern")))

    (testing "allows pure :result/events processor and pure side-effect-free {} guard"
      (let [src (str "(ns app.demo-service.core.processors\n"
                     "  (:require [ai.obney.grain.event-store-v3.interface :as es]\n"
                     "            [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]\n"
                     "            [app.demo-service.core.read-models :as reads]))\n"
                     "(defprocessor :demo emit-event-proc\n"
                     "  {:topics #{:demo/requested}\n"
                     "   :grain.event-model/reads #{:demo/pending}\n"
                     "   :grain.event-model/produces #{:demo/ack}}\n"
                     "  [{:keys [event] :as ctx}]\n"
                     "  (if-let [item (reads/find-item ctx (:id event))]\n"
                     "    {:result/events [(es/->event {:type :demo/acked :tags #{} :body {:id (:id item)}})]}\n"
                     "    {}))\n"
                     "(defprocessor :demo noop-guard\n"
                     "  {:topics #{:demo/ping}\n"
                     "   :grain.event-model/reads #{:demo/status}\n"
                     "   :grain.event-model/produces #{}}\n"
                     "  [ctx]\n"
                     "  (let [_status (reads/current-status ctx)]\n"
                     "    {}))\n")]
        (assert-clean (lint-fixture {path src}) "pure :result/events and side-effect-free {} guard")))))

;; --- Rule 6 Shared Periodic Trigger ---

(deftest shared-periodic-trigger-rule
  (let [path "components/demo-service/src/app/demo_service/core/event_model.clj"
        alpha-path "components/alpha-service/src/app/alpha_service/core/event_model.clj"
        beta-path "components/beta-service/src/app/beta_service/core/event_model.clj"]
    (testing "rejects periodic trigger subscribed to by 2+ todo-processors in one service"
      (let [src (str "(ns app.demo-service.core.event-model\n"
                     "  (:require [ai.obney.grain.event-model.interface :refer [defeventmodel]]))\n"
                     "(defeventmodel :demo\n"
                     "  {:periodic-tasks\n"
                     "   {:demo/poll-tick\n"
                     "    {:produces #{:demo/poll-triggered}}}\n"
                     "   :todo-processors\n"
                     "   {:demo/poll-jobs\n"
                     "    {:subscribes #{:demo/poll-triggered}\n"
                     "     :reads #{:demo/in-flight-jobs}\n"
                     "     :produces #{:demo/complete-job}}\n"
                     "    :demo/cleanup-jobs\n"
                     "    {:subscribes #{:demo/job-deleted :demo/poll-triggered}\n"
                     "     :reads #{:demo/pending-cleanups}\n"
                     "     :produces #{:demo/record-cleaned}}}})\n")]
        (assert-rule-violation (lint-fixture {path src}) :automation/shared-periodic-trigger path)))

    (testing "rejects periodic trigger shared across two services"
      (let [alpha-src (str "(ns app.alpha-service.core.event-model\n"
                           "  (:require [ai.obney.grain.event-model.interface :refer [defeventmodel]]))\n"
                           "(defeventmodel :alpha\n"
                           "  {:periodic-tasks\n"
                           "   {:alpha/tick {:produces #{:alpha/tick-triggered}}}\n"
                           "   :todo-processors\n"
                           "   {:alpha/worker-a\n"
                           "    {:subscribes #{:alpha/tick-triggered}\n"
                           "     :reads #{:alpha/work-a}\n"
                           "     :produces #{:alpha/cmd-a}}}})\n")
            beta-src (str "(ns app.beta-service.core.event-model\n"
                          "  (:require [ai.obney.grain.event-model.interface :refer [defeventmodel]]))\n"
                          "(defeventmodel :beta\n"
                          "  {:todo-processors\n"
                          "   {:beta/worker-b\n"
                          "    {:subscribes #{:alpha/tick-triggered}\n"
                          "     :reads #{:beta/work-b}\n"
                          "     :produces #{:beta/cmd-b}}}})\n")
            res (lint-fixture {alpha-path alpha-src beta-path beta-src})]
        (is (pos? (:exit res)) (:output res))
        (is (str/includes? (:output res) ":automation/shared-periodic-trigger") (:output res))
        (is (str/includes? (:output res) skill-reference) (:output res))))

    (testing "allows disjoint periodic triggers and shared non-periodic domain events"
      (let [src (str "(ns app.demo-service.core.event-model\n"
                     "  (:require [ai.obney.grain.event-model.interface :refer [defeventmodel]]))\n"
                     "(defeventmodel :demo\n"
                     "  {:periodic-tasks\n"
                     "   {:demo/poll-tick {:produces #{:demo/poll-triggered}}\n"
                     "    :demo/cleanup-tick {:produces #{:demo/cleanup-triggered}}}\n"
                     "   :todo-processors\n"
                     "   {:demo/poll-jobs\n"
                     "    {:subscribes #{:demo/poll-triggered :user/deleted}\n"
                     "     :reads #{:demo/in-flight-jobs}\n"
                     "     :produces #{:demo/complete-job}}\n"
                     "    :demo/cleanup-jobs\n"
                     "    {:subscribes #{:demo/cleanup-triggered :user/deleted}\n"
                     "     :reads #{:demo/pending-cleanups}\n"
                     "     :produces #{:demo/record-cleaned}}}})\n")]
        (assert-clean (lint-fixture {path src}) "disjoint periodic triggers and shared domain event")))))

;; --- Rule 7 Overlapping Todo Processors ---

(deftest overlapping-todo-processors-rule
  (let [path "components/demo-service/src/app/demo_service/core/event_model.clj"
        alpha-path "components/alpha-service/src/app/alpha_service/core/event_model.clj"
        beta-path "components/beta-service/src/app/beta_service/core/event_model.clj"]
    (testing "rejects two todo-processors with intersecting :reads and intersecting :produces"
      (let [src (str "(ns app.demo-service.core.event-model\n"
                     "  (:require [ai.obney.grain.event-model.interface :refer [defeventmodel]]))\n"
                     "(defeventmodel :demo\n"
                     "  {:todo-processors\n"
                     "   {:demo/dispatch-jobs\n"
                     "    {:subscribes #{:demo/job-created}\n"
                     "     :reads #{:demo/pending-jobs}\n"
                     "     :produces #{:demo/complete-job :demo/fail-job}}\n"
                     "    :demo/poll-jobs\n"
                     "    {:subscribes #{:demo/poll-triggered}\n"
                     "     :reads #{:demo/pending-jobs}\n"
                     "     :produces #{:demo/complete-job}}}})\n")]
        (assert-rule-violation (lint-fixture {path src}) :automation/overlapping-todo-processors path)))

    (testing "rejects overlapping todo-processors across two services"
      (let [alpha-src (str "(ns app.alpha-service.core.event-model\n"
                           "  (:require [ai.obney.grain.event-model.interface :refer [defeventmodel]]))\n"
                           "(defeventmodel :alpha\n"
                           "  {:todo-processors\n"
                           "   {:alpha/proc-a\n"
                           "    {:subscribes #{:alpha/ev-a}\n"
                           "     :reads #{:shared/todo-queue}\n"
                           "     :produces #{:shared/finish-item}}}})\n")
            beta-src (str "(ns app.beta-service.core.event-model\n"
                          "  (:require [ai.obney.grain.event-model.interface :refer [defeventmodel]]))\n"
                          "(defeventmodel :beta\n"
                          "  {:todo-processors\n"
                          "   {:beta/proc-b\n"
                          "    {:subscribes #{:beta/ev-b}\n"
                          "     :reads #{:shared/todo-queue}\n"
                          "     :produces #{:shared/finish-item}}}})\n")
            res (lint-fixture {alpha-path alpha-src beta-path beta-src})]
        (is (pos? (:exit res)) (:output res))
        (is (str/includes? (:output res) ":automation/overlapping-todo-processors") (:output res))
        (is (str/includes? (:output res) skill-reference) (:output res))))

    (testing "allows disjoint reads with shared produces, disjoint produces with shared reads, and allowlisted empty reads"
      (let [src (str "(ns app.demo-service.core.event-model\n"
                     "  (:require [ai.obney.grain.event-model.interface :refer [defeventmodel]]))\n"
                     "(defeventmodel :demo\n"
                     "  {:todo-processors\n"
                     "   {:demo/dispatch-jobs\n"
                     "    {:subscribes #{:demo/job-submitted}\n"
                     "     :reads #{:demo/pending-jobs}\n"
                     "     :produces #{:demo/record-progress :demo/complete :demo/fail}}\n"
                     "    :demo/poll-jobs\n"
                     "    {:subscribes #{:demo/poll-triggered}\n"
                     "     :reads #{:demo/in-flight-jobs}\n"
                     "     :produces #{:demo/record-progress :demo/complete :demo/fail}}\n"
                     "    :demo/notify-ready\n"
                     "    {:subscribes #{:demo/completed}\n"
                     "     :reads #{:demo/pending-jobs}\n"
                     "     :produces #{:demo/send-email}}\n"
                     "    :demo/empty-a\n"
                     "    {:subscribes #{:user/deleted}\n"
                     "     :reads #{}\n"
                     "     :produces #{:demo/shared-erase}}\n"
                     "    :demo/empty-b\n"
                     "    {:subscribes #{:user/deleted}\n"
                     "     :reads #{}\n"
                     "     :produces #{:demo/shared-erase}}}})\n")
            allowlist [{:rule :automation/processor-empty-reads
                        :file path
                        :target :demo/empty-a
                        :issue :tracked-cleanup}
                       {:rule :automation/processor-empty-reads
                        :file path
                        :target :demo/empty-b
                        :issue :tracked-cleanup}]]
        (assert-clean (lint-fixture {path src} allowlist)
                      "disjoint reads / disjoint produces / allowlisted empty reads")))))

;; --- Rule 8 Periodic Missing CAS ---

(deftest periodic-missing-cas-rule
  (let [path "components/demo-service/src/app/demo_service/core/periodic_tasks.clj"]
    (testing "rejects defperiodic directly emitting :result/events without :result/cas"
      (let [src (str "(ns app.demo-service.core.periodic-tasks\n"
                     "  (:require [ai.obney.grain.event-store-v3.interface :as es]\n"
                     "            [ai.obney.grain.periodic-task.interface :refer [defperiodic]]))\n"
                     "(defperiodic :demo poll-tick\n"
                     "  {:schedule {:every 5 :duration :seconds}\n"
                     "   :grain.event-model/produces #{:demo/poll-triggered}}\n"
                     "  [tenant-id tick]\n"
                     "  {:result/events [(es/->event {:type :demo/poll-triggered :tags #{} :body {:tick (str tick)}})]})\n")]
        (assert-rule-violation (lint-fixture {path src}) :automation/periodic-missing-cas path)))

    (testing "rejects defperiodic delegating to same-file defn helper missing :result/cas"
      (let [src (str "(ns app.demo-service.core.periodic-tasks\n"
                     "  (:require [ai.obney.grain.event-store-v3.interface :as es]\n"
                     "            [ai.obney.grain.periodic-task.interface :refer [defperiodic]]))\n"
                     "(defn poll-tick-result [ctx tick]\n"
                     "  (if ctx\n"
                     "    {:result/events [(es/->event {:type :demo/poll-triggered :tags #{} :body {:tick (str tick)}})]}\n"
                     "    {}))\n"
                     "(defperiodic :demo poll-tick\n"
                     "  {:schedule {:every 5 :duration :seconds}\n"
                     "   :grain.event-model/produces #{:demo/poll-triggered}}\n"
                     "  [tenant-id tick]\n"
                     "  (poll-tick-result tenant-id tick))\n")]
        (assert-rule-violation (lint-fixture {path src}) :automation/periodic-missing-cas path)))

    (testing "rejects defperiodic delegating through multi-hop defn- helpers missing :result/cas"
      (let [src (str "(ns app.demo-service.core.periodic-tasks\n"
                     "  (:require [ai.obney.grain.event-store-v3.interface :as es]\n"
                     "            [ai.obney.grain.periodic-task.interface :refer [defperiodic]]))\n"
                     "(defn- leaf-result [tick]\n"
                     "  {:result/events [(es/->event {:type :demo/poll-triggered :tags #{} :body {:tick (str tick)}})]})\n"
                     "(defn- mid-result [tick]\n"
                     "  (leaf-result tick))\n"
                     "(defperiodic :demo poll-tick\n"
                     "  {:schedule {:every 5 :duration :seconds}\n"
                     "   :grain.event-model/produces #{:demo/poll-triggered}}\n"
                     "  [_tenant-id tick]\n"
                     "  (mid-result tick))\n")]
        (assert-rule-violation (lint-fixture {path src}) :automation/periodic-missing-cas path)))

    (testing "allows defperiodic with :result/cas directly or via helper, and ignores unreachable dead helpers"
      (let [src (str "(ns app.demo-service.core.periodic-tasks\n"
                     "  (:require [ai.obney.grain.event-store-v3.interface :as es]\n"
                     "            [ai.obney.grain.periodic-task.interface :refer [defperiodic]]))\n"
                     "(defn- unused-helper [tick]\n"
                     "  {:result/events [(es/->event {:type :demo/unused :tags #{} :body {:tick (str tick)}})]})\n"
                     "(defn guarded-result [ctx tick]\n"
                     "  (if ctx\n"
                     "    {:result/events [(es/->event {:type :demo/poll-triggered :tags #{} :body {:tick (str tick)}})]\n"
                     "     :result/cas {:types #{:demo/poll-triggered} :predicate-fn (constantly true)}}\n"
                     "    {}))\n"
                     "(defperiodic :demo guarded-helper-tick\n"
                     "  {:schedule {:every 5 :duration :seconds}\n"
                     "   :grain.event-model/produces #{:demo/poll-triggered}}\n"
                     "  [tenant-id tick]\n"
                     "  (guarded-result tenant-id tick))\n"
                     "(defperiodic :demo guarded-direct-tick\n"
                     "  {:schedule {:every 10 :duration :seconds}\n"
                     "   :grain.event-model/produces #{:demo/cleanup-triggered}}\n"
                     "  [tenant-id tick]\n"
                     "  (if tenant-id\n"
                     "    {:result/events [(es/->event {:type :demo/cleanup-triggered :tags #{} :body {:tick (str tick)}})]\n"
                     "     :result/cas {:types #{:demo/cleanup-triggered} :predicate-fn (constantly true)}}\n"
                     "    {}))\n")]
        (assert-clean (lint-fixture {path src}) "defperiodic with :result/cas")))))

;; --- Shrinking Ratchet Allowlist ---

(deftest shrinking-ratchet-allowlist-semantics
  (let [path "components/demo-service/src/app/demo_service/core/queries.clj"
        bad-src (str "(ns app.demo-service.core.queries\n"
                     "  (:require [ai.obney.grain.command-processor-v2.interface :as cp]\n"
                     "            [ai.obney.grain.query-processor.interface :refer [defquery]]))\n"
                     "(defquery :demo legacy-page\n"
                     "  [ctx]\n"
                     "  (cp/process-command ctx)\n"
                     "  {:ok true})\n")
        bad-plus-new-src (str bad-src
                              "(defquery :demo brand-new-bad-page\n"
                              "  [ctx]\n"
                              "  (cp/process-command ctx)\n"
                              "  {:ok true})\n")
        clean-src (str "(ns app.demo-service.core.queries\n"
                       "  (:require [ai.obney.grain.query-processor.interface :refer [defquery]]))\n"
                       "(defquery :demo legacy-page\n"
                       "  [_ctx]\n"
                       "  {:ok true})\n")
        allowlist [{:rule :view/command-in-query
                    :file path
                    :target :demo/legacy-page
                    :issue :tracked-cleanup}]]

    (testing "active allowlisted violation passes cleanly"
      (assert-clean (lint-fixture {path bad-src} allowlist) "matching allowlisted violation"))

    (testing "new unallowlisted violation in the same file fails"
      (assert-rule-violation (lint-fixture {path bad-plus-new-src} allowlist) :view/command-in-query path))

    (testing "stale allowlist entry MUST fail and instruct contributor to delete it"
      (let [res (lint-fixture {path clean-src} allowlist)
            output (:output res)]
        (is (pos? (:exit res)) (str "Expected stale allowlist entry to fail:\n" output))
        (is (str/includes? output ":view/command-in-query") output)
        (is (str/includes? output path) output)
        (is (str/includes? output ":demo/legacy-page") output)
        (is (re-find #"(?i)stale|remove|delete" output)
            (str "Expected stale/delete instruction in output:\n" output))))

    (testing "stale :automation/processor-imperative-bare-return allowlist entry on internal-command-only processor MUST fail"
      (let [proc-path "components/demo-service/src/app/demo_service/core/processors.clj"
            internal-proc-src (str "(ns app.demo-service.core.processors\n"
                                   "  (:require [ai.obney.grain.todo-processor-v2.interface :refer [defprocessor]]\n"
                                   "            [app.demo-service.core.commands :as commands]))\n"
                                   "(defprocessor :demo erase-deleted-account-data\n"
                                   "  {:topics #{:user/deleted}\n"
                                   "   :grain.event-model/reads #{:demo/pending-erasures}\n"
                                   "   :grain.event-model/produces #{:demo/erase-account-data}}\n"
                                   "  [{:keys [event] :as ctx}]\n"
                                   "  (when-let [user-id (:user-id event)]\n"
                                   "    (commands/erase-account-data! ctx user-id))\n"
                                   "  {})\n")
            stale-proc-allowlist [{:rule :automation/processor-imperative-bare-return
                                   :file proc-path
                                   :target :demo/erase-deleted-account-data
                                   :issue :tracked-cleanup}]
            res (lint-fixture {proc-path internal-proc-src} stale-proc-allowlist)
            output (:output res)]
        (is (pos? (:exit res)) (str "Expected stale processor allowlist entry to fail:\n" output))
        (is (str/includes? output ":automation/processor-imperative-bare-return") output)
        (is (str/includes? output proc-path) output)
        (is (str/includes? output ":demo/erase-deleted-account-data") output)
        (is (re-find #"(?i)stale|remove|delete" output)
            (str "Expected stale/delete instruction in output:\n" output))))

    (testing "empty components directory passes with default allowlist"
      (with-fixture
        {}
        nil
        (fn [repo-dir _]
          (assert-clean (run-lint repo-dir) "empty components directory"))))

    (testing "malformed Clojure source fails gracefully with parse error"
      (let [res (lint-fixture {path "(ns app.demo-service.core.queries\n(defquery :demo broken"})]
        (is (pos? (:exit res)) (:output res))
        (is (str/includes? (:output res) "Cannot lint source") (:output res))))))

;; --- Default Allowlist And Live Repository ---

(deftest default-allowlist-audit-and-live-repo-verification
  (testing "scripts/lint.sh wires scripts/lint_event_modeling.bb into the parallel xargs block"
    (let [lint-sh (slurp (str (fs/path repo-root "scripts" "lint.sh")))]
      (is (str/includes? lint-sh "scripts/lint_event_modeling.bb")
          "Expected scripts/lint.sh to invoke scripts/lint_event_modeling.bb")))

  (testing "default allowlist starts empty in Grain Starter"
    (let [dump-res (run-lint repo-root "--dump-allowlist")]
      (is (zero? (:exit dump-res)) (:output dump-res))
      (let [entries (edn/read-string (:out dump-res))]
        (is (= [] entries)
            (str "Expected empty default allowlist [] from --dump-allowlist, got: " (pr-str entries))))))

  (testing "live repository passes cleanly with empty default allowlist"
    (assert-clean (run-lint repo-root) "live repository with default allowlist"))

  (testing "targeted single-file scans on live repository pass cleanly"
    (assert-clean
     (run-lint repo-root "components/user-service/src/app/user_service/core/commands.clj")
     "single-file commands.clj scan on live repository")
    (assert-clean
     (run-lint repo-root "components/user-service/src/app/user_service/core/event_model.clj")
     "single-file event_model.clj scan on live repository")))

(defn -main [& _args]
  (let [{:keys [fail error]} (t/run-tests 'lint-event-modeling-test)]
    (if (zero? (+ fail error)) 0 1)))

(when (= *file* (System/getProperty "babashka.file"))
  (System/exit (apply -main *command-line-args*)))
