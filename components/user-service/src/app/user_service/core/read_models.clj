(ns app.user-service.core.read-models
  (:require [ai.obney.grain.read-model-processor-v2.interface :as rmp]
            [app.jwt.interface :as jwt]
            [app.user-service.core.events :as events]
            [app.user-service.core.logic :as logic]
            [app.user-service.interface.schemas :as s]))

(rmp/defreadmodel :user accounts
  {:version 1 :key :email-address :events events/types :state-schema s/account}
  "Current identity, active/deleted status, session generation, and external auth provider link per email."
  [state event]
  (logic/account-state state event))

(defn account
  "Look up the raw account state for an email address, including deactivated or deleted records."
  [ctx email]
  (when-let [address (logic/normalize email)]
    (rmp/value ctx :user/accounts address)))

(defn active-account
  "Look up an active, non-deleted account for email."
  [ctx email]
  (let [user (account ctx email)]
    (when (logic/active-account? user)
      user)))

(defn session
  "Verify a signed session token against live account state, returning claims and an optional refreshed token."
  [ctx token]
  (let [now-sec (logic/now ctx)]
    (when-let [claims (jwt/claims (:auth/secret ctx) "session" (:tenant-id ctx) token now-sec)]
      (let [user (account ctx (:email claims))]
        (when (and (logic/active-account? user)
                   (= (:user-id claims) (str (:user-id user)))
                   (= (:version claims) (:version user)))
          {:user-id (:user-id user)
           :email (:email-address user)
           :tenant-id (:tenant-id ctx)
           :token-version (:version user)
           :provider-user-id (:provider-user-id user)
           :refresh-token (when (logic/session-needs-refresh? claims now-sec)
                            (logic/signed-session-token ctx user))})))))
