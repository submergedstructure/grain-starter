(ns app.user-service.email-test
  "Unit and brick tests for user-service authentication, OAuth PKCE, OTP email,
   closed-set error/notice handling, canonical origin redirects, and CSRF validation."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [app.auth-provider.interface.protocol :as auth-protocol]
            [app.user-service.core.logic :as logic]
            [app.user-service.interface :as users]
            [app.user-service.interface.schemas :as schemas])
  (:import [java.net URI URLDecoder]
           [java.nio.charset StandardCharsets]
           [java.security MessageDigest]
           [java.util.logging Handler Level LogRecord Logger]))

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

(defn- parse-query-map [raw-query]
  (if (str/blank? raw-query)
    {}
    (into {}
          (keep (fn [pair]
                  (let [[k v] (str/split pair #"=" 2)]
                    (when (seq k)
                      [(URLDecoder/decode k StandardCharsets/UTF_8)
                       (URLDecoder/decode (or v "") StandardCharsets/UTF_8)]))))
          (str/split raw-query #"&"))))

(defn- oauth-stub-provider [oauth-result]
  (reify auth-protocol/AuthProvider
    (provider-kind [_] :stub)
    (send-email-otp! [_ _] (throw (ex-info "should not be called" {})))
    (authenticate-email-otp! [_ _] nil)
    (google-oauth-start-url [_ opts]
      (str "https://stub.example/oauth?challenge=" (:code-challenge opts)))
    (authenticate-oauth! [_ _] oauth-result)
    (delete-user! [_ _] {:deleted true})))

(deftest account-address-syntax
  (let [label (apply str (repeat 63 "a"))
        domain (str label "." label "." label)
        at-limit (str (apply str (repeat 62 "a")) "@" domain)]
    (testing "Email addresses are trimmed, lowercased, and limited to 254 characters"
      (doseq [[input canonical] [["  O'Neil+Tag@Sub-Domain.Example " "o'neil+tag@sub-domain.example"]
                                 ["user@localhost" "user@localhost"]
                                 [(str "x@" label) (str "x@" label)]
                                 [at-limit at-limit]]]
        (is (m/validate :user/email-address input) input)
        (is (= canonical (logic/normalize input)) input)))
    (testing "invalid syntax, oversize inputs and non-ASCII input before case folding"
      (doseq [input [nil "" "a@@example.org" "a b@example.org" "a@b..org" "a@example.org."
                     "a@bad_host" "a@-example.org" "a@example-.org" "a@b,c@d" "K@example.org"
                     "a\u0000@example.org" (str "a@" label "b") (str "x" at-limit)]]
        (is (false? (m/validate :user/email-address input)) (pr-str input))
        (is (nil? (logic/normalize input)) (pr-str input))))))

(deftest safe-return-to-validation
  (testing "same-origin relative paths and /account are preserved"
    (doseq [path ["/" "/dashboard" "/items?q=hello" "/items/42?return-to=%2F" "/account"]]
      (is (= path (users/safe-return-to path)) path)))
  (testing "external URLs, protocol-relative paths, control characters, and auth loops fall back to /"
    (doseq [bad [nil "" "  " "https://evil.example/steal" "http://127.0.0.1:8080/dashboard"
                 "//evil.example/steal" "/\\evil.example" "dashboard" "/auth" "/auth/sign-in"
                 "/auth/logout" "/auth/account/delete" "/dashboard\r\nSet-Cookie: a=1"
                 "/dashboard\u0000x"]]
      (is (= "/" (users/safe-return-to bad)) (pr-str bad)))))

(deftest registered-command-schemas
  (testing ":user/authenticate and :user/deactivate validate email syntax"
    (is (m/validate :user/authenticate {:email-address " User+Tag@Example.org "
                                        :provider-user-id "user-test-1"
                                        :auth-method :email-otp}))
    (is (m/validate :user/authenticate {:email-address "user@example.org"
                                        :auth-method :google-oauth}))
    (is (false? (m/validate :user/authenticate {:email-address "user@bad_domain.example"
                                                :auth-method :email-otp})))
    (is (false? (m/validate :user/authenticate {:email-address "user@example.org"
                                                :auth-method :password})))
    (is (m/validate :user/deactivate {:email-address " User+Tag@Example.org "}))
    (is (false? (m/validate :user/deactivate {:email-address "user@bad_domain.example"}))))
  (testing ":user/logout and :user/delete-account are closed maps"
    (is (m/validate :user/logout {}))
    (is (m/validate :user/delete-account {}))
    (is (false? (m/validate :user/delete-account {:unexpected true})))))

(deftest account-reducer-lifecycle-and-clean-resignup
  (let [uid1 (random-uuid)
        uid2 (random-uuid)
        s1 (logic/account-state nil {:event/type :user/authenticated
                                     :event/id (random-uuid)
                                     :user-id uid1
                                     :email-address "user@example.org"
                                     :provider-user-id "stytch-1"
                                     :auth-method :email-otp
                                     :created true})
        s2 (logic/account-state s1 {:event/type :user/authenticated
                                    :event/id (random-uuid)
                                    :user-id uid1
                                    :email-address "user@example.org"
                                    :provider-user-id "stytch-1"
                                    :auth-method :google-oauth
                                    :created false})
        s3 (logic/account-state s2 {:event/type :user/logged-out
                                    :event/id (random-uuid)
                                    :user-id uid1
                                    :email-address "user@example.org"})
        s4 (logic/account-state s3 {:event/type :user/deleted
                                    :event/id (random-uuid)
                                    :user-id uid1
                                    :email-address "user@example.org"
                                    :provider-user-id "stytch-1"})
        s5 (logic/account-state s4 {:event/type :user/authenticated
                                    :event/id (random-uuid)
                                    :user-id uid2
                                    :email-address "user@example.org"
                                    :provider-user-id "stytch-2"
                                    :auth-method :google-oauth
                                    :created true})]
    (doseq [s [s1 s2 s3 s4 s5]]
      (is (m/validate schemas/account s)))
    (is (= uid1 (:user-id s1) (:user-id s2)))
    (is (= 1 (:version s3)))
    (is (false? (:active s4)))
    (is (true? (:deleted s4)))
    (is (= 2 (:version s4)))
    (is (nil? (:provider-user-id s4)))
    (is (= uid2 (:user-id s5)))
    (is (true? (:active s5)))
    (is (false? (:deleted s5)))
    (is (= 0 (:version s5)))))

(deftest rolling-session-refresh-and-resend-cooldown
  (let [now 1700000000]
    (is (false? (logic/session-needs-refresh? {:exp (+ now logic/session-ttl-seconds)} now)))
    (is (false? (logic/session-needs-refresh? {:exp (+ now (- logic/session-ttl-seconds 3600))} now)))
    (is (true? (logic/session-needs-refresh? {:exp (+ now (- logic/session-ttl-seconds 86400))} now)))
    (is (= 60 (logic/resend-cooldown-remaining now now)))
    (is (= 15 (logic/resend-cooldown-remaining (- now 45) now)))
    (is (= 0 (logic/resend-cooldown-remaining (- now 60) now)))))

(deftest provider-neutral-oauth-start-and-invalid-email-rejection
  (let [captured (atom nil)
        stub (reify auth-protocol/AuthProvider
               (provider-kind [_] :stub)
               (send-email-otp! [_ _] (throw (ex-info "should not be called" {})))
               (authenticate-email-otp! [_ _] nil)
               (google-oauth-start-url [_ opts]
                 (reset! captured opts)
                 (str "https://stub.example/oauth?challenge=" (:code-challenge opts)))
               (authenticate-oauth! [_ _] nil)
               (delete-user! [_ _] {:deleted true}))
        ctx {:auth/secret "0123456789abcdef0123456789abcdef"
             :auth/origin "https://app.example.org"
             :auth/provider stub
             :tenant-id (random-uuid)}
        oauth (users/start-google-oauth ctx "/dashboard?tab=overview")]
    (is (= "https://app.example.org/auth/oauth/google/callback" (:callback-url @captured)))
    (is (seq (:code-challenge @captured)))
    (is (not (contains? @captured :state))
        "Unused application OAuth state parameter must not be passed to AuthProvider")
    (is (not (contains? oauth :state))
        "start-google-oauth must rely solely on PKCE without returning unused :state")
    (let [decoded (users/verify-oauth-state-token ctx (:state-token oauth))
          direct-token (logic/signed-oauth-state-token ctx {:code-verifier "pkce-direct-verifier"
                                                            :return-to "/"})
          direct-decoded (users/verify-oauth-state-token ctx direct-token)]
      (is (= "/dashboard?tab=overview" (:return-to decoded)))
      (is (= (:code-challenge @captured) (logic/pkce-challenge (:code-verifier decoded))))
      (is (not (contains? decoded :state))
          "Signed OAuth PKCE cookie must not carry unused :state claim")
      (is (= "pkce-direct-verifier" (:code-verifier direct-decoded)))
      (is (= "/" (:return-to direct-decoded)))
      (is (not (contains? direct-decoded :state))))
    (let [local-html (users/local-google-oauth-page {:code-challenge "abc-pkce-challenge"})]
      (is (str/includes? local-html "name=\"code-challenge\""))
      (is (str/includes? local-html "value=\"abc-pkce-challenge\""))
      (is (not (str/includes? local-html "name=\"state\""))
          "Local Google OAuth simulator form must not include unused state input"))
    (is (= :invalid-email (:error (users/start-email-otp! ctx "user@bad_domain.example" nil "/"))))))

;; --- OAuth Diagnostics Error Codes and Guardrails ---

(deftest google-oauth-failure-diagnostics-are-structured-and-secret-free
  (let [secret-canary "oauth-secret-canary-0123456789abcdef"
        cb-token-canary "callback-token-canary-987654321"
        forged-jwt-canary "forged.jwt.canary-payload"
        base-now 1700000000
        ctx {:auth/secret secret-canary
             :auth/origin "https://app.example.com"
             :auth/provider (oauth-stub-provider nil)
             :auth/now-sec base-now
             :tenant-id (random-uuid)}
        oauth (users/start-google-oauth ctx "/dashboard?tab=overview")
        state-token (:state-token oauth)
        verifier-canary (:code-verifier (users/verify-oauth-state-token ctx state-token))
        assert-secret-free (fn [warnings]
                             (doseq [{:keys [message]} warnings
                                     canary [secret-canary cb-token-canary forged-jwt-canary state-token verifier-canary]]
                               (is (not (str/includes? (str message) canary))
                                   (str "Warning must never leak sensitive material: " message))))]
    (is (string? verifier-canary))

    (testing "missing auth-oauth cookie logs distinct missing-state-cookie warning without secrets"
      (let [{:keys [result warnings]}
            (with-captured-warnings "app.user-service"
              #(users/complete-google-oauth! ctx nil cb-token-canary))]
        (is (= :invalid-oauth (:error result)))
        (is (= "Google sign-in could not be verified. Please try again." (:message result)))
        (is (pos? (count warnings)))
        (is (some #(str/includes? (str (:message %)) "missing-state-cookie") warnings)
            (pr-str warnings))
        (assert-secret-free warnings)))

    (testing "missing callback token logs distinct missing-callback-token warning without secrets"
      (let [{:keys [result warnings]}
            (with-captured-warnings "app.user-service"
              #(users/complete-google-oauth! ctx state-token ""))]
        (is (= :invalid-oauth (:error result)))
        (is (= "Google sign-in could not be verified. Please try again." (:message result)))
        (is (pos? (count warnings)))
        (is (some #(str/includes? (str (:message %)) "missing-callback-token") warnings)
            (pr-str warnings))
        (assert-secret-free warnings)))

    (testing "forged or expired auth-oauth JWT logs distinct invalid-state-token warning without secrets"
      (let [forged (with-captured-warnings "app.user-service"
                     #(users/complete-google-oauth! ctx forged-jwt-canary cb-token-canary))
            expired (with-captured-warnings "app.user-service"
                      #(users/complete-google-oauth! (assoc ctx :auth/now-sec (+ base-now 700))
                                                     state-token
                                                     cb-token-canary))]
        (doseq [{:keys [result warnings]} [forged expired]]
          (is (= :invalid-oauth (:error result)))
          (is (= "Google sign-in could not be verified. Please try again." (:message result)))
          (is (pos? (count warnings)))
          (is (some #(str/includes? (str (:message %)) "invalid-state-token") warnings)
              (pr-str warnings))
          (assert-secret-free warnings))))

    (testing "provider rejection logs distinct provider-rejected warning and preserves safe return-to"
      (let [{:keys [result warnings]}
            (with-captured-warnings "app.user-service"
              #(users/complete-google-oauth! ctx state-token cb-token-canary))]
        (is (= :invalid-oauth (:error result)))
        (is (= "/dashboard?tab=overview" (:return-to result)))
        (is (= "Google sign-in could not be verified. Please try again." (:message result)))
        (is (pos? (count warnings)))
        (is (some #(str/includes? (str (:message %)) "provider-rejected") warnings)
            (pr-str warnings))
        (assert-secret-free warnings)))))

(deftest closed-set-oauth-error-codes-ignore-arbitrary-strings
  (testing "known OAuth failure keywords map to closed-set URL codes and fixed messages"
    (doseq [[error-kw expected-code expected-message]
            [[:invalid-oauth "oauth-invalid" "Google sign-in could not be verified. Please try again."]
             [:unverified-email "oauth-unverified-email" "Google sign-in requires a verified email address."]
             [:deactivated "account-deactivated" "This account has been deactivated and cannot sign in."]
             [:unavailable "auth-unavailable" "Sign-in is temporarily unavailable. Please try again."]
             [:oauth-expired "oauth-expired" "Google sign-in session expired. Please try again."]]]
      (is (= expected-code (users/oauth-error-code error-kw)) (pr-str error-kw))
      (is (= expected-message (users/oauth-error-message expected-code)) (pr-str expected-code)))
    (is (= "oauth-invalid" (users/oauth-error-code :unexpected-error-key))))

  (testing "unknown or spoofed error query values resolve to nil and are never reflected"
    (doseq [spoofed [nil "" "   " "unknown" "phishing-banner"
                     "Your account was compromised" "<script>alert(1)</script>"]]
      (is (nil? (users/oauth-error-message spoofed)) (pr-str spoofed)))))

(deftest canonical-hostname-check-redirects-non-canonical-hosts
  (testing "matching hostnames compare case-insensitively without port so ephemeral test ports stay valid"
    (is (nil? (users/canonical-origin-redirect "https://app.example.com" "app.example.com" "/")))
    (is (nil? (users/canonical-origin-redirect "https://app.example.com" "APP.EXAMPLE.COM:443" "/dashboard")))
    (is (nil? (users/canonical-origin-redirect "http://127.0.0.1:8080" "127.0.0.1:54321" "/")))
    (is (nil? (users/canonical-origin-redirect "http://127.0.0.1:8080" "127.0.0.1:8080" "/")))
    (is (nil? (users/canonical-origin-redirect "http://127.0.0.1:8080" nil "/"))))

  (testing "non-canonical hostnames redirect to canonical origin /auth/sign-in preserving safe return-to"
    (let [fly-redirect (users/canonical-origin-redirect "https://app.example.com"
                                                        "my-app.fly.dev"
                                                        "/dashboard?tab=overview")
          fly-uri (URI/create fly-redirect)
          www-redirect (users/canonical-origin-redirect "https://app.example.com"
                                                        "www.app.example.com"
                                                        nil)
          evil-redirect (users/canonical-origin-redirect "https://app.example.com"
                                                         "my-app.fly.dev"
                                                         "https://evil.example/phish")
          localhost-redirect (users/canonical-origin-redirect "http://127.0.0.1:8080"
                                                              "localhost:8080"
                                                              "/dashboard?tab=overview")
          localhost-uri (URI/create localhost-redirect)]
      (is (= "https" (.getScheme fly-uri)))
      (is (= "app.example.com" (.getHost fly-uri)))
      (is (= "/auth/sign-in" (.getPath fly-uri)))
      (is (= "/dashboard?tab=overview" (get (parse-query-map (.getRawQuery fly-uri)) "return-to")))

      (is (= "https://app.example.com/auth/sign-in" www-redirect))
      (is (= "https://app.example.com/auth/sign-in" evil-redirect))

      (is (= "http" (.getScheme localhost-uri)))
      (is (= "127.0.0.1" (.getHost localhost-uri)))
      (is (= 8080 (.getPort localhost-uri)))
      (is (= "/auth/sign-in" (.getPath localhost-uri)))
      (is (= "/dashboard?tab=overview" (get (parse-query-map (.getRawQuery localhost-uri)) "return-to"))))))

(defn- expected-asset-path [asset-root filename]
  (let [base (str asset-root "/" filename)]
    (if-let [res (io/resource (str "web-api/public/assets/" filename))]
      (with-open [in (.openStream res)]
        (let [digest (.digest (MessageDigest/getInstance "SHA-256") (.readAllBytes in))
              rev (subs (apply str (map #(format "%02x" (bit-and % 0xff)) digest)) 0 12)]
          (str base "?v=" rev)))
      base)))

(deftest sign-in-page-google-oauth-double-submit-and-bfcache-restore-guard
  (let [html (users/sign-in-page {:return-to "/"})
        custom-html (users/sign-in-page {:return-to "/" :ui-asset-root "/custom-assets"})
        expected-script (expected-asset-path "/assets" "auth-sign-in.js")
        expected-custom-script (expected-asset-path "/custom-assets" "auth-sign-in.js")
        script-resource (io/resource "web-api/public/assets/auth-sign-in.js")]
    (testing "sign-in-page loads CSP-safe content-hashed external double-submit guard script for #google-oauth-form"
      (is (re-matches #"/assets/auth-sign-in\.js\?v=[0-9a-f]{12}" expected-script))
      (is (str/includes? html "id=\"google-oauth-form\""))
      (is (str/includes? html "id=\"google-sign-in-btn\""))
      (is (str/includes? html (str "src=\"" expected-script "\"")))
      (is (str/includes? custom-html (str "src=\"" expected-custom-script "\"")))
      (is (not (re-find #"(?i)onsubmit=" html)))
      (is (not (re-find #"(?is)<script(?![^>]*\bsrc=)[^>]*>" html))))

    (testing "auth-sign-in.js prevents duplicate Google OAuth submits and restores button on bfcache pageshow"
      (is (some? script-resource) "web-api/public/assets/auth-sign-in.js resource must exist")
      (when script-resource
        (let [js (slurp script-resource)]
          (is (str/includes? js "__grainAuthSignInInitialized"))
          (is (str/includes? js "google-oauth-form"))
          (is (str/includes? js "google-sign-in-btn"))
          (is (str/includes? js "submit"))
          (is (str/includes? js "preventDefault"))
          (is (str/includes? js "disabled"))
          (is (str/includes? js "pageshow")))))))

;; --- Closed-Set Auth Notice Messages ---

(deftest closed-set-auth-notice-messages-ignore-arbitrary-strings
  (testing "signed-out notice code maps to fixed sign-out confirmation message"
    (is (= "You have been signed out." (users/auth-notice-message "signed-out")))
    (let [html (users/sign-in-page {:return-to "/"
                                    :notice (users/auth-notice-message "signed-out")})]
      (is (str/includes? html "id=\"auth-notice-banner\""))
      (is (str/includes? html "You have been signed out."))))

  (testing "unknown or spoofed notice query values resolve to nil and are never rendered"
    (doseq [spoofed [nil "" "   " "unknown" "phishing-notice"
                     "Your password expired" "<script>alert(1)</script>"]]
      (is (nil? (users/auth-notice-message spoofed)) (pr-str spoofed)))
    (let [html (users/sign-in-page {:return-to "/"
                                    :notice (users/auth-notice-message "spoofed-banner")})]
      (is (not (str/includes? html "id=\"auth-notice-banner\""))))))

;; --- Auth POST Origin CSRF Validation ---

(deftest auth-post-origin-csrf-validation
  (testing "canonical production HTTPS origin validates exact scheme, host, and port"
    (doseq [opts [{:canonical-origin "https://app.example.com" :dev? false
                   :origin "https://app.example.com"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :origin "https://APP.EXAMPLE.COM"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :origin "https://app.example.com:443"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :origin "https://app.example.com" :sec-fetch-site "same-origin"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :sec-fetch-site "same-origin"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :sec-fetch-site "SAME-ORIGIN"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :referer "https://app.example.com/auth/sign-in?return-to=%2Faccount"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :referer "https://APP.EXAMPLE.COM:443/account"}]]
      (is (true? (users/valid-auth-post-origin? opts)) (pr-str opts))))

  (testing "rejects cross-origin, Origin: null, same-site subdomains, bad Sec-Fetch-Site, mismatched Referer, and missing headers"
    (doseq [opts [{:canonical-origin "https://app.example.com" :dev? false
                   :origin "https://evil.example"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :origin "null"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :origin "null"
                   :sec-fetch-site "same-origin"
                   :referer "https://app.example.com/account"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :origin "https://staging.app.example.com"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :origin "https://www.app.example.com"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :origin "http://app.example.com"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :origin "https://app.example.com:8443"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :origin "https://app.example.com/auth/logout"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :origin "not-a-uri"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :origin "https://evil.example"
                   :sec-fetch-site "same-origin"
                   :referer "https://app.example.com/account"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :origin "https://app.example.com"
                   :sec-fetch-site "cross-site"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :origin "https://app.example.com"
                   :sec-fetch-site "same-site"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :sec-fetch-site "same-site"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :sec-fetch-site "cross-site"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :sec-fetch-site "none"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :sec-fetch-site "same-site"
                   :referer "https://app.example.com/auth/sign-in"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :sec-fetch-site "same-origin"
                   :referer "https://staging.app.example.com/attack"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :referer "https://staging.app.example.com/auth/sign-in"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :referer "http://app.example.com/auth/sign-in"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :referer "https://evil.example/phish"}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :referer "not-a-uri"}
                  {:canonical-origin "https://app.example.com" :dev? false}
                  {:canonical-origin "https://app.example.com" :dev? false
                   :origin "" :sec-fetch-site "  " :referer nil}]]
      (is (false? (users/valid-auth-post-origin? opts)) (pr-str opts))))

  (testing "dev mode allows ephemeral loopback ports for matching loopback host while rejecting cross-origin and mismatched hosts"
    (doseq [opts [{:canonical-origin "http://127.0.0.1:8080" :dev? true
                   :origin "http://127.0.0.1:8080"}
                  {:canonical-origin "http://127.0.0.1:8080" :dev? true
                   :origin "http://127.0.0.1:54321"}
                  {:canonical-origin "http://127.0.0.1:8080" :dev? true
                   :referer "http://127.0.0.1:54321/auth/sign-in"}
                  {:canonical-origin "http://localhost:8080" :dev? true
                   :origin "http://localhost:49152"}]]
      (is (true? (users/valid-auth-post-origin? opts)) (pr-str opts)))

    (doseq [opts [{:canonical-origin "http://127.0.0.1:8080" :dev? true
                   :origin "http://localhost:8080"}
                  {:canonical-origin "http://127.0.0.1:8080" :dev? true
                   :origin "https://127.0.0.1:8080"}
                  {:canonical-origin "http://127.0.0.1:8080" :dev? true
                   :origin "https://evil.example"}
                  {:canonical-origin "http://127.0.0.1:8080" :dev? true
                   :origin "http://evil.example:8080"}
                  {:canonical-origin "http://127.0.0.1:8080" :dev? true
                   :origin "https://staging.app.example.com"}
                  {:canonical-origin "http://127.0.0.1:8080" :dev? true
                   :origin "null"}
                  {:canonical-origin "http://127.0.0.1:8080" :dev? false
                   :origin "http://127.0.0.1:54321"}
                  {:canonical-origin "https://app.example.com" :dev? true
                   :origin "https://app.example.com:8443"}]]
      (is (false? (users/valid-auth-post-origin? opts)) (pr-str opts)))))
