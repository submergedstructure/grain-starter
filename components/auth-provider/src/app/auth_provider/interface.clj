(ns app.auth-provider.interface
  (:require [app.auth-provider.interface.protocol :as protocol]))

(defn provider?
  "Return true when value satisfies the AuthProvider protocol."
  [value]
  (satisfies? protocol/AuthProvider value))

(defn provider-kind
  "Return the keyword identifying the configured authentication provider."
  [provider]
  (protocol/provider-kind provider))

(defn send-email-otp!
  "Send a 6-digit email OTP through the configured authentication provider."
  [provider opts]
  (protocol/send-email-otp! provider opts))

(defn authenticate-email-otp!
  "Verify a 6-digit email OTP through the configured authentication provider."
  [provider opts]
  (protocol/authenticate-email-otp! provider opts))

(defn google-oauth-start-url
  "Return the redirect URL that starts Google OAuth for the configured provider."
  [provider opts]
  (protocol/google-oauth-start-url provider opts))

(defn authenticate-oauth!
  "Exchange a Google OAuth callback token and PKCE verifier through the configured provider."
  [provider opts]
  (protocol/authenticate-oauth! provider opts))

(defn delete-user!
  "Permanently delete the external provider identity for provider-user-id."
  [provider provider-user-id]
  (protocol/delete-user! provider provider-user-id))
