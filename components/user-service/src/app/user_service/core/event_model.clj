(ns app.user-service.core.event-model
  (:require [ai.obney.grain.event-model.interface :refer [defeventmodel]]
            [app.user-service.core.events :as events]
            [app.user-service.interface.schemas :as s]))

(defeventmodel :user
  {:description "Self-serve authentication (Google OAuth & Email 6-digit OTP via Stytch or local dev provider), Cloudflare Turnstile (Managed) OTP hardening, disposable email domain rejection, per-network new-account pacing, structured Operator abuse signals, operator deactivation, and self-serve account deletion with post-commit external AuthProvider identity deletion automation (version-1 To-Do Read Model, single-owner todo-processor-v2 using :result/effect + :result/checkpoint :after, and a disjoint stateless :result/cas-guarded 5-minute periodic retry trigger)."
   :commands
   {:user/authenticate
    {:description "AuthenticateAccount — unify existing active accounts by verified lowercase email (never restricted or counted by per-network signup pacing) or create a fresh account subject to disposable-email rejection (Email OTP) and generous rolling per-network new-account pacing (with extra Google OAuth headroom)."
     :schema s/authenticate-command
     :reads #{:user/accounts}
     :produces #{:user/authenticated}
     :grain/allium [{:spec "app.allium"
                     :kind :rule
                     :name "AuthenticateAccount"}]}

    :user/deactivate
    {:description "DeactivateAccount"
     :schema s/address
     :reads #{:user/accounts}
     :produces #{:user/deactivated}
     :grain/allium [{:spec "app.allium"
                     :kind :rule
                     :name "DeactivateAccount"}]}

    :user/logout
    {:description "Logout"
     :schema s/logout
     :reads #{:user/accounts}
     :produces #{:user/logged-out}
     :grain/allium [{:spec "app.allium"
                     :kind :rule
                     :name "Logout"}]}

    :user/delete-account
    {:description "DeleteAccount — permanently delete the authenticated user's account locally first, immediately revoking all sessions and emitting :user/deleted (carrying any linked :provider-user-id so the post-commit external-identity-deletion automation removes the external AuthProvider user asynchronously without blocking local deletion)."
     :schema s/delete-account
     :reads #{:user/accounts}
     :produces #{:user/deleted}
     :grain/allium [{:spec "app.allium"
                     :kind :rule
                     :name "DeleteAccount"}]}

    :user/record-external-identity-deleted
    {:description "RecordExternalIdentityDeleted — internal worker command confirming that the external AuthProvider identity for a permanently deleted Account has been removed (treating already-absent 404 provider users idempotently) and clearing the pending item from :user/external-identity-deletions."
     :schema s/record-external-identity-deleted-command
     :reads #{:user/external-identity-deletions}
     :produces #{:user/external-identity-deleted}
     :grain/allium [{:spec "app.allium"
                     :kind :rule
                     :name "RecordExternalIdentityDeleted"}]}}

   :events
   {:user/authenticated
    {:description "A user signed in with a verified email address."
     :schema s/authenticated-event}

    :user/deactivated
    {:description "The account was disabled by an operator."
     :schema s/identity-fields}

    :user/logged-out
    {:description "All current sessions were revoked."
     :schema s/identity-fields}

    :user/deleted
    {:description "The user permanently deleted their account (carrying any linked external AuthProvider :provider-user-id for post-commit external cleanup)."
     :schema s/deleted-event}

    :user/external-identity-deleted
    {:description "External AuthProvider identity deletion was confirmed for a permanently deleted Account."
     :schema s/external-identity-deleted-event}

    :user/external-identity-deletion-retry-triggered
    {:description "Stateless periodic trigger event emitted at most once per 5-minute period across nodes (guarded by :result/cas), prompting :user/delete-external-identity to retry any pending external AuthProvider deletions (or acknowledge as a no-op when idle)."
     :schema s/external-identity-deletion-retry-triggered-event}}

   :read-models
   {:user/accounts
    {:description "Identity, active/deleted status, session generation, and external auth provider link per email."
     :consumes events/types
     :version 1
     :schema s/account}

    :user/external-identity-deletions
    {:description "Version-1 To-Do Read Model tracking pending external AuthProvider identity deletions for permanently deleted Accounts carrying a non-blank :provider-user-id until confirmed deleted via :user/external-identity-deleted, automatically excluding cleaned items from live pending queries."
     :consumes #{:user/deleted :user/external-identity-deleted}
     :version 1
     :schema s/external-identity-deletion-state}}

   :queries
   {:user/pending-external-identity-deletions
    {:description "Internal worker query returning pending external AuthProvider identity deletions from :user/external-identity-deletions for the single-owner :user/delete-external-identity automation."
     :schema s/pending-external-identity-deletions-query
     :reads #{:user/external-identity-deletions}}}

   :periodic-tasks
   {:user/retry-external-identity-deletions-tick
    {:description "Stateless Grain periodic trigger emitting a :result/cas-guarded retry event every 5 minutes (at most once per period across nodes, requiring no in-process context registry), enabling automatic recovery after transient AuthProvider outages and across process restarts."
     :schedule {:every 5 :duration :minutes}
     :produces #{:user/external-identity-deletion-retry-triggered}}}

   :todo-processors
   {:user/delete-external-identity
    {:description "Single-owner external AuthProvider identity deletion automation: subscribed to :user/deleted and :user/external-identity-deletion-retry-triggered, reads pending deletions via :user/pending-external-identity-deletions, executes auth-provider/delete-user! via Grain todo-processor-v2 :result/effect + :result/checkpoint :after (treating already-absent 404 provider users idempotently), and records completion via :user/record-external-identity-deleted while leaving transiently failed items durably pending in :user/external-identity-deletions for automatic periodic retry without blocking or rolling back local Account deletion."
     :subscribes #{:user/deleted
                   :user/external-identity-deletion-retry-triggered}
     :reads #{:user/pending-external-identity-deletions}
     :produces #{:user/record-external-identity-deleted}}}

   :flows
   {:user/external-identity-deletion-lifecycle
    {:description "Self-serve permanent Account deletion commits :user/deleted first (immediately revoking all active sessions), projects any linked non-blank :provider-user-id into the version-1 To-Do Read Model :user/external-identity-deletions, and drives the single-owner post-commit :user/delete-external-identity automation (with a disjoint stateless :result/cas-guarded 5-minute periodic retry trigger via :user/retry-external-identity-deletions-tick that the processor acknowledges as a no-op when idle) to delete the external AuthProvider user idempotently via :result/effect + :result/checkpoint :after and confirm completion through :user/record-external-identity-deleted -> :user/external-identity-deleted."
     :steps [{:from nil :to [:command :user/delete-account]}
             {:from [:command :user/delete-account] :to [:event :user/deleted]}
             {:from [:event :user/deleted] :to [:read-model :user/accounts]}
             {:from [:event :user/deleted] :to [:read-model :user/external-identity-deletions]}
             {:from nil :to [:periodic-task :user/retry-external-identity-deletions-tick]}
             {:from [:periodic-task :user/retry-external-identity-deletions-tick] :to [:event :user/external-identity-deletion-retry-triggered]}
             {:from [:read-model :user/external-identity-deletions] :to [:query :user/pending-external-identity-deletions]}
             {:from [:query :user/pending-external-identity-deletions] :to [:todo-processor :user/delete-external-identity]}
             {:from [:todo-processor :user/delete-external-identity] :to [:command :user/record-external-identity-deleted]}
             {:from [:command :user/record-external-identity-deleted] :to [:event :user/external-identity-deleted]}
             {:from [:event :user/external-identity-deleted] :to [:read-model :user/external-identity-deletions]}]}}})
