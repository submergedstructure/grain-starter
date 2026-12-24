(ns app.auth-provider-local.interface
  (:require [clojure.string :as str]
            [app.auth-provider.interface.protocol :as protocol]
            [app.email.interface :as email])
  (:import [java.net URLEncoder]
           [java.nio.charset StandardCharsets]
           [java.security MessageDigest SecureRandom]
           [java.time Instant]
           [java.util Base64 Locale]))

(defn- now-seconds [clock]
  (if clock (clock) (.getEpochSecond (Instant/now))))

(defn- normalize-email [email-address]
  (.toLowerCase (.strip ^String (str email-address)) Locale/ROOT))

(defn- url-encode [value]
  (URLEncoder/encode (str value) StandardCharsets/UTF_8))

(defn- pkce-challenge [code-verifier]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256")
                        (.getBytes ^String code-verifier StandardCharsets/UTF_8))]
    (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) digest)))

(defn- random-six-digit-code [^SecureRandom rng]
  (format "%06d" (.nextInt rng 1000000)))

(defn- constant-time-eq? [a b]
  (and (string? a)
       (string? b)
       (MessageDigest/isEqual (.getBytes ^String a StandardCharsets/UTF_8)
                              (.getBytes ^String b StandardCharsets/UTF_8))))

(defn- ensure-provider-user-id! [state-atom email-address]
  (let [canonical (normalize-email email-address)]
    (or (get-in @state-atom [:users-by-email canonical])
        (let [candidate (str "user-local-" (random-uuid))]
          (get-in (swap! state-atom
                         (fn [s]
                           (if (get-in s [:users-by-email canonical])
                             s
                             (-> s
                                 (assoc-in [:users-by-email canonical] candidate)
                                 (assoc-in [:emails-by-user candidate] canonical)))))
                  [:users-by-email canonical])))))

(defn provider
  "Build an in-memory credential-free local AuthProvider for development and automated tests.
   When :email-sender is supplied (such as Mailpit in local dev), rendered HTML and plain-text
   OTP emails are delivered through that EmailSender in addition to returning :dev-code.
   Never use outside the dev environment."
  ([] (provider {}))
  ([{:keys [clock fail-delete? email-sender otp-from otp-reply-to]}]
   (when (and (some? email-sender) (not (email/sender? email-sender)))
     (throw (ex-info "Configured email-sender must satisfy EmailSender" {})))
   (let [state (atom {:users-by-email {}
                      :emails-by-user {}
                      :otps {}
                      :latest-otp-by-email {}
                      :oauth-tokens {}
                      :deleted-user-ids []
                      :fail-delete? (boolean fail-delete?)})
         rng (SecureRandom.)]
     (with-meta
       (reify protocol/AuthProvider
         (provider-kind [_] :local)

         (send-email-otp! [_ {:keys [email expiration-minutes]}]
           (let [canonical (normalize-email email)
                 exp-mins (max 1 (min 10 (int (or expiration-minutes 10))))
                 code (random-six-digit-code rng)
                 method-id (str "email-local-" (random-uuid))
                 provider-user-id (ensure-provider-user-id! state canonical)
                 expires-at (+ (now-seconds clock) (* 60 exp-mins))
                 record {:method-id method-id
                         :email canonical
                         :code code
                         :provider-user-id provider-user-id
                         :expires-at expires-at
                         :used false}]
             (when email-sender
               (try
                 (email/send-email! email-sender
                                    (email/otp-email-message {:from (or otp-from email/default-otp-from)
                                                              :reply-to (or otp-reply-to email/default-support-email)
                                                              :to canonical
                                                              :code code
                                                              :expiration-minutes exp-mins}))
                 (catch clojure.lang.ExceptionInfo ex
                   (let [cat (case (:email/category (ex-data ex))
                               :invalid :invalid
                               :rate-limited :rate-limited
                               :unavailable)]
                     (throw (ex-info (case cat
                                       :rate-limited "Please wait before requesting another code."
                                       :invalid "Could not send a verification code to that address."
                                       "Email OTP delivery is temporarily unavailable.")
                                     {:auth-provider/category cat}
                                     ex))))))
             (swap! state
                    (fn [s]
                      (-> s
                          (assoc-in [:otps method-id] record)
                          (assoc-in [:latest-otp-by-email canonical] record))))
             {:method-id method-id
              :provider-user-id provider-user-id
              :dev-code code}))

         (authenticate-email-otp! [_ {:keys [method-id code]}]
           (let [now (now-seconds clock)
                 clean-code (str/trim (str code))
                 outcome (volatile! nil)]
             (swap! state
                    (fn [s]
                      (let [record (get-in s [:otps method-id])]
                        (if (and record
                                 (not (:used record))
                                 (< now (:expires-at record))
                                 (constant-time-eq? (:code record) clean-code))
                          (do
                            (vreset! outcome {:email (:email record)
                                              :email-verified? true
                                              :provider-user-id (:provider-user-id record)})
                            (assoc-in s [:otps method-id :used] true))
                          s))))
             @outcome))

         (google-oauth-start-url [_ {:keys [code-challenge]}]
           (str "/auth/oauth/google/local?code_challenge=" (url-encode (or code-challenge ""))))

         (authenticate-oauth! [_ {:keys [token code-verifier]}]
           (let [now (now-seconds clock)
                 outcome (volatile! nil)]
             (swap! state
                    (fn [s]
                      (let [record (get-in s [:oauth-tokens token])]
                        (if (and record
                                 (not (:used record))
                                 (< now (:expires-at record))
                                 (string? code-verifier)
                                 (not (str/blank? code-verifier))
                                 (constant-time-eq? (:code-challenge record) (pkce-challenge code-verifier)))
                          (do
                            (vreset! outcome {:email (:email record)
                                              :email-verified? true
                                              :provider-user-id (:provider-user-id record)})
                            (assoc-in s [:oauth-tokens token :used] true))
                          s))))
             @outcome))

         (delete-user! [_ provider-user-id]
           (when (:fail-delete? @state)
             (throw (ex-info "Simulated local auth provider delete failure."
                             {:auth-provider/category :unavailable})))
           (when (and (string? provider-user-id) (not (str/blank? provider-user-id)))
             (swap! state
                    (fn [s]
                      (let [addr (get-in s [:emails-by-user provider-user-id])]
                        (-> s
                            (update :emails-by-user dissoc provider-user-id)
                            (update :users-by-email (fn [m] (if addr (dissoc m addr) m)))
                            (update :deleted-user-ids conj provider-user-id))))))
           {:deleted true}))
       {::state state
        ::clock clock}))))

(defn issue-local-oauth-token!
  "Issue a single-use simulated Google OAuth callback token bound to code-challenge for local dev/testing."
  [local-provider {:keys [email code-challenge]}]
  (let [{::keys [state clock]} (meta local-provider)]
    (when-not state
      (throw (ex-info "Expected a local AuthProvider instance" {})))
    (let [canonical (normalize-email email)
          provider-user-id (ensure-provider-user-id! state canonical)
          token (str "oauth-local-" (random-uuid))
          expires-at (+ (now-seconds clock) 600)]
      (swap! state assoc-in [:oauth-tokens token]
             {:token token
              :email canonical
              :provider-user-id provider-user-id
              :code-challenge (or code-challenge "")
              :expires-at expires-at
              :used false})
      token)))

(defn latest-otp-for-email
  "Inspect the most recent local dev OTP record generated for email."
  [local-provider email-address]
  (when-let [state (::state (meta local-provider))]
    (get-in @state [:latest-otp-by-email (normalize-email email-address)])))

(defn deleted-user-ids
  "Return the sequence of provider user IDs deleted from this local provider."
  [local-provider]
  (when-let [state (::state (meta local-provider))]
    (:deleted-user-ids @state)))

(defn set-fail-delete!
  "Toggle simulated deletion failure on a local provider for error-path tests."
  [local-provider fail?]
  (when-let [state (::state (meta local-provider))]
    (swap! state assoc :fail-delete? (boolean fail?))))
