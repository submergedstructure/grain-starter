(ns app.user-service.core.commands
  (:require [ai.obney.grain.command-processor-v2.interface :as cp :refer [defcommand]]
            [ai.obney.grain.time.interface :as time]
            [clojure.string :as str]
            [app.auth-provider.interface :as auth-provider]
            [app.user-service.core.logic :as logic]
            [app.user-service.core.read-models :as reads]))

(defcommand :user authenticate
  {:authorized? (constantly false)
   :grain.event-model/reads #{:user/accounts}
   :grain.event-model/produces #{:user/authenticated}}
  "Authenticate a user by verified email address, unifying active accounts or creating a fresh account."
  [{:keys [command] :as ctx}]
  (if-let [address (logic/normalize (:email-address command))]
    (let [existing (reads/account ctx address)
          provider-user-id (:provider-user-id command)
          auth-method (:auth-method command)]
      (cond
        (logic/deactivated-account? existing)
        {:cognitect.anomalies/category :cognitect.anomalies/forbidden
         :cognitect.anomalies/message "This account has been deactivated."}

        (logic/active-account? existing)
        (let [updated (cond-> existing
                        provider-user-id (assoc :provider-user-id provider-user-id))]
          (assoc (logic/transition existing :user/authenticated
                                   (cond-> {:user-id (:user-id existing)
                                            :email-address address
                                            :auth-method auth-method
                                            :created false}
                                     provider-user-id (assoc :provider-user-id provider-user-id)))
                 :command/result updated))

        :else
        (let [new-id (random-uuid)
              created-account (cond-> {:user-id new-id
                                       :email-address address
                                       :active true
                                       :deleted false
                                       :version 0}
                                provider-user-id (assoc :provider-user-id provider-user-id))]
          (assoc (logic/transition existing :user/authenticated
                                   (cond-> {:user-id new-id
                                            :email-address address
                                            :auth-method auth-method
                                            :created true}
                                     provider-user-id (assoc :provider-user-id provider-user-id)))
                 :command/result created-account))))
    {:cognitect.anomalies/category :cognitect.anomalies/incorrect
     :cognitect.anomalies/message "Enter a valid email address."}))

(defcommand :user deactivate
  {:authorized? (constantly false)
   :grain.event-model/reads #{:user/accounts}
   :grain.event-model/produces #{:user/deactivated}}
  "Disable an active account and revoke all active sessions."
  [{:keys [command] :as ctx}]
  (let [user (reads/account ctx (:email-address command))]
    (if (logic/active-account? user)
      (logic/transition user :user/deactivated (select-keys user [:user-id :email-address]))
      {})))

(defcommand :user logout
  {:authorized? (constantly false)
   :grain.event-model/reads #{:user/accounts}
   :grain.event-model/produces #{:user/logged-out}}
  "Invalidate all current sessions for the authenticated account."
  [{:keys [auth-claims] :as ctx}]
  (let [user (reads/account ctx (:email auth-claims))]
    (if (and (logic/active-account? user)
             (= (:user-id auth-claims) (:user-id user))
             (= (:token-version auth-claims) (:version user)))
      (logic/transition user :user/logged-out (select-keys user [:user-id :email-address]))
      {})))

(defcommand :user delete-account
  {:authorized? (constantly false)
   :grain.event-model/reads #{:user/accounts}
   :grain.event-model/produces #{:user/deleted}}
  "Permanently delete the authenticated user's account and revoke all sessions."
  [{:keys [auth-claims] :as ctx}]
  (let [user (reads/account ctx (:email auth-claims))]
    (if (and (logic/active-account? user)
             (= (:user-id auth-claims) (:user-id user))
             (= (:token-version auth-claims) (:version user)))
      (assoc (logic/transition user :user/deleted
                               (cond-> (select-keys user [:user-id :email-address])
                                 (:provider-user-id user)
                                 (assoc :provider-user-id (:provider-user-id user))))
             :command/result {:deleted true :user-id (:user-id user)})
      {:cognitect.anomalies/category :cognitect.anomalies/forbidden
       :cognitect.anomalies/message "Sign in to delete your account."})))

(defcommand :user record-external-identity-deleted
  {:authorized? (constantly false)
   :grain.event-model/reads #{:user/external-identity-deletions}
   :grain.event-model/produces #{:user/external-identity-deleted}}
  "Internal worker command confirming that the external AuthProvider identity for a permanently deleted Account has been removed."
  [{:keys [command] :as ctx}]
  (let [user-id (:user-id command)
        provider-user-id (some-> (:provider-user-id command) str/trim)
        existing (reads/external-identity-deletion-record ctx user-id)]
    (cond
      (nil? existing)
      {:cognitect.anomalies/category :cognitect.anomalies/not-found
       :cognitect.anomalies/message "Pending external identity deletion not found."}

      (:cleaned existing)
      {:cognitect.anomalies/category :cognitect.anomalies/conflict
       :cognitect.anomalies/message "External identity deletion was already confirmed."}

      (not= provider-user-id (:provider-user-id existing))
      {:cognitect.anomalies/category :cognitect.anomalies/incorrect
       :cognitect.anomalies/message "External provider user ID does not match the pending deletion."}

      :else
      (logic/external-identity-deleted-transition
       existing
       {:provider-user-id (:provider-user-id existing)
        :cleaned-at (logic/now-iso-string ctx)}))))

(defn invoke
  "Process a user-service command with generated command metadata."
  [ctx op payload]
  (cp/process-command
   (assoc ctx :command (assoc payload
                              :command/name op
                              :command/id (random-uuid)
                              :command/timestamp (time/now)))))

(defn authenticate!
  "Record a verified sign-in for email and return the command result."
  [ctx {:keys [email-address provider-user-id auth-method]}]
  (invoke ctx :user/authenticate
          (cond-> {:email-address email-address
                   :auth-method auth-method}
            provider-user-id (assoc :provider-user-id provider-user-id))))

(defn deactivate!
  "Operator action to deactivate an account by email address."
  [ctx email]
  (invoke ctx :user/deactivate {:email-address email}))

(defn logout!
  "Revoke all active sessions for the authenticated account in ctx."
  [ctx]
  (invoke ctx :user/logout {}))

(defn start-email-otp!
  "Verify Turnstile when configured, validate email, enforce deactivation, disposable-domain
   rejection, per-network new-Account pacing, and resend throttling, send a 6-digit OTP via
   AuthProvider, and return a signed challenge cookie token."
  ([ctx email existing-challenge-token return-to]
   (start-email-otp! ctx email existing-challenge-token return-to {}))
  ([ctx email existing-challenge-token return-to {:keys [turnstile-token headers remote-addr]}]
   (let [safe-target (logic/safe-return-to return-to)
         now-sec (logic/now ctx)
         net-ctx (logic/extract-network-context ctx headers remote-addr)
         turnstile-check (logic/verify-turnstile-for-otp! ctx turnstile-token net-ctx email safe-target)]
     (if-not (:ok turnstile-check)
       turnstile-check
       (if-let [address (logic/normalize email)]
         (let [existing (reads/account ctx address)
               existing-active? (logic/active-account? existing)
               prior (when (seq existing-challenge-token)
                       (logic/verify-otp-challenge-token ctx existing-challenge-token))
               remaining (when (and prior (= address (:email prior)))
                           (logic/resend-cooldown-remaining (:sent-at prior) now-sec))
               limiter (:auth/signup-limiter ctx)
               recent-new (when-not existing-active?
                            (logic/recent-new-accounts limiter (:bucket-key net-ctx) now-sec))
               pacing (logic/evaluate-signup-network-pacing
                       {:auth-method :email-otp
                        :existing-active-account? existing-active?
                        :recent-new-accounts (or recent-new 0)})]
           (cond
             (logic/deactivated-account? existing)
             {:error :deactivated
              :email address
              :return-to safe-target
              :message "This account has been deactivated and cannot sign in."}

             (and (not existing-active?) (logic/disposable-email-domain? address))
             (let [domain (logic/email-domain address)
                   burst-count (logic/record-disposable-rejection! limiter (:bucket-key net-ctx) now-sec)
                   signal-data (assoc net-ctx
                                      :auth-method :email-otp
                                      :domain domain
                                      :count burst-count
                                      :limit logic/disposable-email-burst-threshold)]
               (logic/log-abuse-signal! :disposable-email-rejected signal-data)
               (when (>= burst-count logic/disposable-email-burst-threshold)
                 (logic/log-abuse-signal! :disposable-email-burst signal-data))
               {:error :disposable-email
                :email address
                :return-to safe-target
                :message "Please use a regular email address or continue with Google. Temporary or disposable email domains are not supported for new accounts."})

             (not (logic/permits-new-account-creation? pacing))
             (do
               (logic/log-abuse-signal! :signup-network-limit-hit
                                        (assoc net-ctx
                                               :auth-method :email-otp
                                               :count recent-new
                                               :limit (logic/network-signup-limit :email-otp)))
               {:error :signup-rate-limited
                :email address
                :return-to safe-target
                :message (str "Too many new accounts have been created from this network recently. Try signing in with Google, wait briefly, or email "
                              (logic/support-email ctx)
                              " for help.")})

             (and remaining (pos? remaining))
             {:error :rate-limited
              :email address
              :return-to safe-target
              :retry-after remaining
              :message (str "Please wait " remaining " seconds before requesting another code.")}

             :else
             (try
               (let [{:keys [method-id dev-code]}
                     (auth-provider/send-email-otp!
                      (:auth/provider ctx)
                      {:email address
                       :expiration-minutes logic/otp-expiration-minutes})
                     challenge-token (logic/signed-otp-challenge-token
                                      ctx
                                      {:email address
                                       :method-id method-id
                                       :sent-at now-sec
                                       :return-to safe-target})]
                 (cond-> {:ok true
                          :email address
                          :return-to safe-target
                          :challenge-token challenge-token}
                   dev-code (assoc :dev-code dev-code)))
               (catch clojure.lang.ExceptionInfo ex
                 (let [cat (:auth-provider/category (ex-data ex))]
                   {:error (or cat :unavailable)
                    :email address
                    :return-to safe-target
                    :message (case cat
                               :rate-limited "Please wait before requesting another code."
                               :invalid "Enter a valid email address."
                               "Sign-in is temporarily unavailable. Please try again.")})))))
         {:error :invalid-email
          :return-to safe-target
          :message "Enter a valid email address."})))))

(defn verify-email-otp!
  "Verify a 6-digit email OTP code against the signed challenge cookie, enforce per-network
   new-Account pacing on creation, and issue a 30-day session."
  ([ctx challenge-token code]
   (verify-email-otp! ctx challenge-token code {}))
  ([ctx challenge-token code {:keys [headers remote-addr]}]
   (if-let [challenge (logic/verify-otp-challenge-token ctx challenge-token)]
     (let [safe-target (logic/safe-return-to (:return-to challenge))
           email (:email challenge)
           now-sec (logic/now ctx)
           net-ctx (logic/extract-network-context ctx headers remote-addr)
           limiter (:auth/signup-limiter ctx)]
       (if-not (logic/valid-otp-code? code)
         {:error :invalid-code
          :email email
          :return-to safe-target
          :message "Enter the 6-digit code from your email."}
         (try
           (if-let [verified (auth-provider/authenticate-email-otp!
                              (:auth/provider ctx)
                              {:method-id (:method-id challenge)
                               :code (str/trim code)})]
             (if-not (:email-verified? verified)
               {:error :invalid-code
                :email email
                :return-to safe-target
                :message "That code is invalid or expired. Check the 6-digit code or request a new one."}
               (let [verified-email (logic/normalize (:email verified))
                     existing (when verified-email (reads/account ctx verified-email))
                     existing-active? (logic/active-account? existing)
                     deactivated? (logic/deactivated-account? existing)
                     recent-new (when (and (not existing-active?) (not deactivated?))
                                  (logic/recent-new-accounts limiter (:bucket-key net-ctx) now-sec))
                     pacing (if deactivated?
                              :allowed
                              (logic/evaluate-signup-network-pacing
                               {:auth-method :email-otp
                                :existing-active-account? existing-active?
                                :recent-new-accounts (or recent-new 0)}))]
                 (if-not (logic/permits-new-account-creation? pacing)
                   (do
                     (logic/log-abuse-signal! :signup-network-limit-hit
                                              (assoc net-ctx
                                                     :auth-method :email-otp
                                                     :count recent-new
                                                     :limit (logic/network-signup-limit :email-otp)))
                     {:error :signup-rate-limited
                      :email email
                      :return-to safe-target
                      :message (str "Too many new accounts have been created from this network recently. Try signing in with Google, wait briefly, or email "
                                    (logic/support-email ctx)
                                    " for help.")})
                   (let [res (authenticate! ctx {:email-address (:email verified)
                                                 :provider-user-id (:provider-user-id verified)
                                                 :auth-method :email-otp})]
                     (cond
                       (= :cognitect.anomalies/forbidden (:cognitect.anomalies/category res))
                       {:error :deactivated
                        :email email
                        :return-to safe-target
                        :message "This account has been deactivated and cannot sign in."}

                       (:cognitect.anomalies/category res)
                       {:error :unavailable
                        :email email
                        :return-to safe-target
                        :message "Sign-in is temporarily unavailable. Please try again."}

                       :else
                       (let [account (:command/result res)]
                         (when-not existing-active?
                           (logic/record-new-account! limiter (:bucket-key net-ctx) now-sec))
                         {:ok true
                          :account account
                          :session-token (logic/signed-session-token ctx account)
                          :return-to safe-target}))))))
             {:error :invalid-code
              :email email
              :return-to safe-target
              :message "That code is invalid or expired. Check the 6-digit code or request a new one."})
           (catch clojure.lang.ExceptionInfo ex
             (let [cat (:auth-provider/category (ex-data ex))]
               {:error (or cat :unavailable)
                :email email
                :return-to safe-target
                :message (if (= :rate-limited cat)
                           "Too many verification attempts. Request a new 6-digit code."
                           "Sign-in is temporarily unavailable. Please try again.")})))))
     {:error :expired
      :return-to logic/default-return-to
      :message "Your verification code has expired. Request a new code to sign in."})))

(defn complete-google-oauth!
  "Verify the Google OAuth callback token against the signed PKCE state cookie, enforce
   per-network new-Account pacing with extra OAuth headroom, and issue a 30-day session."
  ([ctx state-token callback-token]
   (complete-google-oauth! ctx state-token callback-token {}))
  ([ctx state-token callback-token {:keys [headers remote-addr]}]
   (let [provider-kind (when-let [provider (:auth/provider ctx)]
                         (auth-provider/provider-kind provider))
         has-state? (boolean (and (string? state-token) (not (str/blank? state-token))))
         has-token? (boolean (and (string? callback-token) (not (str/blank? callback-token))))
         now-sec (logic/now ctx)
         net-ctx (logic/extract-network-context ctx headers remote-addr)
         limiter (:auth/signup-limiter ctx)
         support (logic/support-email ctx)]
     (cond
       (not has-state?)
       (do
         (logic/log-oauth-warning! :missing-state-cookie
                                   {:provider provider-kind
                                    :has-state-cookie false
                                    :has-callback-token has-token?})
         {:error :invalid-oauth
          :return-to logic/default-return-to
          :message (logic/oauth-error-message "oauth-invalid" support)})

       (not has-token?)
       (do
         (logic/log-oauth-warning! :missing-callback-token
                                   {:provider provider-kind
                                    :has-state-cookie true
                                    :has-callback-token false})
         {:error :invalid-oauth
          :return-to logic/default-return-to
          :message (logic/oauth-error-message "oauth-invalid" support)})

       :else
       (if-let [oauth-state (logic/verify-oauth-state-token ctx state-token)]
         (let [safe-target (logic/safe-return-to (:return-to oauth-state))]
           (try
             (if-let [verified (auth-provider/authenticate-oauth!
                                (:auth/provider ctx)
                                {:token callback-token
                                 :code-verifier (:code-verifier oauth-state)})]
               (if-not (:email-verified? verified)
                 (do
                   (logic/log-oauth-warning! :unverified-email {:provider provider-kind})
                   {:error :unverified-email
                    :return-to safe-target
                    :message (logic/oauth-error-message "oauth-unverified-email" support)})
                 (let [verified-email (logic/normalize (:email verified))
                       existing (when verified-email (reads/account ctx verified-email))
                       existing-active? (logic/active-account? existing)
                       deactivated? (logic/deactivated-account? existing)
                       recent-new (when (and (not existing-active?) (not deactivated?))
                                    (logic/recent-new-accounts limiter (:bucket-key net-ctx) now-sec))
                       pacing (if deactivated?
                                :allowed
                                (logic/evaluate-signup-network-pacing
                                 {:auth-method :google-oauth
                                  :existing-active-account? existing-active?
                                  :recent-new-accounts (or recent-new 0)}))]
                   (if-not (logic/permits-new-account-creation? pacing)
                     (do
                       (logic/log-abuse-signal! :signup-network-limit-hit
                                                (assoc net-ctx
                                                       :auth-method :google-oauth
                                                       :count recent-new
                                                       :limit (logic/network-signup-limit :google-oauth)))
                       {:error :signup-rate-limited
                        :return-to safe-target
                        :message (logic/oauth-error-message "signup-rate-limited" support)})
                     (let [res (authenticate! ctx {:email-address (:email verified)
                                                   :provider-user-id (:provider-user-id verified)
                                                   :auth-method :google-oauth})]
                       (cond
                         (= :cognitect.anomalies/forbidden (:cognitect.anomalies/category res))
                         (do
                           (logic/log-oauth-warning! :account-deactivated {:provider provider-kind})
                           {:error :deactivated
                            :return-to safe-target
                            :message (logic/oauth-error-message "account-deactivated" support)})

                         (:cognitect.anomalies/category res)
                         (do
                           (logic/log-oauth-warning! :authenticate-command-failed
                                                     {:provider provider-kind
                                                      :category (:cognitect.anomalies/category res)})
                           {:error :unavailable
                            :return-to safe-target
                            :message (logic/oauth-error-message "auth-unavailable" support)})

                         :else
                         (let [account (:command/result res)]
                           (when-not existing-active?
                             (logic/record-new-account! limiter (:bucket-key net-ctx) now-sec))
                           {:ok true
                            :account account
                            :session-token (logic/signed-session-token ctx account)
                            :return-to safe-target}))))))
               (do
                 (logic/log-oauth-warning! :provider-rejected {:provider provider-kind})
                 {:error :invalid-oauth
                  :return-to safe-target
                  :message (logic/oauth-error-message "oauth-invalid" support)}))
             (catch clojure.lang.ExceptionInfo ex
               (logic/log-oauth-warning! :provider-unavailable
                                         {:provider provider-kind
                                          :category (:auth-provider/category (ex-data ex))})
               {:error :unavailable
                :return-to safe-target
                :message (logic/oauth-error-message "auth-unavailable" support)})))
         (do
           (logic/log-oauth-warning! :invalid-state-token
                                     {:provider provider-kind
                                      :has-state-cookie true
                                      :has-callback-token true})
           {:error :invalid-oauth
            :return-to logic/default-return-to
            :message (logic/oauth-error-message "oauth-invalid" support)}))))))

(defn delete-account!
  "Permanently delete the authenticated user's account locally first, revoking all sessions
   and durably scheduling any linked external AuthProvider identity removal asynchronously."
  [ctx]
  (let [claims (:auth-claims ctx)
        user (when claims (reads/active-account ctx (:email claims)))]
    (if (and user
             (= (:user-id claims) (:user-id user))
             (= (:token-version claims) (:version user)))
      (let [res (invoke ctx :user/delete-account {})]
        (cond
          (= :cognitect.anomalies/forbidden (:cognitect.anomalies/category res))
          {:error :forbidden
           :message "Sign in to delete your account."}

          (:cognitect.anomalies/category res)
          {:error :unavailable
           :message "Could not complete account deletion right now. Please try again."}

          :else
          {:ok true :user-id (:user-id user)}))
      {:error :forbidden
       :message "Sign in to delete your account."})))

(defn record-external-identity-deleted!
  "Internal worker API: confirm external AuthProvider identity removal for a permanently deleted Account."
  [ctx payload]
  (invoke ctx :user/record-external-identity-deleted payload))
