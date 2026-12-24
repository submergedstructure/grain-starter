(ns app.user-service.core.event-model
  (:require [ai.obney.grain.event-model.interface :refer [defeventmodel]]
            [app.user-service.core.events :as events]
            [app.user-service.interface.schemas :as s]))

(defeventmodel :user
  {:description "Self-serve authentication (Google OAuth & Email 6-digit OTP via Stytch or local dev provider), Cloudflare Turnstile (Managed) OTP hardening, disposable email domain rejection, per-network new-account pacing, structured Operator abuse signals, operator deactivation, and self-serve account deletion."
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
    {:description "DeleteAccount"
     :schema s/delete-account
     :reads #{:user/accounts}
     :produces #{:user/deleted}
     :grain/allium [{:spec "app.allium"
                     :kind :rule
                     :name "DeleteAccount"}]}}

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
    {:description "The user permanently deleted their account."
     :schema s/deleted-event}}

   :read-models
   {:user/accounts
    {:description "Identity, active/deleted status, session generation, and external auth provider link per email."
     :consumes events/types
     :version 1
     :schema s/account}}})
