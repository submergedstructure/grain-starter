(ns app.web-api.auth-config
  (:require [clojure.string :as str]
            [app.auth-provider.interface :as auth-provider]
            [app.auth-provider-local.interface :as local-auth]
            [app.auth-provider-stytch.interface :as stytch-auth]
            [app.email.interface :as email]
            [app.email-mailpit.interface :as email-mailpit]
            [app.email-resend.interface :as email-resend]
            [app.email-ses.interface :as email-ses]
            [app.turnstile.interface :as turnstile]
            [app.turnstile-cloudflare.interface :as turnstile-cloudflare])
  (:import [java.net URI]
           [java.security SecureRandom]
           [java.util Base64]))

(defn- dev-secret []
  (let [key (byte-array 32)]
    (.nextBytes (SecureRandom.) key)
    (.encodeToString (Base64/getEncoder) key)))

(defn- non-blank-str? [value]
  (and (string? value) (not (str/blank? value))))

(defn- valid-origin? [^URI origin dev?]
  (and (.getHost origin)
       (nil? (.getUserInfo origin))
       (nil? (.getQuery origin))
       (nil? (.getFragment origin))
       (contains? #{"" "/"} (.getPath origin))
       (or (= "https" (.getScheme origin))
           (and dev?
                (= "http" (.getScheme origin))
                (contains? #{"127.0.0.1" "localhost" "[::1]"} (.getHost origin))))))

(defn- valid-endpoint-url? [^URI endpoint dev?]
  (and (.getHost endpoint)
       (nil? (.getUserInfo endpoint))
       (nil? (.getQuery endpoint))
       (nil? (.getFragment endpoint))
       (or (= "https" (.getScheme endpoint))
           (and dev?
                (= "http" (.getScheme endpoint))
                (contains? #{"127.0.0.1" "localhost" "[::1]"} (.getHost endpoint))))))

(defn- configured-turnstile-verifier [config dev?]
  (let [raw (:turnstile/provider config)]
    (cond
      (turnstile/verifier? raw)
      raw

      (or (nil? raw) (keyword? raw) (string? raw))
      (let [site-key (when (non-blank-str? (:turnstile/site-key config))
                       (str/trim (:turnstile/site-key config)))
            secret-key (when (non-blank-str? (:turnstile/secret-key config))
                         (str/trim (:turnstile/secret-key config)))
            explicit-provider (cond
                                (keyword? raw) raw
                                (non-blank-str? raw) (keyword (str/trim raw))
                                :else nil)]
        (when (and (not= :none explicit-provider)
                   (not= (boolean site-key) (boolean secret-key)))
          (throw (ex-info "Configure both turnstile/site-key and turnstile/secret-key, or leave both unset" {})))
        (let [provider-key (or explicit-provider
                               (when (and site-key secret-key) :cloudflare)
                               :none)]
          (case provider-key
            :none
            (turnstile/noop-verifier)

            :cloudflare
            (do
              (when-not (and site-key secret-key)
                (throw (ex-info "Configure both turnstile/site-key and turnstile/secret-key when turnstile/provider is :cloudflare" {})))
              (let [verify-url (or (when (non-blank-str? (:turnstile/verify-url config))
                                     (str/trim (:turnstile/verify-url config)))
                                   turnstile-cloudflare/default-verify-url)
                    verify-uri (URI. verify-url)]
                (when-not (valid-endpoint-url? verify-uri dev?)
                  (throw (ex-info "Configure turnstile/verify-url as a valid HTTPS URL (HTTP loopback is supported in dev)" {})))
                (turnstile-cloudflare/verifier {:site-key site-key
                                                :secret-key secret-key
                                                :verify-url (str verify-uri)})))

            (throw (ex-info "Unknown turnstile provider" {:provider provider-key})))))

      :else
      (throw (ex-info "Configured turnstile/provider must implement TurnstileVerifier or name :cloudflare or :none" {})))))

(defn- configured-email-sender [config dev?]
  (let [raw (:email/provider config)]
    (cond
      (email/sender? raw)
      (do
        (when (and (not dev?) (= :mailpit (email/sender-kind raw)))
          (throw (ex-info "Mailpit email sender is forbidden outside the dev environment" {})))
        raw)

      (or (nil? raw) (keyword? raw) (string? raw))
      (let [provider-key (cond
                           (keyword? raw) raw
                           (non-blank-str? raw) (keyword (str/trim raw))
                           (non-blank-str? (:resend/api-key config)) :resend
                           :else :none)]
        (case provider-key
          :none nil

          :mailpit
          (do
            (when-not dev?
              (throw (ex-info "Mailpit email sender is forbidden outside the dev environment" {})))
            (let [mailpit-url (or (when (non-blank-str? (:email/mailpit-url config))
                                    (str/trim (:email/mailpit-url config)))
                                  "http://127.0.0.1:8025")
                  mailpit-uri (URI. mailpit-url)]
              (when-not (valid-origin? mailpit-uri true)
                (throw (ex-info "Configure email/mailpit-url as a valid loopback HTTP or HTTPS origin" {})))
              (email-mailpit/sender {:from (:email/from config)
                                     :url (str/replace (str mailpit-uri) #"/$" "")})))

          :resend
          (let [base-url (or (when (non-blank-str? (:resend/base-url config))
                               (str/trim (:resend/base-url config)))
                             "https://api.resend.com")
                base-uri (URI. base-url)]
            (when-not (valid-origin? base-uri dev?)
              (throw (ex-info "Configure resend/base-url as a valid HTTPS origin (HTTP loopback is supported in dev)" {})))
            (email-resend/sender {:api-key (:resend/api-key config)
                                  :base-url (str/replace (str base-uri) #"/$" "")}))

          :ses
          (do
            (when-not (non-blank-str? (:email/from config))
              (throw (ex-info "Configure email/from when email/provider is :ses" {})))
            (email-ses/sender {:from (:email/from config)
                               :region (:email/region config)}))

          (throw (ex-info "Unknown email provider" {:provider provider-key}))))

      :else
      (throw (ex-info "Configured email/provider must implement EmailSender or name :resend, :ses, :mailpit, or :none" {})))))

(defn- configured-provider [config email-sender dev?]
  (let [raw (:auth/provider config)]
    (cond
      (auth-provider/provider? raw)
      (do
        (when (and (not dev?) (= :local (auth-provider/provider-kind raw)))
          (throw (ex-info "Local authentication provider is forbidden outside the dev environment" {})))
        raw)

      (or (nil? raw) (keyword? raw) (string? raw))
      (let [provider-key (keyword (or raw (if dev? :local :stytch)))]
        (case provider-key
          :local
          (if dev?
            (local-auth/provider (cond-> {}
                                   email-sender
                                   (assoc :email-sender email-sender
                                          :otp-from (:email/from config)
                                          :otp-reply-to (:email/reply-to config))))
            (throw (ex-info "Local authentication provider is forbidden outside the dev environment" {})))

          :stytch
          (let [base-url (or (:stytch/base-url config) "https://api.stytch.com")
                base-uri (URI. base-url)]
            (when-not (valid-origin? base-uri dev?)
              (throw (ex-info "Configure stytch/base-url as a valid HTTPS origin (HTTP loopback is supported in dev)" {})))
            (stytch-auth/provider (cond-> {:project-id (:stytch/project-id config)
                                           :secret (:stytch/secret config)
                                           :public-token (:stytch/public-token config)
                                           :base-url (str/replace (str base-uri) #"/$" "")}
                                    email-sender
                                    (assoc :email-sender email-sender
                                           :otp-from (:email/from config)
                                           :otp-reply-to (:email/reply-to config)))))

          (throw (ex-info "Unknown authentication provider" {:provider provider-key}))))

      :else
      (throw (ex-info "Configured auth/provider must implement AuthProvider or name :stytch or :local" {})))))

(defn settings
  "Validate authentication configuration and assemble the selected AuthProvider, EmailSender, and TurnstileVerifier adapters."
  [config]
  (let [dev? (= "dev" (name (:env config)))
        origin (URI. (str (:auth/public-origin config)))
        secret (or (:auth/signing-secret config) (when dev? (dev-secret)))
        email-sender (configured-email-sender config dev?)
        provider (configured-provider config email-sender dev?)
        turnstile-verifier (configured-turnstile-verifier config dev?)
        support-email (if (non-blank-str? (:email/reply-to config))
                        (str/trim (:email/reply-to config))
                        email/default-support-email)]
    (when-not (valid-origin? origin dev?)
      (throw (ex-info "Configure auth/public-origin as the application's HTTPS origin (HTTP loopback is supported in dev)" {})))
    (when-not (and (string? secret) (>= (count secret) 32))
      (throw (ex-info "Configure auth/signing-secret with at least 32 random characters" {})))
    {:auth/secret secret
     :auth/origin (str/replace (str origin) #"/$" "")
     :auth/secure-cookie? (= "https" (.getScheme origin))
     :auth/dev? dev?
     :auth/provider provider
     :auth/turnstile-verifier turnstile-verifier
     :email/sender email-sender
     :email/reply-to support-email
     :ui/asset-root (or (:ui/asset-root config) "/assets")}))
