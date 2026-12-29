(ns app.web-api.auth-http
  (:require [clojure.string :as str]
            [io.pedestal.http.body-params :as body]
            [io.pedestal.http.ring-middlewares :as middleware]
            [io.pedestal.interceptor.chain :as chain]
            [app.auth-provider.interface :as auth-provider]
            [app.auth-provider-local.interface :as local-auth]
            [app.turnstile.interface :as turnstile]
            [app.user-service.interface :as users])
  (:import [java.net URLEncoder]
           [java.nio.charset StandardCharsets]))

(def ^:private session-cookie-name "auth-token")
(def ^:private otp-cookie-name "auth-otp")
(def ^:private oauth-cookie-name "auth-oauth")

(defn- url-encode [value]
  (URLEncoder/encode (str value) StandardCharsets/UTF_8))

(defn- html-page [status html]
  {:status status
   :headers {"Content-Type" "text/html; charset=utf-8"
             "Cache-Control" "no-store"
             "Referrer-Policy" "same-origin"}
   :body html})

(defn- auth-page [status html]
  {:status status
   :headers {"Content-Type" "text/html; charset=utf-8"
             "Cache-Control" "no-store"
             "Referrer-Policy" "same-origin"
             "X-Robots-Tag" "noindex, nofollow"}
   :body html})

(defn- auth-redirect [location]
  {:status 303
   :headers {"Location" location
             "Cache-Control" "no-store"
             "Referrer-Policy" "same-origin"
             "X-Robots-Tag" "noindex, nofollow"}
   :body ""})

(defn- cookie [ctx value ttl]
  {:value value
   :path "/"
   :same-site :lax
   :http-only true
   :secure (:auth/secure-cookie? ctx)
   :max-age ttl})

(defn- form-value [form-params key-name]
  (or (get form-params (keyword key-name))
      (get form-params key-name)
      ""))

(defn- query-value [query-params key-name]
  (or (get query-params (keyword key-name))
      (get query-params key-name)))

(defn- cookie-value [request cookie-name]
  (get-in request [:cookies cookie-name :value]))

(defn- request-host [request]
  (get-in request [:headers "host"]))

(defn- local-dev-provider? [ctx]
  (and (:auth/dev? ctx)
       (= :local (auth-provider/provider-kind (:auth/provider ctx)))))

(defn- turnstile-site-key [ctx]
  (when-let [verifier (:auth/turnstile-verifier ctx)]
    (when (turnstile/configured? verifier)
      (turnstile/site-key verifier))))

(defn- request-network-opts [request]
  {:headers (:headers request)
   :remote-addr (:remote-addr request)})

(defn- post-origin-interceptor [ctx]
  {:name ::verify-post-origin
   :enter (fn [request-context]
            (let [headers (get-in request-context [:request :headers])]
              (if (users/valid-auth-post-origin?
                   {:canonical-origin (:auth/origin ctx)
                    :dev? (:auth/dev? ctx)
                    :origin (get headers "origin")
                    :sec-fetch-site (get headers "sec-fetch-site")
                    :referer (get headers "referer")})
                request-context
                (-> request-context
                    (assoc ::origin-rejected? true
                           :response {:status 403
                                      :headers {"Content-Type" "text/plain; charset=utf-8"
                                                "Cache-Control" "no-store"
                                                "Referrer-Policy" "same-origin"
                                                "X-Robots-Tag" "noindex, nofollow"}
                                      :body "Forbidden"})
                    chain/terminate))))})

(defn- sign-in-response [ctx request]
  (let [raw-return-to (query-value (:query-params request) "return-to")
        return-to (users/safe-return-to raw-return-to)
        canonical-redirect (users/canonical-origin-redirect
                            (:auth/origin ctx)
                            (request-host request)
                            raw-return-to)]
    (cond
      canonical-redirect
      (auth-redirect canonical-redirect)

      (:auth-claims request)
      (auth-redirect return-to)

      :else
      (auth-page 200 (users/sign-in-page
                      {:return-to return-to
                       :error (users/oauth-error-message (query-value (:query-params request) "error")
                                                         (:email/reply-to ctx))
                       :notice (users/auth-notice-message (query-value (:query-params request) "notice"))
                       :ui-asset-root (:ui/asset-root ctx)
                       :turnstile-site-key (turnstile-site-key ctx)
                       :support-email (:email/reply-to ctx)
                       :analytics-provider (:analytics/provider ctx)})))))

(defn- local-oauth-routes [ctx]
  (if (local-dev-provider? ctx)
    #{["/auth/oauth/google/local" :get
       (fn [request]
         (let [oauth-state (users/verify-oauth-state-token ctx (cookie-value request oauth-cookie-name))]
           (if oauth-state
             (auth-page 200 (users/local-google-oauth-page
                             {:code-challenge (query-value (:query-params request) "code_challenge")}))
             (auth-page 400 (users/sign-in-page
                             {:return-to users/default-return-to
                              :error "Google sign-in session expired. Please try again."
                              :ui-asset-root (:ui/asset-root ctx)
                              :support-email (:email/reply-to ctx)
                              :analytics-provider (:analytics/provider ctx)})))))
       :route-name ::local-google-oauth-page]
      ["/auth/oauth/google/local" :post
       [(body/body-params)
        (fn [{:keys [form-params] :as request}]
          (let [oauth-state (users/verify-oauth-state-token ctx (cookie-value request oauth-cookie-name))
                email (str/trim (str (form-value form-params "email-address")))
                code-challenge (form-value form-params "code-challenge")]
            (cond
              (nil? oauth-state)
              (auth-page 400 (users/sign-in-page
                              {:return-to users/default-return-to
                               :error "Google sign-in session expired. Please try again."
                               :ui-asset-root (:ui/asset-root ctx)
                               :support-email (:email/reply-to ctx)
                               :analytics-provider (:analytics/provider ctx)}))

              (or (str/blank? email) (not (str/includes? email "@")))
              (auth-page 400 (users/local-google-oauth-page
                              {:code-challenge code-challenge
                               :error "Enter a valid email address."}))

              :else
              (let [token (local-auth/issue-local-oauth-token!
                           (:auth/provider ctx)
                           {:email email :code-challenge code-challenge})]
                (auth-redirect (str "/auth/oauth/google/callback?token=" (url-encode token)
                                    "&stytch_token_type=oauth"))))))]
       :route-name ::local-google-oauth-submit]}
    #{}))

(defn routes
  "Return Pedestal routes for the starter home page, Google OAuth, Email 6-digit OTP, account management, account deletion, and sign-out."
  [ctx]
  (let [origin-check (post-origin-interceptor ctx)
        support (:email/reply-to ctx)
        asset-root (:ui/asset-root ctx)
        analytics-provider (:analytics/provider ctx)
        raw-routes
        (into
         #{["/" :get
            (fn [{:keys [auth-claims]}]
              (html-page 200 (users/home-page {:email (:email auth-claims)
                                               :ui-asset-root asset-root
                                               :analytics-provider analytics-provider})))
            :route-name ::home]

           ["/auth/sign-in" :get
            (fn [request] (sign-in-response ctx request))
            :route-name ::sign-in]

           ["/auth/sign-in" :head
            (fn [request] (assoc (sign-in-response ctx request) :body ""))
            :route-name ::sign-in-head]

           ["/auth/otp/send" :post
            [(body/body-params)
             (fn [{:keys [form-params] :as request}]
               (let [email (form-value form-params "email-address")
                     return-to (form-value form-params "return-to")
                     turnstile-token (form-value form-params "cf-turnstile-response")
                     existing-challenge (cookie-value request otp-cookie-name)
                     site-key (turnstile-site-key ctx)
                     result (users/start-email-otp! ctx email existing-challenge return-to
                                                    (assoc (request-network-opts request)
                                                           :turnstile-token turnstile-token))]
                 (if (:ok result)
                   (-> (auth-page 200 (users/verify-otp-page
                                       {:email (:email result)
                                        :return-to (:return-to result)
                                        :dev-code (:dev-code result)
                                        :ui-asset-root asset-root
                                        :turnstile-site-key site-key
                                        :support-email support
                                        :analytics-provider analytics-provider}))
                       (assoc-in [:cookies otp-cookie-name]
                                 (cookie ctx (:challenge-token result) users/otp-challenge-ttl-seconds)))
                   (case (:error result)
                     :rate-limited
                     (auth-page 429 (users/verify-otp-page
                                     {:email (:email result)
                                      :return-to (:return-to result)
                                      :error (:message result)
                                      :ui-asset-root asset-root
                                      :turnstile-site-key site-key
                                      :support-email support
                                      :analytics-provider analytics-provider}))

                     :signup-rate-limited
                     (auth-page 429 (users/sign-in-page
                                     {:email (:email result)
                                      :return-to (:return-to result)
                                      :error (:message result)
                                      :ui-asset-root asset-root
                                      :turnstile-site-key site-key
                                      :support-email support
                                      :analytics-provider analytics-provider}))

                     :deactivated
                     (auth-page 403 (users/sign-in-page
                                     {:email (:email result)
                                      :return-to (:return-to result)
                                      :error (:message result)
                                      :ui-asset-root asset-root
                                      :turnstile-site-key site-key
                                      :support-email support
                                      :analytics-provider analytics-provider}))

                     :invalid-email
                     (auth-page 400 (users/sign-in-page
                                     {:email email
                                      :return-to (:return-to result)
                                      :error (:message result)
                                      :ui-asset-root asset-root
                                      :turnstile-site-key site-key
                                      :support-email support
                                      :analytics-provider analytics-provider}))

                     (:invalid :disposable-email :turnstile-rejected)
                     (auth-page 400 (users/sign-in-page
                                     {:email (:email result)
                                      :return-to (:return-to result)
                                      :error (:message result)
                                      :ui-asset-root asset-root
                                      :turnstile-site-key site-key
                                      :support-email support
                                      :analytics-provider analytics-provider}))

                     (auth-page 503 (users/sign-in-page
                                     {:email (:email result)
                                      :return-to (:return-to result)
                                      :error (:message result)
                                      :ui-asset-root asset-root
                                      :turnstile-site-key site-key
                                      :support-email support
                                      :analytics-provider analytics-provider}))))))]
            :route-name ::otp-send]

           ["/auth/otp/verify" :get
            (fn [request]
              (if-let [challenge (users/verify-otp-challenge-token ctx (cookie-value request otp-cookie-name))]
                (auth-page 200 (users/verify-otp-page
                                {:email (:email challenge)
                                 :return-to (users/safe-return-to (:return-to challenge))
                                 :ui-asset-root asset-root
                                 :turnstile-site-key (turnstile-site-key ctx)
                                 :support-email support
                                 :analytics-provider analytics-provider}))
                (auth-redirect "/auth/sign-in")))
            :route-name ::otp-verify-page]

           ["/auth/otp/verify" :post
            [(body/body-params)
             (fn [{:keys [form-params] :as request}]
               (let [code (form-value form-params "code")
                     challenge-token (cookie-value request otp-cookie-name)
                     site-key (turnstile-site-key ctx)
                     result (users/verify-email-otp! ctx challenge-token code (request-network-opts request))]
                 (if (:ok result)
                   (-> (auth-redirect (:return-to result))
                       (assoc-in [:cookies session-cookie-name]
                                 (cookie ctx (:session-token result) users/session-ttl-seconds))
                       (assoc-in [:cookies otp-cookie-name] (cookie ctx "" 0)))
                   (case (:error result)
                     :invalid-code
                     (auth-page 400 (users/verify-otp-page
                                     {:email (:email result)
                                      :return-to (:return-to result)
                                      :error (:message result)
                                      :ui-asset-root asset-root
                                      :turnstile-site-key site-key
                                      :support-email support
                                      :analytics-provider analytics-provider}))

                     :rate-limited
                     (auth-page 429 (users/verify-otp-page
                                     {:email (:email result)
                                      :return-to (:return-to result)
                                      :error (:message result)
                                      :ui-asset-root asset-root
                                      :turnstile-site-key site-key
                                      :support-email support
                                      :analytics-provider analytics-provider}))

                     :signup-rate-limited
                     (-> (auth-page 429 (users/sign-in-page
                                         {:email (:email result)
                                          :return-to (:return-to result)
                                          :error (:message result)
                                          :ui-asset-root asset-root
                                          :turnstile-site-key site-key
                                          :support-email support
                                          :analytics-provider analytics-provider}))
                         (assoc-in [:cookies otp-cookie-name] (cookie ctx "" 0)))

                     :deactivated
                     (-> (auth-page 403 (users/sign-in-page
                                         {:email (:email result)
                                          :return-to (:return-to result)
                                          :error (:message result)
                                          :ui-asset-root asset-root
                                          :turnstile-site-key site-key
                                          :support-email support
                                          :analytics-provider analytics-provider}))
                         (assoc-in [:cookies otp-cookie-name] (cookie ctx "" 0)))

                     :unavailable
                     (auth-page 503 (users/verify-otp-page
                                     {:email (:email result)
                                      :return-to (:return-to result)
                                      :error (:message result)
                                      :ui-asset-root asset-root
                                      :turnstile-site-key site-key
                                      :support-email support
                                      :analytics-provider analytics-provider}))

                     (-> (auth-page 400 (users/sign-in-page
                                         {:return-to (:return-to result)
                                          :error (:message result)
                                          :ui-asset-root asset-root
                                          :turnstile-site-key site-key
                                          :support-email support
                                          :analytics-provider analytics-provider}))
                         (assoc-in [:cookies otp-cookie-name] (cookie ctx "" 0)))))))]
            :route-name ::otp-verify]

           ["/auth/oauth/google/start" :post
            [(body/body-params)
             (fn [{:keys [form-params] :as request}]
               (let [return-to (form-value form-params "return-to")
                     canonical-redirect (users/canonical-origin-redirect
                                         (:auth/origin ctx)
                                         (request-host request)
                                         return-to)]
                 (if canonical-redirect
                   (auth-redirect canonical-redirect)
                   (let [{:keys [redirect-url state-token]} (users/start-google-oauth ctx return-to)]
                     (-> (auth-redirect redirect-url)
                         (assoc-in [:cookies oauth-cookie-name]
                                   (cookie ctx state-token users/oauth-state-ttl-seconds)))))))]
            :route-name ::google-oauth-start]

           ["/auth/oauth/google/callback" :get
            (fn [request]
              (if (:auth-claims request)
                (let [destination (or (some->> (cookie-value request oauth-cookie-name)
                                               (users/verify-oauth-state-token ctx)
                                               :return-to
                                               users/safe-return-to)
                                      users/default-return-to)]
                  (-> (auth-redirect destination)
                      (assoc-in [:cookies oauth-cookie-name] (cookie ctx "" 0))))
                (let [state-token (cookie-value request oauth-cookie-name)
                      callback-token (query-value (:query-params request) "token")
                      result (users/complete-google-oauth! ctx state-token callback-token (request-network-opts request))]
                  (if (:ok result)
                    (-> (auth-redirect (:return-to result))
                        (assoc-in [:cookies session-cookie-name]
                                  (cookie ctx (:session-token result) users/session-ttl-seconds))
                        (assoc-in [:cookies oauth-cookie-name] (cookie ctx "" 0)))
                    (-> (auth-redirect (users/oauth-failure-redirect-url (:error result) (:return-to result)))
                        (assoc-in [:cookies oauth-cookie-name] (cookie ctx "" 0)))))))
            :route-name ::google-oauth-callback]

           ["/account" :get
            (fn [{:keys [auth-claims]}]
              (if auth-claims
                (auth-page 200 (users/account-page {:email (:email auth-claims)
                                                    :ui-asset-root asset-root
                                                    :support-email support
                                                    :analytics-provider analytics-provider}))
                (auth-redirect "/auth/sign-in?return-to=%2Faccount")))
            :route-name ::account]

           ["/auth/account/delete" :post
            [(body/body-params)
             (fn [{:keys [auth-claims form-params]}]
               (cond
                 (nil? auth-claims)
                 (auth-redirect "/auth/sign-in")

                 (not= "DELETE" (form-value form-params "confirm-delete"))
                 (auth-page 400 (users/account-page
                                 {:email (:email auth-claims)
                                  :ui-asset-root asset-root
                                  :support-email support
                                  :analytics-provider analytics-provider
                                  :error "Please confirm account deletion inside the confirmation dialog."}))

                 :else
                 (let [result (users/delete-account! (assoc ctx :auth-claims auth-claims))]
                   (if (:ok result)
                     (-> (auth-redirect "/auth/account-deleted")
                         (assoc-in [:cookies session-cookie-name] (cookie ctx "" 0))
                         (assoc-in [:cookies otp-cookie-name] (cookie ctx "" 0))
                         (assoc-in [:cookies oauth-cookie-name] (cookie ctx "" 0)))
                     (let [status (if (= :forbidden (:error result)) 403 503)]
                       (auth-page status (users/account-page
                                          {:email (:email auth-claims)
                                           :ui-asset-root asset-root
                                           :support-email support
                                           :analytics-provider analytics-provider
                                           :error (:message result)})))))))]
            :route-name ::account-delete]

           ["/auth/account-deleted" :get
            (fn [_] (auth-page 200 (users/account-deleted-page {:ui-asset-root asset-root
                                                                :support-email support
                                                                :analytics-provider analytics-provider})))
            :route-name ::account-deleted]

           ["/auth/logout" :post
            (fn [{:keys [auth-claims]}]
              (let [result (when auth-claims (users/logout! (assoc ctx :auth-claims auth-claims)))]
                (if (:cognitect.anomalies/category result)
                  (auth-page 503 "Sign-out could not be completed. Please try again.")
                  (-> (auth-redirect "/auth/sign-in?notice=signed-out")
                      (assoc-in [:cookies session-cookie-name] (cookie ctx "" 0))
                      (assoc-in [:cookies otp-cookie-name] (cookie ctx "" 0))
                      (assoc-in [:cookies oauth-cookie-name] (cookie ctx "" 0))))))
            :route-name ::logout]}
         (local-oauth-routes ctx))]
    (into #{}
          (map (fn [route]
                 (if (= :post (second route))
                   (update route 2
                           (fn [handlers]
                             (into [origin-check]
                                   (if (vector? handlers) handlers [handlers]))))
                   route)))
          raw-routes)))

(defn with-session
  "Attach authenticated user claims to every route and refresh rolling 30-day session cookies on activity."
  [ctx routes]
  (let [session {:name ::session
                 :enter (fn [request-context]
                          (if-let [claims (users/session ctx (get-in request-context [:request :cookies session-cookie-name :value]))]
                            (let [refresh-token (:refresh-token claims)
                                  clean-claims (dissoc claims :refresh-token)]
                              (cond-> (-> request-context
                                          (assoc-in [:request :auth-claims] clean-claims)
                                          (assoc-in [:grain/additional-context :auth-claims] clean-claims))
                                refresh-token (assoc ::refresh-token refresh-token)))
                            request-context))
                 :leave (fn [request-context]
                          (if-let [refresh-token (and (not (::origin-rejected? request-context))
                                                      (::refresh-token request-context))]
                            (if (contains? (get-in request-context [:response :cookies]) session-cookie-name)
                              request-context
                              (assoc-in request-context
                                        [:response :cookies session-cookie-name]
                                        (cookie ctx refresh-token users/session-ttl-seconds)))
                            request-context))}]
    (into #{} (map (fn [route]
                     (update route 2
                             (fn [handlers]
                               (into [middleware/cookies session]
                                     (if (vector? handlers) handlers [handlers]))))))
          routes)))
