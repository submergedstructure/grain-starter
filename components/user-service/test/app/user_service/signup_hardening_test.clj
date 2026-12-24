(ns app.user-service.signup-hardening-test
  "Polylith brick tests for Sign-Up & Email OTP Hardening:
   Grain Event Model validation, Allium spec composition, Malli enum schemas,
   config defaults, SignUpAndOtpHardening contract operations, replaceable
   TurnstileVerifier foundation substitution, uniform Turnstile on OTP sends
   and resends without account-existence leakage, disposable email domain
   rejection, generous rolling 24h per-network new-Account pacing with extra
   Google OAuth headroom, and secret-free structured JUL WARNING Operator
   abuse signals."
  (:require [ai.obney.grain.code-agent-tools.interface :as tools]
            [ai.obney.grain.event-model.interface :as em]
            [ai.obney.grain.event-model-validator.interface :as emv]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.kv-store.interface :as kv]
            [ai.obney.grain.kv-store-lmdb.interface :as lmdb]
            [ai.obney.grain.read-model-processor-v2.interface :as rmp]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [app.auth-provider.interface.protocol :as auth-protocol]
            [app.turnstile.interface :as turnstile]
            [app.turnstile.interface.protocol :as turnstile-protocol]
            [app.user-service.interface :as users]
            [app.user-service.interface.schemas :as s])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.util.logging Handler Level LogRecord Logger]))

;; --- Fixtures & Helpers ---

(defn- delete-tree! [dir]
  (when (and dir (.exists (io/file dir)))
    (doseq [file (reverse (file-seq (io/file dir)))]
      (io/delete-file file))))

(defn- with-captured-warnings [logger-name f]
  (let [logger (Logger/getLogger logger-name)
        records (atom [])
        handler (proxy [Handler] []
                  (publish [^LogRecord record]
                    (when (>= (.intValue (.getLevel record)) (.intValue Level/WARNING))
                      (swap! records conj {:level (.getLevel record)
                                           :logger (.getLoggerName record)
                                           :message (.getMessage record)})))
                  (flush [])
                  (close []))]
    (.addHandler logger handler)
    (try
      {:result (f)
       :warnings @records}
      (finally
        (.removeHandler logger handler)))))

(defn- recording-auth-provider []
  (let [state (atom {:otp-sends []
                     :otp-codes {}
                     :oauth-tokens {}})]
    {:state state
     :provider
     (reify auth-protocol/AuthProvider
       (provider-kind [_] :recording)

       (send-email-otp! [_ {:keys [email] :as opts}]
         (let [method-id (str "method-" (random-uuid))
               code "482910"]
           (swap! state (fn [st]
                          (-> st
                              (update :otp-sends conj opts)
                              (assoc-in [:otp-codes method-id] {:email email :code code}))))
           {:method-id method-id :dev-code code}))

       (authenticate-email-otp! [_ {:keys [method-id code]}]
         (when-let [entry (get-in @state [:otp-codes method-id])]
           (when (= code (:code entry))
             (swap! state update :otp-codes dissoc method-id)
             {:email (:email entry)
              :email-verified? true
              :provider-user-id (str "rec-user-" (:email entry))})))

       (google-oauth-start-url [_ {:keys [code-challenge]}]
         (str "https://stub.example/oauth?challenge=" code-challenge))

       (authenticate-oauth! [_ {:keys [token]}]
         (get-in @state [:oauth-tokens token]))

       (delete-user! [_ _]
         {:deleted true}))}))

(defn- register-oauth-token! [auth-state token email]
  (swap! auth-state assoc-in [:oauth-tokens token]
         {:email email
          :email-verified? true
          :provider-user-id (str "oauth-user-" email)}))

(defn- with-user-context
  ([f] (with-user-context {} f))
  ([overrides f]
   (let [dir (.toFile (Files/createTempDirectory "user-signup-hardening-" (make-array FileAttribute 0)))
         store (es/start {:conn {:type :in-memory}})
         cache (kv/start (lmdb/->KV-Store-LMDB {:storage-dir (str dir)
                                                :db-name "read-models"
                                                :map-size (* 64 1024 1024)}))
         {:keys [provider state]} (recording-auth-provider)
         ctx (merge {:tenant-id (random-uuid)
                     :event-store store
                     :cache cache
                     :auth/secret "0123456789abcdef0123456789abcdef"
                     :auth/origin "https://app.example.com"
                     :auth/provider provider
                     :auth/turnstile-verifier (turnstile/noop-verifier)
                     :auth/signup-limiter (users/new-signup-limiter)
                     :auth/now-sec 1700000000}
                    overrides)]
     (rmp/l1-clear!)
     (try
       (f {:ctx ctx :auth-state state :store store})
       (finally
         (kv/stop cache)
         (es/stop store)
         (delete-tree! dir))))))

(defn- complete-otp-signup! [ctx email opts]
  (let [sent (users/start-email-otp! ctx email nil "/" opts)]
    (is (true? (:ok sent)) (str "Expected OTP send success for " email ", got: " (pr-str sent)))
    (when (:ok sent)
      (users/verify-email-otp! ctx (:challenge-token sent) (:dev-code sent) opts))))

(defn- complete-oauth-signup! [ctx auth-state email return-to opts]
  (let [oauth (users/start-google-oauth ctx return-to)
        token (str "oauth-cb-" (random-uuid))]
    (register-oauth-token! auth-state token email)
    (users/complete-google-oauth! ctx (:state-token oauth) token opts)))

(defn- assert-no-secrets-in-warnings [warnings canaries]
  (doseq [{:keys [message]} warnings
          canary canaries
          :when (and (string? canary) (seq canary))]
    (is (not (str/includes? (str message) canary))
        (str "Abuse warning must never leak sensitive material " (pr-str canary) ": " message))))

;; --- Event Model Validation & Schema Obligations ---

(deftest event-model-validation-allium-composition-and-enum-schemas
  (testing "registered :user Event Model passes strict runtime verification"
    (let [verdict (emv/verify-event-model!)]
      (is (:valid? verdict) (pr-str (:findings verdict)))))

  (testing "boot validator rejects a broken :user/authenticate dependency with findings"
    (let [broken (assoc-in (em/registered-model)
                           [:user :commands :user/authenticate :reads]
                           #{:user/nonexistent-read-model})
          err (try
                (emv/verify-or-throw! {:model broken})
                nil
                (catch clojure.lang.ExceptionInfo ex ex))]
      (is (some? err))
      (is (seq (get-in (ex-data err) [:verdict :findings])))))

  (testing "Allium spec composition resolves :user trace links cleanly"
    (let [result (tools/validate-spec-composition
                  (em/registered-model)
                  {:project-root "."
                   :event-model-opts emv/strict-defaults})]
      (is (:valid? result) (pr-str result))))

  (testing "AuthMethod, TurnstileOutcome, SignupPacingOutcome, and SignupAbuseSignalKind schemas validate and compare"
    (doseq [v [:google-oauth :email-otp]]
      (is (m/validate s/auth-method v))
      (is (= v v)))
    (is (not= :google-oauth :email-otp))
    (is (not (m/validate s/auth-method :password)))

    (doseq [v [:passed :rejected :unavailable :bypassed-unconfigured]]
      (is (m/validate s/turnstile-outcome v))
      (is (= v v)))
    (is (not= :passed :rejected))
    (is (not (m/validate s/turnstile-outcome :unknown)))

    (doseq [v [:allowed :rate-limited]]
      (is (m/validate s/signup-pacing-outcome v))
      (is (= v v)))
    (is (not= :allowed :rate-limited))
    (is (not (m/validate s/signup-pacing-outcome :blocked)))

    (doseq [v [:turnstile-rejected
               :turnstile-unavailable
               :disposable-email-rejected
               :disposable-email-burst
               :signup-network-limit-hit]]
      (is (m/validate s/signup-abuse-signal-kind v))
      (is (= v v)))
    (is (not= :turnstile-rejected :disposable-email-burst))
    (is (not (m/validate s/signup-abuse-signal-kind :other)))))

;; --- Config Defaults & SignUpAndOtpHardening Contract Operations ---

(deftest config-defaults-and-signup-hardening-contract-operations
  (testing "Allium config defaults for signup hardening match specification"
    (is (= 24 users/signup-network-window-hours))
    (is (= 10 users/signup-network-otp-limit))
    (is (= 15 users/signup-network-oauth-limit))
    (is (= 3 users/disposable-email-burst-threshold)))

  (testing "network_signup_limit returns 10 for Email OTP and extra headroom 15 for Google OAuth"
    (is (= 10 (users/network-signup-limit :email-otp)))
    (is (= 15 (users/network-signup-limit :google-oauth)))
    (is (> (users/network-signup-limit :google-oauth)
           (users/network-signup-limit :email-otp))))

  (testing "evaluate_signup_network_pacing and permits_new_account_creation enforce limits and exempt returning Accounts"
    (is (true? (users/permits-new-account-creation? :allowed)))
    (is (false? (users/permits-new-account-creation? :rate-limited)))

    (is (= :allowed (users/evaluate-signup-network-pacing
                     {:auth-method :email-otp :existing-active-account? false :recent-new-accounts 0})))
    (is (= :allowed (users/evaluate-signup-network-pacing
                     {:auth-method :email-otp :existing-active-account? false :recent-new-accounts 9})))
    (is (= :rate-limited (users/evaluate-signup-network-pacing
                          {:auth-method :email-otp :existing-active-account? false :recent-new-accounts 10})))

    (is (= :allowed (users/evaluate-signup-network-pacing
                     {:auth-method :google-oauth :existing-active-account? false :recent-new-accounts 10})))
    (is (= :allowed (users/evaluate-signup-network-pacing
                     {:auth-method :google-oauth :existing-active-account? false :recent-new-accounts 14})))
    (is (= :rate-limited (users/evaluate-signup-network-pacing
                          {:auth-method :google-oauth :existing-active-account? false :recent-new-accounts 15})))

    (doseq [method [:email-otp :google-oauth]
            cnt [10 15 100]]
      (is (= :allowed (users/evaluate-signup-network-pacing
                       {:auth-method method :existing-active-account? true :recent-new-accounts cnt}))
          (pr-str [method cnt]))))

  (testing "classify_turnstile_verification and permits_otp_send cover all states"
    (is (= :bypassed-unconfigured
           (users/classify-turnstile-verification
            {:configured? false :token-present? false :provider-verified? false :provider-available? false})))
    (is (= :bypassed-unconfigured
           (users/classify-turnstile-verification
            {:configured? false :token-present? true :provider-verified? false :provider-available? true})))
    (is (= :rejected
           (users/classify-turnstile-verification
            {:configured? true :token-present? false :provider-verified? false :provider-available? true})))
    (is (= :passed
           (users/classify-turnstile-verification
            {:configured? true :token-present? true :provider-verified? true :provider-available? true})))
    (is (= :rejected
           (users/classify-turnstile-verification
            {:configured? true :token-present? true :provider-verified? false :provider-available? true})))
    (is (= :unavailable
           (users/classify-turnstile-verification
            {:configured? true :token-present? true :provider-verified? false :provider-available? false})))

    (is (true? (users/permits-otp-send? :passed)))
    (is (true? (users/permits-otp-send? :bypassed-unconfigured)))
    (is (false? (users/permits-otp-send? :rejected)))
    (is (false? (users/permits-otp-send? :unavailable))))

  (testing "abuse_signal_label maps every SignupAbuseSignalKind to its canonical label"
    (is (= "turnstile_rejected" (users/abuse-signal-label :turnstile-rejected)))
    (is (= "turnstile_unavailable" (users/abuse-signal-label :turnstile-unavailable)))
    (is (= "disposable_email_rejected" (users/abuse-signal-label :disposable-email-rejected)))
    (is (= "disposable_email_burst" (users/abuse-signal-label :disposable-email-burst)))
    (is (= "signup_network_limit_hit" (users/abuse-signal-label :signup-network-limit-hit))))

  (testing "is_disposable_email_domain matches exact and subdomains without false suffix matches or legitimate blocks"
    (doseq [disposable ["scraper@mailinator.com"
                        "  BOT@MAILINATOR.COM "
                        "user@sub.mailinator.com"
                        "user@a.b.yopmail.com"
                        "anon@guerrillamail.com"
                        "anon@sharklasers.com"
                        "anon@10minutemail.com"
                        "anon@trashmail.com"
                        "anon@maildrop.cc"
                        "anon@tempmail.com"
                        "anon@temp-mail.org"
                        "anon@getnada.com"]]
      (is (true? (users/disposable-email-domain? disposable)) disposable))

    (doseq [allowed ["user@gmail.com"
                     "user@googlemail.com"
                     "user@outlook.com"
                     "user@icloud.com"
                     "user@proton.me"
                     "researcher@ox.ac.uk"
                     "team@example.com"
                     "friend@notmailinator.com"
                     "friend@my-yopmail.com"
                     "friend@fake-maildrop.cc"
                     nil
                     ""
                     "not-an-email"]]
      (is (false? (users/disposable-email-domain? allowed)) (pr-str allowed)))))

;; --- Replaceable TurnstileVerifier Substitution & Views ---

(deftest turnstile-verifier-protocol-substitution-and-uniform-otp-enforcement
  (testing "noop-verifier is unconfigured and permits OTP sends without external calls"
    (let [noop (turnstile/noop-verifier)]
      (is (turnstile/verifier? noop))
      (is (= :noop (turnstile/verifier-kind noop)))
      (is (false? (turnstile/configured? noop)))
      (is (nil? (turnstile/site-key noop)))
      (is (= :bypassed-unconfigured (:outcome (turnstile/verify-token! noop {:token nil :remote-ip "203.0.113.7"}))))))

  (testing "stub-verifier and custom TurnstileVerifier substitute cleanly through user-service"
    (let [stub (turnstile/stub-verifier {:site-key "1x00000000000000000000AA"
                                         :outcome :passed})]
      (is (turnstile/verifier? stub))
      (is (true? (turnstile/configured? stub)))
      (is (= "1x00000000000000000000AA" (turnstile/site-key stub)))
      (with-user-context
        {:auth/turnstile-verifier stub}
        (fn [{:keys [ctx auth-state]}]
          (let [existing-email "returning-user@example.org"
                deactivated-email "deactivated-user@example.org"
                new-email "brand-new-user@example.org"
                token-canary "turnstile-token-canary-987654321"
                raw-ip "203.0.113.47"
                net-opts {:headers {"cf-connecting-ip" raw-ip "cf-ipasn" "AS15169"}
                          :remote-addr "127.0.0.1"}]
            (is (nil? (:cognitect.anomalies/category
                       (users/authenticate! ctx {:email-address existing-email :auth-method :email-otp}))))
            (is (nil? (:cognitect.anomalies/category
                       (users/authenticate! ctx {:email-address deactivated-email :auth-method :email-otp}))))
            (is (nil? (:cognitect.anomalies/category (users/deactivate! ctx deactivated-email))))

            (testing "missing token rejects identically for new, returning, and deactivated accounts without sending OTP"
              (let [res-new (users/start-email-otp! ctx new-email nil "/" (assoc net-opts :turnstile-token ""))
                    res-existing (users/start-email-otp! ctx existing-email nil "/" (assoc net-opts :turnstile-token nil))
                    res-deactivated (users/start-email-otp! ctx deactivated-email nil "/" (assoc net-opts :turnstile-token "   "))]
                (is (= :turnstile-rejected (:error res-new)))
                (is (= :turnstile-rejected (:error res-existing)))
                (is (= :turnstile-rejected (:error res-deactivated)))
                (is (= (:message res-new) (:message res-existing) (:message res-deactivated))
                    "Turnstile failure must not leak whether an email has an existing or deactivated Account")
                (is (re-find #"(?i)google" (:message res-new)))
                (is (empty? (:otp-sends @auth-state)))))

            (testing "valid token forwards token and client IP and dispatches OTP for both initial send and resend"
              (let [sent (users/start-email-otp! ctx existing-email nil "/dashboard"
                                                 (assoc net-opts :turnstile-token token-canary))
                    last-call (last (turnstile/recorded-calls stub))]
                (is (true? (:ok sent)) (pr-str sent))
                (is (= 1 (count (:otp-sends @auth-state))))
                (is (= token-canary (:token last-call)))
                (is (= raw-ip (:remote-ip last-call)))

                (let [ctx-after-cooldown (assoc ctx :auth/now-sec (+ (:auth/now-sec ctx) 61))
                      resend-no-token (users/start-email-otp! ctx-after-cooldown existing-email
                                                              (:challenge-token sent) "/dashboard"
                                                              (assoc net-opts :turnstile-token ""))]
                  (is (= :turnstile-rejected (:error resend-no-token)))
                  (is (= 1 (count (:otp-sends @auth-state))))
                  (let [resend-ok (users/start-email-otp! ctx-after-cooldown existing-email
                                                          (:challenge-token sent) "/dashboard"
                                                          (assoc net-opts :turnstile-token "fresh-resend-token"))]
                    (is (true? (:ok resend-ok)) (pr-str resend-ok))
                    (is (= 2 (count (:otp-sends @auth-state))))))))

            (testing "rejected and unavailable outcomes fail closed without dispatching OTP and emit redacted warnings"
              (turnstile/set-outcome! stub :rejected)
              (let [{:keys [result warnings]}
                    (with-captured-warnings "app.user-service"
                      #(users/start-email-otp! ctx new-email nil "/"
                                               (assoc net-opts :turnstile-token token-canary)))]
                (is (= :turnstile-rejected (:error result)))
                (is (= 2 (count (:otp-sends @auth-state))))
                (is (some #(and (str/includes? (:message %) "turnstile_rejected")
                                (str/includes? (:message %) "203.0.113.0/24")
                                (str/includes? (:message %) "AS15169"))
                          warnings)
                    (pr-str warnings))
                (assert-no-secrets-in-warnings warnings [raw-ip new-email "brand-new-user" token-canary]))

              (turnstile/set-outcome! stub :unavailable)
              (let [{:keys [result warnings]}
                    (with-captured-warnings "app.user-service"
                      #(users/start-email-otp! ctx new-email nil "/"
                                               (assoc net-opts :turnstile-token token-canary)))]
                (is (= :turnstile-unavailable (:error result)))
                (is (re-find #"(?i)google" (:message result)))
                (is (= 2 (count (:otp-sends @auth-state))))
                (is (some #(and (str/includes? (:message %) "turnstile_unavailable")
                                (str/includes? (:message %) "203.0.113.0/24"))
                          warnings)
                    (pr-str warnings))
                (assert-no-secrets-in-warnings warnings [raw-ip new-email "brand-new-user" token-canary])))

            (testing "Google OAuth remains Turnstile-free even while Turnstile verifier is unavailable"
              (let [oauth-res (complete-oauth-signup! ctx auth-state "oauth-never-turnstile@example.org" "/" net-opts)]
                (is (true? (:ok oauth-res)) (pr-str oauth-res)))))))))

  (testing "custom reified TurnstileVerifier protocol implementation substitutes directly into user-service"
    (let [calls (atom [])
          custom (reify turnstile-protocol/TurnstileVerifier
                   (verifier-kind [_] :custom-test)
                   (configured? [_] true)
                   (site-key [_] "custom-site-key")
                   (verify-token! [_ opts]
                     (swap! calls conj opts)
                     {:outcome (if (= "valid-custom-token" (:token opts)) :passed :rejected)}))]
      (with-user-context
        {:auth/turnstile-verifier custom}
        (fn [{:keys [ctx]}]
          (is (= :turnstile-rejected
                 (:error (users/start-email-otp! ctx "sub@example.org" nil "/"
                                                 {:turnstile-token "bad-token"
                                                  :remote-addr "198.51.100.5"}))))
          (is (true? (:ok (users/start-email-otp! ctx "sub@example.org" nil "/"
                                                  {:turnstile-token "valid-custom-token"
                                                   :remote-addr "198.51.100.5"}))))
          (is (= 2 (count @calls))))))))

(deftest turnstile-widget-rendering-in-auth-views
  (let [site-key "0x4AAAAAAA_TEST_SITE_KEY"
        sign-in-configured (users/sign-in-page {:return-to "/" :turnstile-site-key site-key})
        sign-in-unconfigured (users/sign-in-page {:return-to "/"})
        verify-configured (users/verify-otp-page {:email "user@example.org"
                                                  :return-to "/"
                                                  :turnstile-site-key site-key})
        verify-unconfigured (users/verify-otp-page {:email "user@example.org"
                                                    :return-to "/"})
        google-form-fragment (second (re-find #"(?is)(<form\b[^>]*id=\"google-oauth-form\"[^>]*>.*?</form>)"
                                              sign-in-configured))
        otp-form-fragment (second (re-find #"(?is)(<form\b[^>]*id=\"email-otp-request-form\"[^>]*>.*?</form>)"
                                           sign-in-configured))
        resend-form-fragment (second (re-find #"(?is)(<form\b[^>]*id=\"resend-otp-form\"[^>]*>.*?</form>)"
                                              verify-configured))]
    (testing "configured Turnstile renders Managed widget inside OTP request and resend forms only, never Google OAuth"
      (is (str/includes? sign-in-configured "https://challenges.cloudflare.com/turnstile/v0/api.js"))
      (is (str/includes? verify-configured "https://challenges.cloudflare.com/turnstile/v0/api.js"))
      (is (string? google-form-fragment))
      (is (not (str/includes? google-form-fragment "cf-turnstile")))
      (is (not (str/includes? google-form-fragment site-key)))
      (is (string? otp-form-fragment))
      (is (str/includes? otp-form-fragment "cf-turnstile"))
      (is (str/includes? otp-form-fragment (str "data-sitekey=\"" site-key "\"")))
      (is (string? resend-form-fragment))
      (is (str/includes? resend-form-fragment "cf-turnstile"))
      (is (str/includes? resend-form-fragment (str "data-sitekey=\"" site-key "\""))))

    (testing "unconfigured Turnstile omits Cloudflare Turnstile script and widget markup"
      (is (not (str/includes? sign-in-unconfigured "challenges.cloudflare.com")))
      (is (not (str/includes? sign-in-unconfigured "cf-turnstile")))
      (is (not (str/includes? verify-unconfigured "challenges.cloudflare.com")))
      (is (not (str/includes? verify-unconfigured "cf-turnstile"))))))

;; --- Disposable Email Domain Rejection & Burst Signals ---

(deftest disposable-email-rejection-exemptions-and-burst-abuse-signals
  (with-user-context
    (fn [{:keys [ctx auth-state]}]
      (let [raw-ip "198.51.100.88"
            net-opts {:headers {"cf-connecting-ip" raw-ip}
                      :remote-addr "127.0.0.1"}]
        (testing "new Email OTP sign-up on disposable domain is rejected before OTP send with calm guidance"
          (let [{:keys [result warnings]}
                (with-captured-warnings "app.user-service"
                  #(users/start-email-otp! ctx "secret-local-1@mailinator.com" nil "/dashboard" net-opts))]
            (is (= :disposable-email (:error result)))
            (is (= "/dashboard" (:return-to result)))
            (is (re-find #"(?i)google" (:message result)))
            (is (re-find #"(?i)regular email|permanent|disposable|temporary" (:message result)))
            (is (empty? (:otp-sends @auth-state)))
            (is (nil? (users/account ctx "secret-local-1@mailinator.com")))
            (is (some #(and (str/includes? (:message %) "disposable_email_rejected")
                            (str/includes? (:message %) "198.51.100.0/24")
                            (str/includes? (:message %) "mailinator.com")
                            (str/includes? (:message %) "unknown"))
                      warnings)
                (pr-str warnings))
            (is (not-any? #(str/includes? (:message %) "disposable_email_burst") warnings))
            (assert-no-secrets-in-warnings warnings [raw-ip "secret-local-1" "secret-local-1@mailinator.com"])))

        (testing "3rd disposable-email rejection on the same network within rolling window triggers disposable_email_burst"
          (let [second-res (users/start-email-otp! ctx "secret-local-2@sub.yopmail.com" nil "/" net-opts)
                {:keys [result warnings]}
                (with-captured-warnings "app.user-service"
                  #(users/start-email-otp! ctx "secret-local-3@guerrillamail.com" nil "/" net-opts))]
            (is (= :disposable-email (:error second-res)))
            (is (= :disposable-email (:error result)))
            (is (empty? (:otp-sends @auth-state)))
            (is (some #(and (str/includes? (:message %) "disposable_email_burst")
                            (str/includes? (:message %) "198.51.100.0/24")
                            (str/includes? (:message %) "guerrillamail.com"))
                      warnings)
                (pr-str warnings))
            (assert-no-secrets-in-warnings warnings [raw-ip "secret-local-3" "secret-local-3@guerrillamail.com"])))

        (testing "Google OAuth and existing active Accounts are exempt from disposable-email rejection, while deleted re-signup is rejected"
          (let [oauth-res (complete-oauth-signup! ctx auth-state "existing-throwaway@mailinator.com" "/" net-opts)]
            (is (true? (:ok oauth-res)) (pr-str oauth-res))
            (is (some? (users/account ctx "existing-throwaway@mailinator.com")))

            (let [returning-otp (users/start-email-otp! ctx "existing-throwaway@mailinator.com" nil "/" net-opts)]
              (is (true? (:ok returning-otp))
                  "Existing active Account must not be blocked by disposable-email check"))

            (let [claims (users/session ctx (:session-token oauth-res))
                  del (users/delete-account! (assoc ctx :auth-claims claims))
                  resignup-otp (users/start-email-otp! ctx "existing-throwaway@mailinator.com" nil "/" net-opts)]
              (is (true? (:ok del)) (pr-str del))
              (is (= :disposable-email (:error resignup-otp))
                  "Previously deleted Account re-signing up via Email OTP is a new sign-up and must be rejected"))))))))

;; --- Generous Per-Network New-Account Pacing & Rolling Window ---

(deftest per-network-new-account-pacing-headroom-ipv6-and-rolling-window
  (with-user-context
    (fn [{:keys [ctx auth-state store]}]
      (let [base-now (:auth/now-sec ctx)
            ipv4-net {:headers {"cf-connecting-ip" "198.51.100.20"
                                "fly-client-ip" "203.0.113.99"
                                "x-forwarded-for" "192.0.2.55"
                                "cf-ipasn" "AS64500"}
                      :remote-addr "127.0.0.1"}
            other-ipv4-net {:headers {"cf-connecting-ip" "198.51.100.21"}
                            :remote-addr "127.0.0.1"}
            ipv6-host-a {:headers {"cf-connecting-ip" "2001:db8:abcd:0012::1"
                                   "cf-ipasn" "AS64501"}
                         :remote-addr "::1"}
            ipv6-host-b-same-64 {:headers {"cf-connecting-ip" "2001:db8:abcd:0012:ffff::99"
                                           "cf-ipasn" "AS64501"}
                                 :remote-addr "::1"}
            ipv6-other-64 {:headers {"cf-connecting-ip" "2001:db8:abcd:0013::1"}
                           :remote-addr "::1"}
            existing-email "returning-classroom@example.org"]

        (testing "pre-existing active Account on network does not block or count when signing in repeatedly"
          (is (nil? (:cognitect.anomalies/category
                     (users/authenticate! ctx {:email-address existing-email :auth-method :email-otp}))))
          (dotimes [i 3]
            (let [r (complete-otp-signup! (assoc ctx :auth/now-sec (+ base-now (* (inc i) 120)))
                                          existing-email ipv4-net)]
              (is (true? (:ok r)) (pr-str r)))))

        (testing "10 brand-new Email OTP accounts succeed on one IPv4 /32; 11th is blocked on send and verify"
          (let [racer-send (users/start-email-otp! ctx "otp-racer-11@example.org" nil "/" ipv4-net)]
            (is (true? (:ok racer-send)) "Pre-limit challenge issued before 10th account finishes")

            (dotimes [i 10]
              (let [email (str "household-" i "@example.org")
                    res (complete-otp-signup! ctx email ipv4-net)]
                (is (true? (:ok res)) (str "Account #" (inc i) " should succeed, got: " (pr-str res)))))

            (let [events-before (count (into [] (es/read store {:tenant-id (:tenant-id ctx)})))
                  {:keys [result warnings]}
                  (with-captured-warnings "app.user-service"
                    #(users/start-email-otp! ctx "household-11@example.org" nil "/" ipv4-net))
                  verify-race-res (users/verify-email-otp! ctx (:challenge-token racer-send) (:dev-code racer-send) ipv4-net)
                  events-after (count (into [] (es/read store {:tenant-id (:tenant-id ctx)})))]
              (is (= :signup-rate-limited (:error result)))
              (is (re-find #"(?i)google" (:message result)))
              (is (str/includes? (:message result) "support@example.com"))
              (is (nil? (users/account ctx "household-11@example.org")))

              (is (= :signup-rate-limited (:error verify-race-res))
                  "Concurrent OTP verification race past ceiling must also be rejected")
              (is (nil? (users/account ctx "otp-racer-11@example.org")))

              (is (= events-before events-after)
                  "Per-network pacing stays in ephemeral operational memory and never appends events on rejection")

              (is (some #(and (str/includes? (:message %) "signup_network_limit_hit")
                              (str/includes? (:message %) "email_otp")
                              (str/includes? (:message %) "198.51.100.0/24")
                              (str/includes? (:message %) "AS64500"))
                        warnings)
                  (pr-str warnings))
              (assert-no-secrets-in-warnings warnings ["198.51.100.20" "household-11@example.org" "household-11"]))))

        (testing "adjacent IPv4 /32 is unaffected while same network gets Google OAuth headroom #11..#15 and blocks #16"
          (let [other-ip-res (complete-otp-signup! ctx "neighbor@example.org" other-ipv4-net)]
            (is (true? (:ok other-ip-res)) "Different IPv4 /32 must have its own bucket"))

          (dotimes [i 5]
            (let [email (str "oauth-headroom-" (+ 11 i) "@example.org")
                  res (complete-oauth-signup! ctx auth-state email "/" ipv4-net)]
              (is (true? (:ok res)) (str "Google OAuth account #" (+ 11 i) " should succeed within headroom"))))

          (let [{:keys [result warnings]}
                (with-captured-warnings "app.user-service"
                  #(complete-oauth-signup! ctx auth-state "oauth-16@example.org" "/dashboard" ipv4-net))]
            (is (= :signup-rate-limited (:error result)))
            (is (= "/dashboard" (:return-to result)))
            (is (= "signup-rate-limited" (users/oauth-error-code :signup-rate-limited)))
            (is (str/includes? (str (users/oauth-error-message "signup-rate-limited")) "support@example.com"))
            (is (nil? (users/account ctx "oauth-16@example.org")))
            (is (some #(and (str/includes? (:message %) "signup_network_limit_hit")
                            (str/includes? (:message %) "google_oauth")
                            (str/includes? (:message %) "198.51.100.0/24"))
                      warnings)
                (pr-str warnings))
            (assert-no-secrets-in-warnings warnings ["198.51.100.20" "oauth-16@example.org" "oauth-16"])))

        (testing "returning active Account still signs in freely via Email OTP and Google OAuth even after ceiling is hit"
          (let [ret-otp (complete-otp-signup! (assoc ctx :auth/now-sec (+ base-now 900))
                                              existing-email ipv4-net)
                ret-oauth (complete-oauth-signup! ctx auth-state existing-email "/" ipv4-net)]
            (is (true? (:ok ret-otp)) (pr-str ret-otp))
            (is (true? (:ok ret-oauth)) (pr-str ret-oauth))))

        (testing "rolling 24-hour window expires old creations cleanly"
          (let [after-24h-ctx (assoc ctx :auth/now-sec (+ base-now (* 24 3600) 1))
                post-window-res (complete-otp-signup! after-24h-ctx "next-day-user@example.org" ipv4-net)]
            (is (true? (:ok post-window-res)) (pr-str post-window-res))))

        (testing "IPv6 addresses share a /64 pacing bucket and log masked /48 prefix without raw IPv6"
          (dotimes [i 5]
            (is (true? (:ok (complete-otp-signup! ctx (str "v6-a-" i "@example.org") ipv6-host-a)))))
          (dotimes [i 5]
            (is (true? (:ok (complete-otp-signup! ctx (str "v6-b-" i "@example.org") ipv6-host-b-same-64)))))
          (let [{:keys [result warnings]}
                (with-captured-warnings "app.user-service"
                  #(users/start-email-otp! ctx "v6-11@example.org" nil "/" ipv6-host-b-same-64))
                other-v6-res (complete-otp-signup! ctx "v6-other@example.org" ipv6-other-64)]
            (is (= :signup-rate-limited (:error result)))
            (is (true? (:ok other-v6-res)) "Different IPv6 /64 must have its own bucket")
            (is (some #(and (str/includes? (:message %) "signup_network_limit_hit")
                            (str/includes? (:message %) "2001:db8:abcd::/48")
                            (str/includes? (:message %) "AS64501"))
                      warnings)
                (pr-str warnings))
            (assert-no-secrets-in-warnings warnings ["2001:db8:abcd:0012::1"
                                                    "2001:db8:abcd:0012:ffff::99"
                                                    "v6-11@example.org"])))

        (testing "client IP header precedence falls back from CF-Connecting-IP to Fly-Client-IP to leftmost X-Forwarded-For"
          (let [fly-opts {:headers {"fly-client-ip" "192.0.2.40"
                                    "x-forwarded-for" "192.0.2.99, 10.0.0.1"}
                          :remote-addr "127.0.0.1"}
                xff-opts {:headers {"x-forwarded-for" "192.0.2.70, 10.0.0.2"}
                          :remote-addr "127.0.0.1"}]
            (dotimes [i 10]
              (is (true? (:ok (complete-otp-signup! ctx (str "fly-" i "@example.org") fly-opts)))))
            (is (= :signup-rate-limited
                   (:error (users/start-email-otp! ctx "fly-11@example.org" nil "/" fly-opts))))
            (is (true? (:ok (complete-otp-signup! ctx "xff-1@example.org" xff-opts)))
                "X-Forwarded-For leftmost IP must form an independent bucket from Fly-Client-IP")))))))
