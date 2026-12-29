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

(rmp/defreadmodel :user external-identity-deletions
  {:events events/external-identity-deletion-types
   :version 1
   :route logic/external-identity-deletion-route
   :state-schema s/external-identity-deletion-state
   :include? (fn [state] (not (:cleaned state)))
   :indexes {:by-requested-at (rmp/order-key [:requested-at :user-id])}}
  "Pending external AuthProvider identity deletion queue for permanently deleted Accounts carrying a linked :provider-user-id."
  [state event]
  (logic/external-identity-deletion-state state event))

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

(defn external-identity-deletion-record
  "Look up the raw reducer state for a deleted Account's external AuthProvider identity deletion."
  [ctx user-id]
  (when (uuid? user-id)
    (rmp/state ctx :user/external-identity-deletions user-id)))

(defn pending-external-identity-deletions
  "Return deleted Accounts whose external AuthProvider identity deletion is still pending."
  ([ctx] (pending-external-identity-deletions ctx {}))
  ([ctx {:keys [limit]}]
   (let [items (into [] (map :value)
                     (rmp/values ctx :user/external-identity-deletions {:index :by-requested-at}))
         bounded (if (and (integer? limit) (pos? limit))
                   (subvec items 0 (min limit (count items)))
                   items)]
     {:deletions bounded})))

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
