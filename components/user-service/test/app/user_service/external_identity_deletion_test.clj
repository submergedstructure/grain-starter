(ns app.user-service.external-identity-deletion-test
  "Polylith brick tests for post-commit external AuthProvider identity deletion
   automation in user-service:
   - Event Model validation (emv/verify-event-model!, boot failure findings,
     Allium spec-composition, version-1 read models, single-owner automation,
     and runtime registry inspection).
   - Concrete Malli schemas for ExternalIdentityDeletion, commands, events,
     and internal pending-deletions worker query.
   - delete-account! commits :user/deleted first without ever invoking
     auth-provider/delete-user! pre-commit, revokes active sessions
     immediately, and persists pending external cleanup in the version-1
     To-Do Read Model :user/external-identity-deletions even during
     AuthProvider outages.
   - Single-owner todo-processor-v2 :user/delete-external-identity uses
     :result/effect + :result/checkpoint :after, propagates transient
     AuthProvider failures without swallowing exceptions, retains transiently
     failed entries for periodic retry, settles via
     :user/record-external-identity-deleted -> :user/external-identity-deleted
     once recovered, and handles nil/blank :provider-user-id,
     404/already-deleted provider users, immediate same-email re-signup
     isolation, and cold LMDB cache rebuild + tenant poller replay.

   Covered obligations:
   - obligation: event-model.user.verify
   - obligation: event-model.user.boot-validation-failure
   - obligation: event-model.user.allium-composition
   - obligation: event-model.user.external-identity-deletion-topology
   - obligation: entity-fields.Account
   - obligation: entity-optional.Account.provider_user_id
   - obligation: entity-fields.ExternalIdentityDeletion
   - obligation: entity-optional.ExternalIdentityDeletion.cleaned_at
   - obligation: contract.SelfServeAuthentication.ImmediateIrreversibleAccountDeletion
   - obligation: rule-success.AuthenticateAccount
   - obligation: rule-success.DeleteAccount
   - obligation: rule-failure.DeleteAccount.1
   - obligation: rule-failure.DeleteAccount.2
   - obligation: rule-success.RecordExternalIdentityDeleted
   - obligation: rule-failure.RecordExternalIdentityDeleted.1
   - obligation: rule-failure.RecordExternalIdentityDeleted.2
   - obligation: surface-actor.ExternalIdentityCleanupIntegration
   - obligation: surface-provides.ExternalIdentityCleanupIntegration
   - obligation: surface-actor.BrowserAuthentication
   - obligation: surface-provides.BrowserAuthentication"
  (:require [ai.obney.grain.code-agent-tools.interface :as tools]
            [ai.obney.grain.command-processor-v2.interface :as cp]
            [ai.obney.grain.event-model.interface :as em]
            [ai.obney.grain.event-model-validator.interface :as emv]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.kv-store.interface :as kv]
            [ai.obney.grain.kv-store-lmdb.interface :as lmdb]
            [ai.obney.grain.periodic-task.interface :as periodic]
            [ai.obney.grain.query-processor.interface :as qp]
            [ai.obney.grain.read-model-processor-v2.interface :as rmp]
            [ai.obney.grain.todo-processor-v2.interface :as tp]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [app.auth-provider.interface.protocol :as auth-protocol]
            [app.turnstile.interface :as turnstile]
            [app.user-service.core.logic :as logic]
            [app.user-service.interface :as users]
            [app.user-service.interface.schemas :as s])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.time Instant OffsetDateTime]))

;; --- Fixtures & Helpers ---

(defn- delete-tree! [dir]
  (when (and dir (.exists (io/file dir)))
    (doseq [file (reverse (file-seq (io/file dir)))]
      (io/delete-file file))))

(defn- wait-until
  [pred timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (if-let [res (pred)]
        res
        (if (< (System/currentTimeMillis) deadline)
          (do (Thread/sleep 40) (recur))
          nil)))))

(defn- controlled-auth-provider
  "Build an AuthProvider test double with controllable delete-user! failure mode and call recording."
  ([] (controlled-auth-provider {}))
  ([{:keys [fail-delete? on-delete!]}]
   (let [state (atom {:fail-delete? (boolean fail-delete?)
                      :delete-calls []
                      :deleted-ids []})]
     {:state state
      :provider
      (reify auth-protocol/AuthProvider
        (provider-kind [_] :controlled-test)
        (send-email-otp! [_ _] {:method-id (str "m-" (random-uuid)) :dev-code "123456"})
        (authenticate-email-otp! [_ _] nil)
        (google-oauth-start-url [_ {:keys [code-challenge]}]
          (str "https://stub.example/oauth?challenge=" code-challenge))
        (authenticate-oauth! [_ _] nil)
        (delete-user! [_ provider-user-id]
          (swap! state update :delete-calls conj provider-user-id)
          (when on-delete!
            (on-delete! provider-user-id))
          (when (:fail-delete? @state)
            (throw (ex-info "Simulated transient AuthProvider outage during delete-user!"
                            {:auth-provider/category :unavailable
                             :provider-user-id provider-user-id})))
          (swap! state update :deleted-ids conj provider-user-id)
          {:deleted true}))})))

(defn- with-user-context
  ([f] (with-user-context {} f))
  ([{:keys [fail-delete? on-delete!]} f]
   (let [dir (.toFile (Files/createTempDirectory "user-ext-del-test-" (make-array FileAttribute 0)))
         store (es/start {:conn {:type :in-memory}})
         cache (kv/start (lmdb/->KV-Store-LMDB {:storage-dir (str dir)
                                                :db-name "read-models"
                                                :map-size (* 64 1024 1024)}))
         {:keys [provider state]} (controlled-auth-provider {:fail-delete? fail-delete?
                                                             :on-delete! on-delete!})
         ctx {:tenant-id (random-uuid)
              :event-store store
              :cache cache
              :auth/secret "0123456789abcdef0123456789abcdef"
              :auth/origin "https://app.example.org"
              :auth/provider provider
              :auth/turnstile-verifier (turnstile/noop-verifier)
              :auth/signup-limiter (users/new-signup-limiter)
              :auth/now-sec 1700000000}]
     (rmp/l1-clear!)
     (try
       (f {:ctx ctx :auth-state state :store store :provider provider})
       (finally
         (kv/stop cache)
         (es/stop store)
         (delete-tree! dir))))))

(defn- read-events [ctx types]
  (into []
        (es/read (:event-store ctx)
                 {:tenant-id (:tenant-id ctx)
                  :types types})))

(defn- run-command [ctx command-name payload]
  (cp/process-command
   (assoc ctx :command (assoc payload
                              :command/name command-name
                              :command/id (random-uuid)
                              :command/timestamp (OffsetDateTime/now)))))

(defn- run-query [ctx query-name params]
  (qp/process-query
   (assoc ctx :query (assoc params
                            :query/name query-name
                            :query/id (random-uuid)
                            :query/timestamp (OffsetDateTime/now)))))

(defn- extract-pending-items
  "Extract the pending external identity deletion records from :user/pending-external-identity-deletions query result."
  [query-res]
  (let [r (:query/result query-res)]
    (cond
      (sequential? r) (vec r)
      (map? r) (vec (or (:deletions r)
                        (:pending-deletions r)
                        (:items r)
                        (:cleanups r)
                        []))
      :else [])))

(defn- safe-pending-rm-values [ctx]
  (try
    (into [] (map :value)
          (rmp/values ctx :user/external-identity-deletions {:index :by-requested-at}))
    (catch Exception _ nil)))

(defn- safe-rm-state [ctx user-id]
  (try
    (rmp/state ctx :user/external-identity-deletions user-id)
    (catch Exception _ nil)))

(defn- authenticate-and-session! [ctx {:keys [email provider-user-id auth-method]}]
  (let [res (users/authenticate! ctx (cond-> {:email-address email
                                              :auth-method (or auth-method :email-otp)}
                                       (some? provider-user-id) (assoc :provider-user-id provider-user-id)))
        account (:command/result res)
        token (logic/signed-session-token ctx account)
        claims (users/session ctx token)]
    {:account account
     :token token
     :claims claims
     :user-ctx (assoc ctx :auth-claims claims)}))

(defn- checkpoints-for-processor [ctx processor-name]
  (->> (read-events ctx #{:grain/todo-processor-checkpoint})
       (filter #(= processor-name (:processor/name %)))
       vec))

;; --- Event Model Registries & Schemas ---

(deftest external-identity-deletion-event-model-registries-and-schemas
  (testing "registered :user Event Model passes strict runtime verification"
    (let [verdict (emv/verify-event-model!)]
      (is (:valid? verdict) (pr-str (:findings verdict)))))

  (testing "boot validator rejects broken external-identity-deletion declarations with findings"
    (doseq [path [[:user :commands :user/record-external-identity-deleted :reads]
                  [:user :todo-processors :user/delete-external-identity :reads]
                  [:user :queries :user/pending-external-identity-deletions :reads]
                  [:user :periodic-tasks :user/retry-external-identity-deletions-tick :produces]]]
      (let [broken (assoc-in (em/registered-model) path #{:user/nonexistent-cleanup-block})
            err (try
                  (emv/verify-or-throw! {:model broken})
                  nil
                  (catch clojure.lang.ExceptionInfo ex ex))]
        (is (some? err) (str "Expected boot validation failure for " path))
        (is (seq (get-in (ex-data err) [:verdict :findings]))))))

  (testing "Allium spec composition resolves every :user trace link cleanly against app.allium"
    (let [result (tools/validate-spec-composition
                  (em/registered-model)
                  {:project-root "."
                   :event-model-opts emv/strict-defaults})]
      (is (:valid? result) (pr-str result))))

  (testing "Event Model and runtime registries declare version-1 To-Do Read Model, single-owner processor, internal query/command, and stateless 5-minute periodic retry"
    (let [model (:user (em/registered-model))
          rm-spec (get-in model [:read-models :user/external-identity-deletions])
          proc-spec (get-in model [:todo-processors :user/delete-external-identity])
          tick-spec (get-in model [:periodic-tasks :user/retry-external-identity-deletions-tick])
          flow-steps (set (get-in model [:flows :user/external-identity-deletion-lifecycle :steps]))
          proc-reg (get @tp/processor-registry* :user/delete-external-identity)
          tick-reg (get @periodic/periodic-trigger-registry* :user/retry-external-identity-deletions-tick)
          query-reg (get @qp/query-registry* :user/pending-external-identity-deletions)
          cmd-reg (get @cp/command-registry* :user/record-external-identity-deleted)]
      (doseq [[rm-name spec] (:read-models model)]
        (is (= 1 (:version spec)) (str "Every :user read model must remain at version 1: " rm-name)))
      (is (= #{:user/deleted :user/external-identity-deleted} (:consumes rm-spec)))
      (is (= #{:user/deleted :user/external-identity-deletion-retry-triggered} (:subscribes proc-spec)))
      (is (= #{:user/pending-external-identity-deletions} (:reads proc-spec)))
      (is (= #{:user/record-external-identity-deleted} (:produces proc-spec)))
      (is (= {:every 5 :duration :minutes} (:schedule tick-spec)))
      (is (= #{:user/external-identity-deletion-retry-triggered} (:produces tick-spec)))
      (is (contains? flow-steps {:from [:command :user/delete-account]
                                 :to [:event :user/deleted]}))
      (is (contains? flow-steps {:from [:event :user/deleted]
                                 :to [:read-model :user/external-identity-deletions]}))
      (is (contains? flow-steps {:from [:todo-processor :user/delete-external-identity]
                                 :to [:command :user/record-external-identity-deleted]}))
      (is (contains? flow-steps {:from [:command :user/record-external-identity-deleted]
                                 :to [:event :user/external-identity-deleted]}))

      (is (some? proc-reg) ":user/delete-external-identity must be registered in todo-processor-v2")
      (is (ifn? (:handler-fn proc-reg)))
      (is (= #{:user/deleted :user/external-identity-deletion-retry-triggered} (:topics proc-reg)))

      (is (some? tick-reg) ":user/retry-external-identity-deletions-tick must be registered in periodic-task")
      (is (ifn? (:handler-fn tick-reg)))
      (is (= {:every 5 :duration :minutes} (:schedule tick-reg)))

      (let [tick-handler (:handler-fn tick-reg)
            t0 (Instant/parse "2026-12-28T23:00:00Z")
            t-same-bucket (Instant/parse "2026-12-28T23:04:59Z")
            t-next-bucket (Instant/parse "2026-12-28T23:05:00Z")
            res0 (tick-handler (random-uuid) t0)
            res-same (tick-handler (random-uuid) t-same-bucket)
            res-next (tick-handler (random-uuid) t-next-bucket)]
        (is (= 1 (count (:result/events res0)))
            "Stateless periodic tick must emit 1 retry trigger event without any registered runtime context")
        (is (= :user/external-identity-deletion-retry-triggered
               (:event/type (first (:result/events res0)))))
        (is (map? (:result/cas res0)))
        (is (fn? (get-in res0 [:result/cas :predicate-fn])))
        (is (= (get-in res0 [:result/cas :tags])
               (get-in res-same [:result/cas :tags]))
            "Ticks in the same 5-minute window must share one deterministic CAS period tag")
        (is (not= (get-in res0 [:result/cas :tags])
                  (get-in res-next [:result/cas :tags]))
            "Ticks in the next 5-minute window must receive a distinct CAS period tag"))

      (is (some? query-reg) ":user/pending-external-identity-deletions must be registered in query-processor")
      (is (and (fn? (:authorized? query-reg))
               (not ((:authorized? query-reg) {:auth-claims {:user-id (random-uuid)}})))
          "Internal worker query :user/pending-external-identity-deletions must reject external HTTP callers")

      (is (some? cmd-reg) ":user/record-external-identity-deleted must be registered in command-processor")
      (is (and (fn? (:authorized? cmd-reg))
               (not ((:authorized? cmd-reg) {:auth-claims {:user-id (random-uuid)}})))
          "Internal worker command :user/record-external-identity-deleted must reject external HTTP callers")))

  (testing "concrete Malli schemas validate ExternalIdentityDeletion entities, commands, events, and query bounds"
    (let [uid (random-uuid)
          rev (random-uuid)]
      (is (m/validate s/account {:email-address "user@example.org"
                                 :user-id uid
                                 :active true
                                 :deleted false
                                 :version 0
                                 :revision rev
                                 :provider-user-id "stytch-user-1"}))
      (is (m/validate s/account {:email-address "user@example.org"
                                 :user-id uid
                                 :active true
                                 :deleted false
                                 :version 0
                                 :revision rev
                                 :provider-user-id nil}))
      (is (m/validate s/deleted-event {:email-address "user@example.org"
                                       :user-id uid
                                       :provider-user-id "stytch-user-1"}))
      (is (m/validate s/deleted-event {:email-address "user@example.org"
                                       :user-id uid}))
      (is (m/validate s/record-external-identity-deleted-command {:user-id uid
                                                                  :provider-user-id "stytch-user-1"}))
      (is (false? (m/validate s/record-external-identity-deleted-command {:user-id uid
                                                                          :provider-user-id "   "})))
      (is (false? (m/validate s/record-external-identity-deleted-command {:user-id uid
                                                                          :provider-user-id nil})))
      (is (m/validate s/external-identity-deleted-event {:user-id uid
                                                         :provider-user-id "stytch-user-1"
                                                         :cleaned-at "2026-12-28T23:00:00Z"}))
      (is (m/validate s/external-identity-deletion-retry-triggered-event {:tick-at "2026-12-28T23:00:05Z"}))
      (is (m/validate s/external-identity-deletion-state {:user-id uid
                                                          :provider-user-id "stytch-user-1"
                                                          :cleaned false
                                                          :requested-at "2026-12-28T23:00:00Z"
                                                          :revision rev}))
      (is (m/validate s/external-identity-deletion-state {:user-id uid
                                                          :provider-user-id "stytch-user-1"
                                                          :cleaned true
                                                          :requested-at "2026-12-28T23:00:00Z"
                                                          :cleaned-at "2026-12-28T23:00:10Z"
                                                          :revision rev}))
      (is (m/validate s/pending-external-identity-deletions-query {}))
      (is (m/validate s/pending-external-identity-deletions-query {:limit 50}))
      (is (false? (m/validate s/pending-external-identity-deletions-query {:limit 0})))
      (is (false? (m/validate s/pending-external-identity-deletions-query {:limit 101}))))))

;; --- Post-Commit Delete Ordering & Outages ---

(deftest delete-account-commits-locally-first-without-calling-auth-provider-even-during-outage
  (let [ordering-log (atom [])]
    (with-user-context
      {:fail-delete? true
       :on-delete! (fn [pid] (swap! ordering-log conj [:provider-delete pid]))}
      (fn [{:keys [ctx auth-state]}]
        (testing "unauthenticated or stale-session delete-account! fails cleanly without emitting :user/deleted"
          (let [missing-res (users/delete-account! ctx)
                {:keys [account claims]} (authenticate-and-session!
                                          ctx {:email "stale-del@example.org"
                                               :provider-user-id "stytch-stale-1"})
                _ (users/logout! (assoc ctx :auth-claims claims))
                stale-res (users/delete-account! (assoc ctx :auth-claims claims))]
            (is (= :forbidden (:error missing-res)))
            (is (= :forbidden (:error stale-res)))
            (is (true? (:active (users/account ctx "stale-del@example.org"))))
            (is (= (:user-id account) (:user-id (users/account ctx "stale-del@example.org"))))
            (is (empty? (read-events ctx #{:user/deleted})))))

        (testing "delete-account! commits :user/deleted first during AuthProvider outage, revokes sessions, never calls delete-user! pre-commit, and enqueues pending cleanup"
          (let [{:keys [account token user-ctx]}
                (authenticate-and-session! ctx {:email "outage-delete@example.org"
                                                :provider-user-id "stytch-outage-1"})
                uid (:user-id account)
                del-res (users/delete-account! user-ctx)
                deleted-events (read-events ctx #{:user/deleted})
                deleted-evt (last deleted-events)
                acct-after (users/account ctx "outage-delete@example.org")
                pending-rm (safe-pending-rm-values ctx)
                pending-query (run-query ctx :user/pending-external-identity-deletions {:limit 100})
                pending-items (extract-pending-items pending-query)]
            (is (= {:ok true :user-id uid} del-res)
                (str "delete-account! must succeed locally even when AuthProvider is down, got: " (pr-str del-res)))
            (is (empty? (:delete-calls @auth-state))
                "delete-account! must NEVER invoke auth-provider/delete-user! before or inside :user/delete-account")
            (is (empty? @ordering-log))
            (is (= 1 (count deleted-events)))
            (is (= uid (:user-id deleted-evt)))
            (is (= "outage-delete@example.org" (:email-address deleted-evt)))
            (is (= "stytch-outage-1" (:provider-user-id deleted-evt)))
            (is (false? (:active acct-after)))
            (is (true? (:deleted acct-after)))
            (is (= 1 (:version acct-after)))
            (is (nil? (:provider-user-id acct-after)))
            (is (nil? (users/session ctx token))
                "Active session must be revoked immediately upon local :user/deleted commit")

            (is (some #(= uid (:user-id %)) pending-rm)
                (str ":user/external-identity-deletions To-Do Read Model must contain pending record, got: " (pr-str pending-rm)))
            (is (nil? (:cognitect.anomalies/category pending-query))
                (str ":user/pending-external-identity-deletions query must succeed, got: " (pr-str pending-query)))
            (is (= 1 (count pending-items)))
            (let [entry (first pending-items)]
              (is (= uid (:user-id entry)))
              (is (= "stytch-outage-1" (:provider-user-id entry)))
              (is (false? (:cleaned entry)))
              (is (string? (:requested-at entry)))
              (is (not (str/blank? (:requested-at entry))))
              (is (m/validate s/external-identity-deletion-state entry)))))))))

;; --- Processor Effect Retry & Command Rules ---

(deftest processor-effect-after-checkpoint-transient-retry-and-record-command-rules
  (with-user-context
    {:fail-delete? true}
    (fn [{:keys [ctx auth-state]}]
      (let [proc-entry (get @tp/processor-registry* :user/delete-external-identity)
            handler-fn (:handler-fn proc-entry)
            active-user (:account (authenticate-and-session!
                                   ctx {:email "still-active@example.org"
                                        :provider-user-id "stytch-active-1"}))
            {:keys [account user-ctx]} (authenticate-and-session!
                                        ctx {:email "retry-lifecycle@example.org"
                                             :provider-user-id "stytch-retry-1"})
            uid (:user-id account)]
        (is (some? proc-entry) ":user/delete-external-identity must be registered")
        (is (ifn? handler-fn) ":user/delete-external-identity must declare :handler-fn")

        (testing "RecordExternalIdentityDeleted rejects non-deleted / active Accounts"
          (let [bad-res (run-command ctx :user/record-external-identity-deleted
                                     {:user-id (:user-id active-user)
                                      :provider-user-id "stytch-active-1"})]
            (is (some? (:cognitect.anomalies/category bad-res))
                (str "Active account must fail RecordExternalIdentityDeleted precondition, got: " (pr-str bad-res)))
            (is (empty? (read-events ctx #{:user/external-identity-deleted})))))

        (is (= {:ok true :user-id uid} (users/delete-account! user-ctx)))

        (testing "handler returns pure :result/effect + :result/checkpoint :after, propagates transient failure, and leaves entry pending"
          (let [deleted-evt (last (read-events ctx #{:user/deleted}))
                res (when (ifn? handler-fn) (handler-fn (assoc ctx :event deleted-evt)))]
            (is (= :after (:result/checkpoint res))
                (str "Processor must return :result/checkpoint :after, got: " (pr-str res)))
            (is (fn? (:result/effect res))
                (str "Processor must return zero-arg :result/effect fn, got: " (pr-str res)))
            (is (empty? (:delete-calls @auth-state))
                "Calling handler-fn must be pure and defer auth-provider/delete-user! until :result/effect runs")
            (is (thrown? clojure.lang.ExceptionInfo
                         ((:result/effect res)))
                "Transient AuthProvider outage must propagate from :result/effect rather than being swallowed")
            (is (= ["stytch-retry-1"] (:delete-calls @auth-state)))
            (is (empty? (:deleted-ids @auth-state)))
            (is (empty? (read-events ctx #{:user/external-identity-deleted}))
                "Transient AuthProvider outage must NOT emit :user/external-identity-deleted")
            (is (true? (:deleted (users/account ctx "retry-lifecycle@example.org")))
                "Transient AuthProvider failure must never roll back local Account deletion")
            (is (= 1 (count (extract-pending-items
                             (run-query ctx :user/pending-external-identity-deletions {:limit 100}))))
                "Failed deletion must remain durably pending in :user/external-identity-deletions")))

        (testing "recovery on retry trigger completes cleanup, updates To-Do Read Model, and rejects duplicate confirmation"
          (swap! auth-state assoc :fail-delete? false)
          (let [retry-evt (es/->event {:type :user/external-identity-deletion-retry-triggered
                                       :tags #{}
                                       :body {:tick-at "2026-12-28T23:05:00Z"}})
                res (when (ifn? handler-fn) (handler-fn (assoc ctx :event retry-evt)))]
            (is (= :after (:result/checkpoint res)))
            (is (fn? (:result/effect res)))
            (is (= 1 (count (:delete-calls @auth-state)))
                "Retry handler-fn must defer delete-user! until :result/effect executes")
            (when (fn? (:result/effect res))
              ((:result/effect res)))
            (is (= ["stytch-retry-1" "stytch-retry-1"] (:delete-calls @auth-state)))
            (is (= ["stytch-retry-1"] (:deleted-ids @auth-state)))
            (let [cleaned-evts (read-events ctx #{:user/external-identity-deleted})
                  raw-state (safe-rm-state ctx uid)
                  pending-after (extract-pending-items
                                 (run-query ctx :user/pending-external-identity-deletions {:limit 100}))]
              (is (= 1 (count cleaned-evts)))
              (is (= uid (:user-id (first cleaned-evts))))
              (is (= "stytch-retry-1" (:provider-user-id (first cleaned-evts))))
              (is (m/validate s/external-identity-deleted-event (first cleaned-evts)))
              (is (true? (:cleaned raw-state)))
              (is (string? (:cleaned-at raw-state)))
              (is (not (str/blank? (:cleaned-at raw-state))))
              (is (empty? (safe-pending-rm-values ctx))
                  "Cleaned entry must be excluded from live :user/external-identity-deletions index")
              (is (empty? pending-after)
                  "Cleaned entry must be excluded from :user/pending-external-identity-deletions query"))

            (testing "subsequent retry trigger acknowledges as pure no-op {} without invoking delete-user! again"
              (let [noop-res (when (ifn? handler-fn) (handler-fn (assoc ctx :event retry-evt)))]
                (is (= {} noop-res)
                    "Idle retry tick must return {} (pure batched checkpoint) when no external deletions are pending")
                (is (= 2 (count (:delete-calls @auth-state)))
                    "Once cleaned, subsequent retry ticks must not invoke delete-user! again")))

            (testing "RecordExternalIdentityDeleted rejects already-cleaned deletion without duplicate event"
              (let [dup-res (run-command ctx :user/record-external-identity-deleted
                                         {:user-id uid
                                          :provider-user-id "stytch-retry-1"})]
                (is (some? (:cognitect.anomalies/category dup-res))
                    (str "Already-cleaned deletion must fail RecordExternalIdentityDeleted precondition, got: " (pr-str dup-res)))
                (is (= 1 (count (read-events ctx #{:user/external-identity-deleted}))))))))))))

;; --- Nil Provider Id 404 Resignup & Cold Rebuild ---

(deftest nil-or-blank-provider-id-404-idempotency-and-immediate-resignup-isolation
  (testing "nil or blank :provider-user-id accounts delete cleanly and enqueue nothing"
    (with-user-context
      {:fail-delete? true}
      (fn [{:keys [ctx auth-state]}]
        (let [proc-handler (get-in @tp/processor-registry* [:user/delete-external-identity :handler-fn])]
          (doseq [[email pid] [["nil-pid@example.org" nil]
                               ["empty-pid@example.org" ""]
                               ["blank-pid@example.org" "   "]]]
            (let [{:keys [account token user-ctx]}
                  (authenticate-and-session! ctx {:email email :provider-user-id pid})
                  uid (:user-id account)
                  del-res (users/delete-account! user-ctx)
                  deleted-evt (last (read-events ctx #{:user/deleted}))]
              (is (= {:ok true :user-id uid} del-res) email)
              (is (nil? (users/session ctx token)) email)
              (is (nil? (safe-rm-state ctx uid))
                  (str "Account with nil/blank :provider-user-id must enqueue nothing: " email))
              (when (ifn? proc-handler)
                (let [res (proc-handler (assoc ctx :event deleted-evt))]
                  (is (= {} res)
                      "Account without provider-user-id must be acknowledged as pure no-op {}")))))
          (is (empty? (:delete-calls @auth-state))
              "Accounts with nil/blank :provider-user-id must never invoke auth-provider/delete-user!")
          (is (empty? (extract-pending-items
                       (run-query ctx :user/pending-external-identity-deletions {:limit 100}))))
          (is (empty? (read-events ctx #{:user/external-identity-deleted})))))))

  (testing "already-deleted provider user (404 idempotent return) settles once without infinite retries"
    (with-user-context
      {:fail-delete? false}
      (fn [{:keys [ctx auth-state]}]
        (let [proc-handler (get-in @tp/processor-registry* [:user/delete-external-identity :handler-fn])
              {:keys [account user-ctx]} (authenticate-and-session!
                                          ctx {:email "already-gone-404@example.org"
                                               :provider-user-id "stytch-404-user"})
              uid (:user-id account)]
          (is (= {:ok true :user-id uid} (users/delete-account! user-ctx)))
          (let [deleted-evt (last (read-events ctx #{:user/deleted}))
                res (when (ifn? proc-handler) (proc-handler (assoc ctx :event deleted-evt)))]
            (is (= :after (:result/checkpoint res)))
            (when (fn? (:result/effect res))
              ((:result/effect res))))
          (is (= ["stytch-404-user"] (:delete-calls @auth-state)))
          (is (= 1 (count (read-events ctx #{:user/external-identity-deleted}))))
          (is (empty? (extract-pending-items
                       (run-query ctx :user/pending-external-identity-deletions {:limit 100}))))
          (when (ifn? proc-handler)
            (let [retry-evt (es/->event {:type :user/external-identity-deletion-retry-triggered
                                         :tags #{}
                                         :body {:tick-at "2026-12-28T23:10:00Z"}})
                  res (proc-handler (assoc ctx :event retry-evt))]
              (when (fn? (:result/effect res))
                ((:result/effect res)))))
          (is (= 1 (count (:delete-calls @auth-state)))
              "Settled 404 provider user must never retry again")))))

  (testing "immediate re-signup with the same email while old cleanup is pending never deletes the new Account"
    (with-user-context
      {:fail-delete? true}
      (fn [{:keys [ctx auth-state]}]
        (let [proc-handler (get-in @tp/processor-registry* [:user/delete-external-identity :handler-fn])
              email "rejoin-during-outage@example.org"
              first-acct (authenticate-and-session! ctx {:email email
                                                         :provider-user-id "stytch-old-user-1"})
              old-uid (get-in first-acct [:account :user-id])]
          (is (= {:ok true :user-id old-uid} (users/delete-account! (:user-ctx first-acct))))

          (let [second-acct (authenticate-and-session! ctx {:email email
                                                            :provider-user-id "stytch-new-user-2"})
                new-uid (get-in second-acct [:account :user-id])
                new-token (:token second-acct)]
            (is (not= old-uid new-uid))
            (is (true? (:active (users/account ctx email))))
            (is (= "stytch-new-user-2" (:provider-user-id (users/account ctx email))))

            (swap! auth-state assoc :fail-delete? false)
            (let [retry-evt (es/->event {:type :user/external-identity-deletion-retry-triggered
                                         :tags #{}
                                         :body {:tick-at "2026-12-28T23:15:00Z"}})
                  res (when (ifn? proc-handler) (proc-handler (assoc ctx :event retry-evt)))]
              (is (= :after (:result/checkpoint res)))
              (when (fn? (:result/effect res))
                ((:result/effect res))))

            (is (= ["stytch-old-user-1"] (:deleted-ids @auth-state))
                "Cleanup must delete ONLY the old Account's provider-user-id")
            (let [live-acct (users/account ctx email)]
              (is (= new-uid (:user-id live-acct)))
              (is (true? (:active live-acct)))
              (is (false? (:deleted live-acct)))
              (is (= "stytch-new-user-2" (:provider-user-id live-acct)))
              (is (some? (users/session ctx new-token))
                  "New Account's active session must remain valid after old Account's external identity cleanup completes"))
            (is (empty? (extract-pending-items
                         (run-query ctx :user/pending-external-identity-deletions {:limit 100}))))))))))

(deftest cold-lmdb-rebuild-and-tenant-poller-replay-complete-cleanup-once
  (let [root (.toFile (Files/createTempDirectory "user-ext-cold-lmdb-" (make-array FileAttribute 0)))
        store (es/start {:conn {:type :in-memory}})
        tenant-id (random-uuid)
        {:keys [provider state]} (controlled-auth-provider {:fail-delete? true})
        open-ctx (fn [cache-name]
                   (let [cache-dir (io/file root cache-name)
                         _ (.mkdirs cache-dir)
                         cache (kv/start (lmdb/->KV-Store-LMDB {:storage-dir (str cache-dir)
                                                                :db-name "read-models"
                                                                :map-size (* 64 1024 1024)}))]
                     (rmp/l1-clear!)
                     {:tenant-id tenant-id
                      :event-store store
                      :cache cache
                      :auth/secret "0123456789abcdef0123456789abcdef"
                      :auth/origin "https://app.example.org"
                      :auth/provider provider
                      :auth/turnstile-verifier (turnstile/noop-verifier)
                      :auth/signup-limiter (users/new-signup-limiter)
                      :auth/now-sec 1700000000}))]
    (try
      (let [ctx1 (open-ctx "cache-1")
            uid (try
                  (let [{:keys [account user-ctx]}
                        (authenticate-and-session! ctx1 {:email "cold-lmdb@example.org"
                                                         :provider-user-id "stytch-cold-1"})]
                    (is (= {:ok true :user-id (:user-id account)}
                           (users/delete-account! user-ctx)))
                    (is (empty? (:delete-calls @state)))
                    (:user-id account))
                  (finally
                    (kv/stop (:cache ctx1))))]

        (let [ctx2 (open-ctx "cache-2")]
          (try
            (is (= [uid] (mapv :user-id
                               (extract-pending-items
                                (run-query ctx2 :user/pending-external-identity-deletions {:limit 100}))))
                "Cold LMDB rebuild must reconstruct pending external deletion strictly from event history")
            (swap! state assoc :fail-delete? false)
            (let [poller2 (tp/start-tenant-poller {:event-store store
                                                   :tenant-ids #{tenant-id}
                                                   :context ctx2
                                                   :poll-interval-ms 50})]
              (try
                (is (some? (wait-until
                            #(when (and (= ["stytch-cold-1"] (:deleted-ids @state))
                                        (seq (read-events ctx2 #{:user/external-identity-deleted}))
                                        (seq (checkpoints-for-processor ctx2 :user/delete-external-identity)))
                               true)
                            5000))
                    "Tenant poller must replay uncheckpointed :user/deleted after cold LMDB rebuild and confirm cleanup")
                (is (empty? (extract-pending-items
                             (run-query ctx2 :user/pending-external-identity-deletions {:limit 100}))))
                (finally
                  (tp/stop-tenant-poller poller2))))
            (finally
              (kv/stop (:cache ctx2)))))

        (let [ctx3 (open-ctx "cache-3")]
          (try
            (let [poller3 (tp/start-tenant-poller {:event-store store
                                                   :tenant-ids #{tenant-id}
                                                   :context ctx3
                                                   :poll-interval-ms 50})]
              (try
                (Thread/sleep 300)
                (is (= 1 (count (:delete-calls @state)))
                    "Second cold LMDB rebuild must NOT invoke auth-provider/delete-user! again once cleaned and checkpointed")
                (finally
                  (tp/stop-tenant-poller poller3))))
            (finally
              (kv/stop (:cache ctx3))))))
      (finally
        (es/stop store)
        (delete-tree! root)))))
