(ns app.user-service.interface
  (:require [app.user-service.core.commands :as commands]
            [app.user-service.core.event-model]
            [app.user-service.core.logic :as logic]
            [app.user-service.core.periodic-tasks]
            [app.user-service.core.processors]
            [app.user-service.core.queries]
            [app.user-service.core.read-models :as reads]
            [app.user-service.views :as views]))

(def session-ttl-seconds logic/session-ttl-seconds)
(def oauth-state-ttl-seconds logic/oauth-state-ttl-seconds)
(def otp-challenge-ttl-seconds logic/otp-challenge-ttl-seconds)
(def signup-network-window-hours logic/signup-network-window-hours)
(def signup-network-otp-limit logic/signup-network-otp-limit)
(def signup-network-oauth-limit logic/signup-network-oauth-limit)
(def disposable-email-burst-threshold logic/disposable-email-burst-threshold)
(def default-return-to logic/default-return-to)
(def safe-return-to logic/safe-return-to)
(def auth-notice-message logic/auth-notice-message)
(def oauth-error-code logic/oauth-error-code)
(def oauth-error-message logic/oauth-error-message)
(def oauth-failure-redirect-url logic/oauth-failure-redirect-url)
(def canonical-origin-redirect logic/canonical-origin-redirect)
(def valid-auth-post-origin? logic/valid-auth-post-origin?)
(def start-google-oauth logic/start-google-oauth)
(def verify-oauth-state-token logic/verify-oauth-state-token)
(def verify-otp-challenge-token logic/verify-otp-challenge-token)
(def disposable-email-domain? logic/disposable-email-domain?)
(def network-signup-limit logic/network-signup-limit)
(def evaluate-signup-network-pacing logic/evaluate-signup-network-pacing)
(def permits-new-account-creation? logic/permits-new-account-creation?)
(def classify-turnstile-verification logic/classify-turnstile-verification)
(def permits-otp-send? logic/permits-otp-send?)
(def abuse-signal-label logic/abuse-signal-label)
(def new-signup-limiter logic/new-signup-limiter)

(def authenticate! commands/authenticate!)
(def deactivate! commands/deactivate!)
(def logout! commands/logout!)
(def start-email-otp! commands/start-email-otp!)
(def verify-email-otp! commands/verify-email-otp!)
(def complete-google-oauth! commands/complete-google-oauth!)
(def delete-account! commands/delete-account!)

(defn account [ctx email] (reads/account ctx email))
(defn session [ctx token] (reads/session ctx token))

(def home-page views/home-page)
(def sign-in-page views/sign-in-page)
(def verify-otp-page views/verify-otp-page)
(def local-google-oauth-page views/local-google-oauth-page)
(def account-page views/account-page)
(def account-deleted-page views/account-deleted-page)
