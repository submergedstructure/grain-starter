(ns app.web-api.authentication-test
  (:require [ai.obney.grain.event-store-v3.interface :as events]
            [ai.obney.grain.periodic-task.interface :as periodic]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [config.core :as config]
            [app.auth-provider.interface :as auth-provider]
            [app.auth-provider-local.interface :as local-auth]
            [app.auth-provider-stytch.interface :as stytch-auth]
            [app.email.interface :as email]
            [app.email-mailpit.interface :as email-mailpit]
            [app.user-service.interface :as users]
            [app.web-api.auth-config :as auth-config]
            [app.web-api.core :as app])
  (:import [com.sun.net.httpserver HttpHandler HttpServer]
           [java.io BufferedReader InputStreamReader]
           [java.net InetSocketAddress Socket URI URLDecoder URLEncoder]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.security MessageDigest]
           [java.time Duration Instant]
           [java.util Base64]))

(defn- wait-until
  [pred timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (if-let [res (pred)]
        res
        (if (< (System/currentTimeMillis) deadline)
          (do (Thread/sleep 50) (recur))
          nil)))))

(defn- url-encode [value]
  (URLEncoder/encode (str value) StandardCharsets/UTF_8))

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

(defn- cookie-cleared? [set-cookies cookie-name]
  (boolean
   (some (fn [header]
           (let [lower (str/lower-case (str header))]
             (and (str/starts-with? header (str cookie-name "="))
                  (or (str/starts-with? header (str cookie-name "=;"))
                      (= header (str cookie-name "=")))
                  (str/includes? lower "max-age=0"))))
         set-cookies)))

(defn- pkce-challenge [code-verifier]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256")
                        (.getBytes ^String code-verifier StandardCharsets/UTF_8))]
    (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) digest)))

(defn- raw-http-req
  ([port method path host-header form]
   (raw-http-req port method path host-header form {}))
  ([port method path host-header form extra-headers]
   (with-open [socket (Socket. "127.0.0.1" (int port))]
     (.setSoTimeout socket 5000)
     (let [body-str (or form "")
           body-bytes (.getBytes body-str StandardCharsets/UTF_8)
           verb (case method
                  :post "POST"
                  :head "HEAD"
                  "GET")
           extra-lines (apply str (map (fn [[k v]] (str k ": " v "\r\n")) extra-headers))
           request-text (str verb " " path " HTTP/1.1\r\n"
                             "Host: " host-header "\r\n"
                             extra-lines
                             (when (= :post method)
                               (str "Content-Type: application/x-www-form-urlencoded\r\n"
                                    "Content-Length: " (alength body-bytes) "\r\n"))
                             "Connection: close\r\n"
                             "\r\n"
                             (when (= :post method) body-str))
           out (.getOutputStream socket)]
       (.write out (.getBytes request-text StandardCharsets/UTF_8))
       (.flush out)
       (let [reader (BufferedReader. (InputStreamReader. (.getInputStream socket) StandardCharsets/UTF_8))
             status-line (.readLine reader)
             status (some-> status-line (str/split #" ") second Integer/parseInt)
             headers (loop [acc {}]
                       (let [line (.readLine reader)]
                         (if (or (nil? line) (empty? line))
                           acc
                           (let [[k v] (str/split line #":\s*" 2)]
                             (recur (update acc (str/lower-case k) (fnil conj []) (or v "")))))))
             body (slurp reader)]
         {:status status
          :headers headers
          :location (first (get headers "location"))
          :cache-control (first (get headers "cache-control"))
          :content-type (first (get headers "content-type"))
          :x-robots-tag (first (get headers "x-robots-tag"))
          :set-cookies (vec (get headers "set-cookie" []))
          :body body})))))

(defn- complete-local-google-oauth [req email return-to jar]
  (let [start-res (req :post "/auth/oauth/google/start"
                       (str "return-to=" (url-encode (or return-to "/")))
                       (or jar {}))
        oauth-jar (:cookies start-res)
        local-url (:location start-res)
        challenge (second (re-find #"code_challenge=([^&]+)" (or local-url "")))
        submit (req :post "/auth/oauth/google/local"
                    (str "email-address=" (url-encode email)
                         "&code-challenge=" (url-encode (or challenge "")))
                    oauth-jar)
        cb-url (:location submit)
        cb (req :get cb-url nil oauth-jar)]
    {:start start-res
     :submit submit
     :callback-url cb-url
     :callback cb}))

(defn- form-body [params]
  (str/join "&" (map (fn [[k v]] (str (url-encode (name k)) "=" (url-encode v))) params)))

(defn- parse-set-cookies [response]
  (let [raw (vec (.allValues (.headers response) "set-cookie"))]
    {:raw raw
     :map (into {}
                (keep (fn [header]
                        (let [[pair] (str/split header #";" 2)
                              [k v] (str/split pair #"=" 2)]
                          (when (seq k)
                            [(str/trim k) (or v "")]))))
                raw)}))

(defn- merge-cookies [jar set-cookie-map]
  (reduce-kv (fn [acc k v]
               (if (str/blank? v)
                 (dissoc acc k)
                 (assoc acc k v)))
             jar
             set-cookie-map))

(defn- cookie-header [jar]
  (when (seq jar)
    (str/join "; " (map (fn [[k v]] (str k "=" v)) jar))))

(defn- http-req-with-headers [client origin method path form jar extra-headers]
  (let [builder (-> (HttpRequest/newBuilder (URI/create (str origin path)))
                    (.timeout (Duration/ofSeconds 10)))]
    (when-let [hdr (cookie-header jar)]
      (.header builder "Cookie" hdr))
    (doseq [[k v] extra-headers]
      (.header builder (str k) (str v)))
    (case method
      :post (do
              (.header builder "Content-Type" "application/x-www-form-urlencoded")
              (.POST builder (HttpRequest$BodyPublishers/ofString (or form ""))))
      :head (.method builder "HEAD" (HttpRequest$BodyPublishers/noBody))
      (.GET builder))
    (let [response (.send client (.build builder) (HttpResponse$BodyHandlers/ofString))
          cookies (parse-set-cookies response)
          headers (into {} (map (fn [[k vs]] [(str/lower-case k) (vec vs)])) (.map (.headers response)))]
      {:status (.statusCode response)
       :body (.body response)
       :headers headers
       :location (.orElse (.firstValue (.headers response) "location") nil)
       :cache-control (.orElse (.firstValue (.headers response) "cache-control") nil)
       :content-type (.orElse (.firstValue (.headers response) "content-type") nil)
       :x-robots-tag (.orElse (.firstValue (.headers response) "x-robots-tag") nil)
       :set-cookies (:raw cookies)
       :cookies (merge-cookies jar (:map cookies))})))

(defn- http-req [client origin method path form jar]
  (http-req-with-headers client origin method path form jar
                         (if (= :post method) {"Origin" origin} {})))

(deftest self-serve-otp-google-unification-rolling-sessions-deactivation-and-deletion
  (let [dir (.toFile (Files/createTempDirectory "app-self-serve-auth-" (make-array FileAttribute 0)))
        clock-sec (atom 1800000000)
        local-provider (local-auth/provider {:clock #(deref clock-sec)})
        cfg (config/load-env {:webserver/http-port 0
                              :webserver/http-host "127.0.0.1"
                              :env "dev"
                              :nrepl-port nil
                              :auth/public-origin "http://127.0.0.1:8080"
                              :auth/signing-secret (str (random-uuid))
                              :auth/provider local-provider
                              :event-store-conn/type :sqlite
                              :event-store-conn/database-file (str (io/file dir "events.sqlite"))})
        client (-> (HttpClient/newBuilder)
                   (.followRedirects HttpClient$Redirect/NEVER)
                   .build)]
    (try
      (let [system (app/start cfg)
            ctx (::app/context system)
            jetty (get-in system [::app/http :ai.obney.grain.webserver.core/server :io.pedestal.http/server])
            origin (str "http://127.0.0.1:" (.getLocalPort (first (.getConnectors jetty))))
            req (fn [method path form jar] (http-req client origin method path form jar))]
        (try
          (testing "legacy magic-link routes are retired and root serves starter home page while signed out"
            (let [signed-out-home (req :get "/" nil {})]
              (is (= 200 (:status signed-out-home)))
              (is (nil? (:location signed-out-home)))
              (is (str/includes? (:body signed-out-home) "Grain Starter")))
            (is (= 404 (:status (req :get "/auth/magic-link" nil {}))))
            (is (= 404 (:status (req :get "/auth/verify?jwt=invalid" nil {}))))
            (is (= 404 (:status (req :post "/auth/password" "" {})))))

          (testing "self-serve Email 6-digit OTP creates account, enforces invalid/throttle rules, sets 30-day cookie, emits X-Robots-Tag, and returns to originating page"
            (let [sign-in (req :get "/auth/sign-in?return-to=%2Faccount" nil {})]
              (is (= 200 (:status sign-in)))
              (is (= "noindex, nofollow" (:x-robots-tag sign-in)))
              (is (str/includes? (:body sign-in) "Continue with Google"))
              (is (str/includes? (:body sign-in) "Send 6-digit code")))

            (let [send-res (req :post "/auth/otp/send"
                                (form-body {:email-address "  User@Example.org "
                                            :return-to "/account"})
                                {})
                  jar (:cookies send-res)
                  code (:code (local-auth/latest-otp-for-email local-provider "user@example.org"))]
              (is (= 200 (:status send-res)))
              (is (= "noindex, nofollow" (:x-robots-tag send-res)))
              (is (re-matches #"\d{6}" code))
              (is (str/includes? (:body send-res) code) "Dev mode shows code in UI")

              (let [throttled (req :post "/auth/otp/send"
                                   (form-body {:email-address "user@example.org"
                                               :return-to "/"})
                                   jar)]
                (is (= 429 (:status throttled))))

              (let [bad-code (req :post "/auth/otp/verify" (form-body {:code "000000"}) jar)]
                (is (= 400 (:status bad-code)))
                (is (str/includes? (:body bad-code) "invalid or expired")))

              (let [ok (req :post "/auth/otp/verify" (form-body {:code code}) jar)
                    session-cookie (first (filter #(str/starts-with? % "auth-token=") (:set-cookies ok)))
                    auth-jar (:cookies ok)]
                (is (= 303 (:status ok)))
                (is (= "/account" (:location ok)))
                (is (some? session-cookie))
                (is (str/includes? (str/lower-case session-cookie) "httponly"))
                (is (str/includes? session-cookie "Max-Age=2592000"))

                (let [signed-in-home (req :get "/" nil auth-jar)]
                  (is (= 200 (:status signed-in-home)))
                  (is (str/includes? (:body signed-in-home) "user@example.org"))
                  (is (str/includes? (:body signed-in-home) "href=\"/account\"")))

                (let [acct-page (req :get "/account" nil auth-jar)]
                  (is (= 200 (:status acct-page)))
                  (is (= "noindex, nofollow" (:x-robots-tag acct-page)))
                  (is (str/includes? (:body acct-page) "user@example.org"))
                  (is (str/includes? (:body acct-page) "Delete Account")))

                (let [first-user-id (:user-id (users/account ctx "user@example.org"))]
                  (is (uuid? first-user-id))

                  (testing "Google OAuth with the same verified email unifies into the exact same Account and enforces PKCE"
                    (let [missing-cookie-cb (req :get "/auth/oauth/google/callback?token=fake" nil {})
                          missing-uri (when (:location missing-cookie-cb) (URI/create (:location missing-cookie-cb)))
                          missing-params (when missing-uri (parse-query-map (.getRawQuery missing-uri)))
                          sign-in-after (when (:location missing-cookie-cb)
                                          (req :get (:location missing-cookie-cb) nil {}))]
                      (is (= 303 (:status missing-cookie-cb)))
                      (is (cookie-cleared? (:set-cookies missing-cookie-cb) "auth-oauth"))
                      (is (= "/auth/sign-in" (some-> missing-uri .getPath)))
                      (is (= "oauth-invalid" (get missing-params "error")))
                      (is (= 200 (:status sign-in-after)))
                      (is (str/includes? (or (:body sign-in-after) "") "Google sign-in could not be verified. Please try again.")))
                    (let [start-res (req :post "/auth/oauth/google/start"
                                         (form-body {:return-to "https://evil.example/phish"})
                                         {})
                          oauth-jar (:cookies start-res)
                          local-url (:location start-res)
                          local-page (req :get local-url nil oauth-jar)
                          challenge (second (re-find #"code_challenge=([^&]+)" local-url))]
                      (is (= 303 (:status start-res)))
                      (is (str/starts-with? local-url "/auth/oauth/google/local?"))
                      (is (not (str/includes? local-url "state=")))
                      (is (= 200 (:status local-page)))
                      (is (not (str/includes? (:body local-page) "name=\"state\"")))
                      (let [submit (req :post "/auth/oauth/google/local"
                                        (form-body {:email-address "USER@example.org"
                                                    :code-challenge challenge})
                                        oauth-jar)
                            cb (req :get (:location submit) nil oauth-jar)]
                        (is (= 303 (:status cb)))
                        (is (= "/" (:location cb)) "Unsafe external return-to falls back to /")
                        (is (= first-user-id (:user-id (users/account ctx "user@example.org"))))

                        (testing "rolling 30-day session refreshes on authenticated activity after 24 hours"
                          (let [token (get (:cookies cb) "auth-token")
                                claims-now (users/session ctx token)
                                claims-later (users/session (assoc ctx :auth/now-sec (+ (long (/ (System/currentTimeMillis) 1000)) (* 2 86400))) token)]
                            (is (some? claims-now))
                            (is (nil? (:refresh-token claims-now)))
                            (is (some? (:refresh-token claims-later)))))

                        (testing "explicit sign-out revokes all earlier sessions immediately"
                          (let [logout-res (req :post "/auth/logout" "" (:cookies cb))]
                            (is (= 303 (:status logout-res)))
                            (is (= "/auth/sign-in?notice=signed-out" (:location logout-res)))
                            (is (= 303 (:status (req :get "/account" nil (:cookies cb)))))
                            (is (= 303 (:status (req :get "/account" nil auth-jar)))))))))))))

          (testing "self-serve Account deletion commits locally even when provider is down, revokes sessions, completes external deletion on retry once provider recovers, and allows clean brand-new re-signup"
            (let [send-res (req :post "/auth/otp/send"
                                (form-body {:email-address "delete-me@example.org" :return-to "/"})
                                {})
                  code (:code (local-auth/latest-otp-for-email local-provider "delete-me@example.org"))
                  login-res (req :post "/auth/otp/verify" (form-body {:code code}) (:cookies send-res))
                  jar (:cookies login-res)
                  acct (users/account ctx "delete-me@example.org")
                  old-uid (:user-id acct)
                  old-provider-uid (:provider-user-id acct)]
              (is (uuid? old-uid))
              (is (string? old-provider-uid))

              (is (= 400 (:status (req :post "/auth/account/delete" (form-body {:confirm-delete "NO"}) jar)))
                  "Deletion requires explicit confirmation")

              (local-auth/set-fail-delete! local-provider true)
              (let [deleted (req :post "/auth/account/delete" (form-body {:confirm-delete "DELETE"}) jar)]
                (is (= 303 (:status deleted))
                    "Local Account deletion must commit immediately even while AuthProvider is down")
                (is (= "/auth/account-deleted" (:location deleted)))
                (is (= 200 (:status (req :get "/auth/account-deleted" nil {}))))
                (is (= "noindex, nofollow" (:x-robots-tag (req :get "/auth/account-deleted" nil {}))))
                (is (= 303 (:status (req :get "/account" nil jar))) "Old cookie stops authenticating immediately")
                (is (not (some #{old-provider-uid} (local-auth/deleted-user-ids local-provider)))
                    "External provider user remains pending while AuthProvider delete is failing")

                (local-auth/set-fail-delete! local-provider false)
                (let [tick-handler (get-in @periodic/periodic-trigger-registry*
                                           [:user/retry-external-identity-deletions-tick :handler-fn])
                      tick-res (tick-handler (:tenant-id ctx) (.plusSeconds (Instant/now) 300))]
                  (events/append (:event-store ctx)
                                 {:tenant-id (:tenant-id ctx)
                                  :events (:result/events tick-res)
                                  :cas (:result/cas tick-res)}))
                (is (wait-until
                     #(some #{old-provider-uid} (local-auth/deleted-user-ids local-provider))
                     8000)
                    "Post-commit external identity deletion automation completes via periodic retry once AuthProvider recovers")

                (let [re-send (req :post "/auth/otp/send"
                                   (form-body {:email-address "delete-me@example.org" :return-to "/"})
                                   {})
                      re-code (:code (local-auth/latest-otp-for-email local-provider "delete-me@example.org"))
                      re-login (req :post "/auth/otp/verify" (form-body {:code re-code}) (:cookies re-send))
                      new-acct (users/account ctx "delete-me@example.org")]
                  (is (= 303 (:status re-login)))
                  (is (true? (:active new-acct)))
                  (is (false? (:deleted new-acct)))
                  (is (not= old-uid (:user-id new-acct)) "Re-signup creates a brand-new Account identity")))))

          (testing "operator deactivation immediately invalidates active sessions and blocks future OTP and OAuth sign-in"
            (let [send-res (req :post "/auth/otp/send"
                                (form-body {:email-address "blocked@example.org" :return-to "/"})
                                {})
                  code (:code (local-auth/latest-otp-for-email local-provider "blocked@example.org"))
                  login-res (req :post "/auth/otp/verify" (form-body {:code code}) (:cookies send-res))
                  jar (:cookies login-res)]
              (is (= 200 (:status (req :get "/account" nil jar))))
              (users/deactivate! ctx "blocked@example.org")
              (is (= 303 (:status (req :get "/account" nil jar)))
                  "Deactivated account's active session stops authenticating immediately")
              (is (= 403 (:status (req :post "/auth/otp/send"
                                       (form-body {:email-address "blocked@example.org" :return-to "/"})
                                       {}))))
              (let [start-res (req :post "/auth/oauth/google/start" (form-body {:return-to "/"}) {})
                    oauth-jar (:cookies start-res)
                    challenge (second (re-find #"code_challenge=([^&]+)" (:location start-res)))
                    submit (req :post "/auth/oauth/google/local"
                                (form-body {:email-address "blocked@example.org" :code-challenge challenge})
                                oauth-jar)
                    cb (req :get (:location submit) nil oauth-jar)
                    cb-uri (when (:location cb) (URI/create (:location cb)))
                    cb-params (when cb-uri (parse-query-map (.getRawQuery cb-uri)))
                    sign-in-after (when (:location cb) (req :get (:location cb) nil {}))]
                (is (= 303 (:status cb)))
                (is (cookie-cleared? (:set-cookies cb) "auth-oauth"))
                (is (nil? (get (:cookies cb) "auth-token")))
                (is (= "/auth/sign-in" (some-> cb-uri .getPath)))
                (is (= "account-deactivated" (get cb-params "error")))
                (is (= 200 (:status sign-in-after)))
                (is (str/includes? (or (:body sign-in-after) "") "This account has been deactivated and cannot sign in.")))))

          (finally (app/stop system))))
      (finally (doseq [file (reverse (file-seq dir))] (io/delete-file file))))))

;; --- Logout Re-login Replay PRG and Canonical Host ---

(deftest google-oauth-logout-relogin-replay-prg-and-canonical-host
  (let [dir (.toFile (Files/createTempDirectory "app-oauth-relogin-" (make-array FileAttribute 0)))
        clock-sec (atom 1800000000)
        local-provider (local-auth/provider {:clock #(deref clock-sec)})
        cfg (config/load-env {:webserver/http-port 0
                              :webserver/http-host "127.0.0.1"
                              :env "dev"
                              :nrepl-port nil
                              :auth/public-origin "http://127.0.0.1:8080"
                              :auth/signing-secret (str (random-uuid))
                              :auth/provider local-provider
                              :event-store-conn/type :sqlite
                              :event-store-conn/database-file (str (io/file dir "events.sqlite"))})
        client (-> (HttpClient/newBuilder)
                   (.followRedirects HttpClient$Redirect/NEVER)
                   .build)]
    (try
      (let [system (app/start cfg)
            ctx (::app/context system)
            jetty (get-in system [::app/http :ai.obney.grain.webserver.core/server :io.pedestal.http/server])
            port (.getLocalPort (first (.getConnectors jetty)))
            origin (str "http://127.0.0.1:" port)
            req (fn [method path form jar] (http-req client origin method path form jar))]
        (try
          (testing "Google OAuth sign-in -> logout clears all auth cookies -> Google OAuth re-login succeeds"
            (let [first-login (complete-local-google-oauth req "relogin-google@example.org" "/" {})
                  first-cb (:callback first-login)
                  first-jar (:cookies first-cb)
                  first-uid (:user-id (users/account ctx "relogin-google@example.org"))]
              (is (= 303 (:status first-cb)))
              (is (= "/" (:location first-cb)))
              (is (= 200 (:status (req :get "/account" nil first-jar))))
              (is (uuid? first-uid))

              (let [dirty-jar (assoc first-jar
                                     "auth-oauth" "stale-oauth-cookie"
                                     "auth-otp" "stale-otp-cookie")
                    logout-res (req :post "/auth/logout" "" dirty-jar)
                    post-logout-jar (:cookies logout-res)
                    signed-out-page (when (:location logout-res)
                                      (req :get (:location logout-res) nil post-logout-jar))]
                (is (= 303 (:status logout-res)))
                (is (= "/auth/sign-in?notice=signed-out" (:location logout-res)))
                (is (= 200 (:status signed-out-page)))
                (is (str/includes? (or (:body signed-out-page) "") "id=\"auth-notice-banner\""))
                (is (str/includes? (or (:body signed-out-page) "") "You have been signed out."))
                (is (cookie-cleared? (:set-cookies logout-res) "auth-token"))
                (is (cookie-cleared? (:set-cookies logout-res) "auth-oauth"))
                (is (cookie-cleared? (:set-cookies logout-res) "auth-otp"))
                (is (= 303 (:status (req :get "/account" nil first-jar))))

                (let [second-login (complete-local-google-oauth req "relogin-google@example.org" "/" post-logout-jar)
                      second-cb (:callback second-login)
                      second-jar (:cookies second-cb)
                      acct-res (req :get "/account" nil second-jar)]
                  (is (= 303 (:status second-cb)))
                  (is (= "/" (:location second-cb)))
                  (is (= 200 (:status acct-res)))
                  (is (str/includes? (:body acct-res) "relogin-google@example.org"))
                  (is (= first-uid (:user-id (users/account ctx "relogin-google@example.org"))))))))

          (testing "already-authenticated revisit or replay of consumed Google OAuth callback redirects 303 cleanly to / and clears auth-oauth"
            (let [login (complete-local-google-oauth req "replay-user@example.org" "/" {})
                  authed-jar (:cookies (:callback login))
                  replayed (req :get (:callback-url login) nil (assoc authed-jar "auth-oauth" "stale-state-token"))]
              (is (= 303 (:status replayed)))
              (is (= "/" (:location replayed)))
              (is (cookie-cleared? (:set-cookies replayed) "auth-oauth"))
              (is (= 200 (:status (req :get "/account" nil authed-jar))))))

          (testing "failed callback with valid state cookie clears auth-oauth and PRG-redirects to /auth/sign-in preserving safe return-to"
            (let [start-res (req :post "/auth/oauth/google/start"
                                 (form-body {:return-to "/dashboard?tab=overview"})
                                 {})
                  failed-cb (req :get "/auth/oauth/google/callback?token=bogus-callback-token" nil (:cookies start-res))
                  cb-uri (when (:location failed-cb) (URI/create (:location failed-cb)))
                  cb-params (when cb-uri (parse-query-map (.getRawQuery cb-uri)))
                  sign-in-page (when (:location failed-cb) (req :get (:location failed-cb) nil {}))]
              (is (= 303 (:status failed-cb)))
              (is (cookie-cleared? (:set-cookies failed-cb) "auth-oauth"))
              (is (= "/auth/sign-in" (some-> cb-uri .getPath)))
              (is (= "oauth-invalid" (get cb-params "error")))
              (is (= "/dashboard?tab=overview" (get cb-params "return-to")))
              (is (= 200 (:status sign-in-page)))
              (is (str/includes? (or (:body sign-in-page) "") "Google sign-in could not be verified. Please try again."))
              (is (str/includes? (or (:body sign-in-page) "") "value=\"/dashboard?tab=overview\""))))

          (testing "/auth/sign-in ignores spoofed arbitrary error and notice query parameters"
            (doseq [path ["/auth/sign-in?error=Your+account+is+compromised+call+555-0199"
                          "/auth/sign-in?error=%3Cscript%3Ealert(1)%3C%2Fscript%3E"]]
              (let [resp (req :get path nil {})]
                (is (= 200 (:status resp)) path)
                (is (not (str/includes? (:body resp) "id=\"auth-error-banner\"")) path)
                (is (not (str/includes? (:body resp) "compromised")) path)
                (is (not (str/includes? (:body resp) "alert(1)")) path)))
            (doseq [path ["/auth/sign-in?notice=Please+call+555-0199+immediately"
                          "/auth/sign-in?notice=%3Cscript%3Ealert(1)%3C%2Fscript%3E"]]
              (let [resp (req :get path nil {})]
                (is (= 200 (:status resp)) path)
                (is (not (str/includes? (:body resp) "id=\"auth-notice-banner\"")) path)
                (is (not (str/includes? (:body resp) "555-0199")) path)
                (is (not (str/includes? (:body resp) "alert(1)")) path))))

          (testing "HEAD /auth/sign-in returns matching 200/303 status and headers with empty body"
            (let [signed-out-head (req :head "/auth/sign-in" nil {})
                  authed (complete-local-google-oauth req "head-probe@example.org" "/" {})
                  signed-in-head (req :head "/auth/sign-in?return-to=%2Faccount"
                                      nil (:cookies (:callback authed)))
                  non-canonical-head (raw-http-req port :head
                                                   "/auth/sign-in?return-to=%2Faccount"
                                                   "localhost:8080" nil)]
              (is (= 200 (:status signed-out-head)))
              (is (= "no-store" (:cache-control signed-out-head)))
              (is (= "noindex, nofollow" (:x-robots-tag signed-out-head)))
              (is (str/starts-with? (or (:content-type signed-out-head) "") "text/html"))
              (is (= "" (:body signed-out-head)))

              (is (= 303 (:status signed-in-head)))
              (is (= "/account" (:location signed-in-head)))
              (is (= "no-store" (:cache-control signed-in-head)))
              (is (= "" (:body signed-in-head)))

              (is (= 303 (:status non-canonical-head)))
              (is (= "http://127.0.0.1:8080/auth/sign-in?return-to=%2Faccount"
                     (:location non-canonical-head)))
              (is (= "no-store" (:cache-control non-canonical-head)))
              (is (= "" (:body non-canonical-head)))))

          (testing "non-canonical Host redirects /auth/sign-in and /auth/oauth/google/start to canonical origin /auth/sign-in preserving safe return-to"
            (let [canonical-ephemeral (raw-http-req port :get "/auth/sign-in" (str "127.0.0.1:" port) nil)
                  localhost-sign-in (raw-http-req port :get "/auth/sign-in?return-to=%2Faccount"
                                                  "localhost:8080" nil)
                  localhost-uri (when (:location localhost-sign-in) (URI/create (:location localhost-sign-in)))
                  fly-evil-return (raw-http-req port :get "/auth/sign-in?return-to=https%3A%2F%2Fevil.example%2Fphish"
                                                "my-app.fly.dev" nil)
                  fly-start-cross-origin (raw-http-req port :post "/auth/oauth/google/start"
                                                       "my-app.fly.dev"
                                                       (form-body {:return-to "/account"})
                                                       {"Origin" "https://my-app.fly.dev"})
                  fly-start (raw-http-req port :post "/auth/oauth/google/start"
                                          "my-app.fly.dev"
                                          (form-body {:return-to "/account"})
                                          {"Origin" "http://127.0.0.1:8080"})
                  fly-start-uri (when (:location fly-start) (URI/create (:location fly-start)))]
              (is (= 200 (:status canonical-ephemeral)))

              (is (= 303 (:status localhost-sign-in)))
              (is (= "http" (some-> localhost-uri .getScheme)))
              (is (= "127.0.0.1" (some-> localhost-uri .getHost)))
              (is (= 8080 (some-> localhost-uri .getPort)))
              (is (= "/auth/sign-in" (some-> localhost-uri .getPath)))
              (is (= "/account"
                     (get (parse-query-map (some-> localhost-uri .getRawQuery)) "return-to")))

              (is (= 303 (:status fly-evil-return)))
              (is (= "http://127.0.0.1:8080/auth/sign-in" (:location fly-evil-return)))

              (is (= 403 (:status fly-start-cross-origin)))
              (is (not (some #(str/starts-with? % "auth-oauth=") (:set-cookies fly-start-cross-origin))))

              (is (= 303 (:status fly-start)))
              (is (= "http" (some-> fly-start-uri .getScheme)))
              (is (= "127.0.0.1" (some-> fly-start-uri .getHost)))
              (is (= 8080 (some-> fly-start-uri .getPort)))
              (is (= "/auth/sign-in" (some-> fly-start-uri .getPath)))
              (is (= "/account"
                     (get (parse-query-map (some-> fly-start-uri .getRawQuery)) "return-to")))
              (is (not (some #(str/starts-with? % "auth-oauth=") (:set-cookies fly-start)))
                  "Must not set auth-oauth cookie on non-canonical host")))

          (testing "Google sign-in double-submit guard script asset is served over HTTP"
            (let [asset (req :get "/assets/auth-sign-in.js" nil {})]
              (is (= 200 (:status asset)))
              (is (str/includes? (:body asset) "__grainAuthSignInInitialized"))
              (is (str/includes? (:body asset) "google-oauth-form"))
              (is (str/includes? (:body asset) "pageshow"))))

          (finally (app/stop system))))
      (finally (doseq [file (reverse (file-seq dir))] (io/delete-file file))))))

(deftest stytch-provider-substitution-through-http-consumer
  (let [dir (.toFile (Files/createTempDirectory "app-stytch-sub-" (make-array FileAttribute 0)))
        stub-server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        deleted-ids (atom [])
        oauth-tokens (atom {})
        oauth-outage? (atom false)
        oauth-requests (atom [])
        write-json (fn [exchange status payload]
                     (let [bytes (.getBytes (json/write-str payload) StandardCharsets/UTF_8)]
                       (.add (.getResponseHeaders exchange) "Content-Type" "application/json")
                       (.sendResponseHeaders exchange status (alength bytes))
                       (with-open [out (.getResponseBody exchange)]
                         (.write out bytes))))]
    (.createContext
     stub-server "/"
     (reify HttpHandler
       (handle [_ exchange]
         (with-open [exchange exchange]
           (let [path (.getPath (.getRequestURI exchange))
                 raw (slurp (.getRequestBody exchange))
                 body (when (seq raw) (json/read-str raw :key-fn keyword))]
             (cond
               (= path "/v1/otps/email/login_or_create")
               (write-json exchange 200 {:email_id "stytch-email-1" :user_id "stytch-user-1"})

               (= path "/v1/otps/authenticate")
               (if (= "654321" (:code body))
                 (write-json exchange 200
                             {:user_id "stytch-user-1"
                              :user {:user_id "stytch-user-1"
                                     :emails [{:email_id "stytch-email-1"
                                               :email "stytch-user@example.org"
                                               :verified true}]}})
                 (write-json exchange 401 {:error_message "invalid"}))

               (= path "/v1/oauth/authenticate")
               (do
                 (swap! oauth-requests conj body)
                 (if @oauth-outage?
                   (write-json exchange 503 {:error_type "service_unavailable"
                                             :error_message "Stytch outage"
                                             :request_id "req-outage-503"})
                   (let [tok (:token body)
                         verifier (:code_verifier body)
                         entry (get @oauth-tokens tok)]
                     (if (and entry
                              (not (:used entry))
                              (string? verifier)
                              (= (:code-challenge entry) (pkce-challenge verifier)))
                       (do
                         (swap! oauth-tokens assoc-in [tok :used] true)
                         (write-json exchange 200
                                     {:user_id "stytch-user-1"
                                      :user {:user_id "stytch-user-1"
                                             :emails [{:email_id "stytch-email-1"
                                                       :email (:email entry)
                                                       :verified true}]}}))
                       (write-json exchange 400 {:error_type "oauth_token_not_found"
                                                 :error_message "Invalid or consumed OAuth token"
                                                 :request_id "req-oauth-400"})))))

               (str/starts-with? path "/v1/users/")
               (do
                 (swap! deleted-ids conj (subs path (count "/v1/users/")))
                 (write-json exchange 200 {:user_id "stytch-user-1"}))

               :else
               (write-json exchange 404 {})))))))
    (.start stub-server)
    (try
      (let [stytch-base (str "http://127.0.0.1:" (.getPort (.getAddress stub-server)))
            cfg (config/load-env {:webserver/http-port 0
                                  :webserver/http-host "127.0.0.1"
                                  :env "dev"
                                  :nrepl-port nil
                                  :auth/public-origin "http://127.0.0.1:8080"
                                  :auth/signing-secret (str (random-uuid))
                                  :auth/provider :stytch
                                  :stytch/project-id "project-test-1"
                                  :stytch/secret "secret-test-1"
                                  :stytch/public-token "public-token-test-1"
                                  :stytch/base-url stytch-base
                                  :event-store-conn/type :sqlite
                                  :event-store-conn/database-file (str (io/file dir "events.sqlite"))})
            system (app/start cfg)
            ctx (::app/context system)
            jetty (get-in system [::app/http :ai.obney.grain.webserver.core/server :io.pedestal.http/server])
            origin (str "http://127.0.0.1:" (.getLocalPort (first (.getConnectors jetty))))
            client (-> (HttpClient/newBuilder) (.followRedirects HttpClient$Redirect/NEVER) .build)
            req (fn [method path form jar] (http-req client origin method path form jar))
            stytch-google-login! (fn [email return-to jar]
                                   (let [start-res (req :post "/auth/oauth/google/start"
                                                        (form-body {:return-to return-to})
                                                        jar)
                                         start-uri (URI/create (:location start-res))
                                         challenge (get (parse-query-map (.getRawQuery start-uri)) "code_challenge")
                                         tok (str "stytch-oauth-tok-" (random-uuid))]
                                     (swap! oauth-tokens assoc tok {:email email
                                                                    :code-challenge challenge
                                                                    :used false})
                                     (let [cb (req :get (str "/auth/oauth/google/callback?token="
                                                             (url-encode tok)
                                                             "&stytch_token_type=oauth")
                                                   nil
                                                   (:cookies start-res))]
                                       {:start start-res
                                        :callback cb})))]
        (try
          (is (= 404 (:status (req :get "/auth/oauth/google/local" nil {})))
              "Local OAuth simulator route is absent when Stytch provider is configured")

          (testing "Google OAuth start -> callback -> logout -> Google OAuth re-login succeeds against Stytch stub with PKCE"
            (let [first-login (stytch-google-login! "stytch-user@example.org" "/" {})
                  first-start-uri (URI/create (:location (:start first-login)))
                  first-start-params (parse-query-map (.getRawQuery first-start-uri))
                  first-cb (:callback first-login)
                  first-jar (:cookies first-cb)
                  first-uid (:user-id (users/account ctx "stytch-user@example.org"))]
              (is (= 303 (:status (:start first-login))))
              (is (str/starts-with? (:location (:start first-login))
                                    (str stytch-base "/v1/public/oauth/google/start?")))
              (is (= "select_account" (get first-start-params "provider_prompt")))
              (is (seq (get first-start-params "code_challenge")))
              (is (not (contains? first-start-params "state")))
              (is (= 303 (:status first-cb)))
              (is (= "/" (:location first-cb)))
              (is (cookie-cleared? (:set-cookies first-cb) "auth-oauth"))
              (is (= 200 (:status (req :get "/account" nil first-jar))))
              (is (uuid? first-uid))

              (let [logout-res (req :post "/auth/logout" "" (assoc first-jar "auth-oauth" "stale-oauth" "auth-otp" "stale-otp"))
                    second-login (stytch-google-login! "stytch-user@example.org" "/" (:cookies logout-res))
                    second-cb (:callback second-login)
                    second-jar (:cookies second-cb)]
                (is (= 303 (:status logout-res)))
                (is (= "/auth/sign-in?notice=signed-out" (:location logout-res)))
                (is (cookie-cleared? (:set-cookies logout-res) "auth-token"))
                (is (cookie-cleared? (:set-cookies logout-res) "auth-oauth"))
                (is (cookie-cleared? (:set-cookies logout-res) "auth-otp"))
                (is (= 303 (:status second-cb)))
                (is (= "/" (:location second-cb)))
                (is (= 200 (:status (req :get "/account" nil second-jar))))
                (is (= first-uid (:user-id (users/account ctx "stytch-user@example.org"))))
                (is (= 2 (count @oauth-requests))))))

          (testing "Stytch 503 outage on OAuth callback clears auth-oauth and PRG-redirects to /auth/sign-in preserving safe return-to"
            (reset! oauth-outage? true)
            (try
              (let [outage (stytch-google-login! "stytch-user@example.org" "/dashboard?tab=overview" {})
                    cb (:callback outage)
                    cb-uri (when (:location cb) (URI/create (:location cb)))
                    cb-params (when cb-uri (parse-query-map (.getRawQuery cb-uri)))
                    sign-in-page (when (:location cb) (req :get (:location cb) nil {}))]
                (is (= 303 (:status cb)))
                (is (cookie-cleared? (:set-cookies cb) "auth-oauth"))
                (is (= "/auth/sign-in" (some-> cb-uri .getPath)))
                (is (= "auth-unavailable" (get cb-params "error")))
                (is (= "/dashboard?tab=overview" (get cb-params "return-to")))
                (is (= 200 (:status sign-in-page)))
                (is (str/includes? (or (:body sign-in-page) "") "Sign-in is temporarily unavailable. Please try again.")))
              (finally
                (reset! oauth-outage? false))))

          (let [send-res (req :post "/auth/otp/send"
                              (form-body {:email-address "stytch-user@example.org" :return-to "/"})
                              {})
                verify-res (req :post "/auth/otp/verify"
                                (form-body {:code "654321"})
                                (:cookies send-res))
                del-res (req :post "/auth/account/delete"
                             (form-body {:confirm-delete "DELETE"})
                             (:cookies verify-res))]
            (is (= 200 (:status send-res)))
            (is (not (str/includes? (:body send-res) "Local development mode code")))
            (is (= 303 (:status verify-res)))
            (is (= "/" (:location verify-res)))
            (is (= 303 (:status del-res)))
            (is (= "/auth/account-deleted" (:location del-res)))
            (is (wait-until #(= ["stytch-user-1"] @deleted-ids) 5000)
                "Post-commit external identity deletion automation deletes the Stytch user asynchronously"))
          (finally (app/stop system))))
      (finally
        (.stop stub-server 0)
        (doseq [file (reverse (file-seq dir))] (io/delete-file file))))))

(deftest development-and-production-auth-and-email-configuration
  (let [dev (config/load-env {:env "dev" :auth/provider nil :email/provider nil})]
    (let [resolved (auth-config/settings dev)]
      (is (auth-provider/provider? (:auth/provider resolved)))
      (is (= :local (auth-provider/provider-kind (:auth/provider resolved))))
      (is (nil? (:email/sender resolved)) "Zero-Docker dev default needs no Mailpit or cloud email sender"))
    (let [with-mailpit (auth-config/settings (assoc dev :email/provider "mailpit"))]
      (is (= :local (auth-provider/provider-kind (:auth/provider with-mailpit))))
      (is (email/sender? (:email/sender with-mailpit)))
      (is (= :mailpit (email/sender-kind (:email/sender with-mailpit))))))

  (let [prod-base {:env "production"
                   :auth/public-origin "https://app.example.org"
                   :auth/signing-secret (str (random-uuid))
                   :stytch/project-id "project-live-123"
                   :stytch/secret "secret-live-123"
                   :stytch/public-token "public-token-live-123"
                   :stytch/base-url "https://api.stytch.com"}]
    (let [resolved (auth-config/settings prod-base)]
      (is (true? (:auth/secure-cookie? resolved)))
      (is (false? (:auth/dev? resolved)))
      (is (= :stytch (auth-provider/provider-kind (:auth/provider resolved))))
      (is (nil? (:email/sender resolved))))

    (let [with-ses (auth-config/settings (assoc prod-base
                                                :email/provider :ses
                                                :email/from "Grain Starter <auth@example.org>"
                                                :email/region "us-east-1"))]
      (is (email/sender? (:email/sender with-ses)))
      (is (= :ses (email/sender-kind (:email/sender with-ses)))))

    (let [custom-stytch (stytch-auth/provider {:project-id "p" :secret "s" :public-token "t"
                                               :base-url "https://api.stytch.com"})]
      (is (identical? custom-stytch
                      (:auth/provider (auth-config/settings (assoc prod-base :auth/provider custom-stytch))))))

    (doseq [invalid [(dissoc prod-base :auth/signing-secret)
                     (dissoc prod-base :stytch/project-id)
                     (dissoc prod-base :stytch/secret)
                     (dissoc prod-base :stytch/public-token)
                     (assoc prod-base :auth/provider :local)
                     (assoc prod-base :auth/provider "local")
                     (assoc prod-base :auth/provider (local-auth/provider))
                     (assoc prod-base :auth/provider "typo")
                     (assoc prod-base :auth/provider identity)
                     (assoc prod-base :email/provider :mailpit)
                     (assoc prod-base :email/provider (email-mailpit/sender {:url "http://127.0.0.1:8025" :from "a@b.c"}))
                     (assoc prod-base :email/provider :ses :email/from nil)
                     (assoc prod-base :email/provider "typo")
                     (assoc prod-base :auth/public-origin "http://app.example.org")
                     (assoc prod-base :stytch/base-url "http://127.0.0.1:8080")]]
      (is (thrown? clojure.lang.ExceptionInfo (auth-config/settings invalid))
          (pr-str invalid)))))

;; --- Auth POST Origin CSRF Protection ---

(deftest auth-post-routes-enforce-origin-csrf-protection-before-mutation
  (let [dir (.toFile (Files/createTempDirectory "app-auth-csrf-" (make-array FileAttribute 0)))
        clock-sec (atom 1800000000)
        local-provider (local-auth/provider {:clock #(deref clock-sec)})
        cfg (config/load-env {:webserver/http-port 0
                              :webserver/http-host "127.0.0.1"
                              :env "dev"
                              :nrepl-port nil
                              :auth/public-origin "http://127.0.0.1:8080"
                              :auth/signing-secret (str (random-uuid))
                              :auth/provider local-provider
                              :event-store-conn/type :sqlite
                              :event-store-conn/database-file (str (io/file dir "events.sqlite"))})
        client (-> (HttpClient/newBuilder)
                   (.followRedirects HttpClient$Redirect/NEVER)
                   .build)
        invalid-header-cases [["cross-origin" {"Origin" "https://evil.example"}]
                              ["origin-null" {"Origin" "null"}]
                              ["same-site-subdomain" {"Origin" "https://staging.app.example.com"}]
                              ["mismatched-loopback-host" {"Origin" "http://localhost:8080"}]
                              ["sec-fetch-site-same-site" {"Sec-Fetch-Site" "same-site"}]
                              ["sec-fetch-site-cross-site" {"Sec-Fetch-Site" "cross-site"}]
                              ["mismatched-referer" {"Referer" "https://staging.app.example.com/auth/sign-in"}]
                              ["missing-all-headers" {}]]]
    (try
      (let [system (app/start cfg)
            ctx (::app/context system)
            jetty (get-in system [::app/http :ai.obney.grain.webserver.core/server :io.pedestal.http/server])
            origin (str "http://127.0.0.1:" (.getLocalPort (first (.getConnectors jetty))))
            req (fn [method path form jar] (http-req client origin method path form jar))
            post-with-headers (fn [path form jar headers]
                                (http-req-with-headers client origin :post path form jar headers))]
        (try
          (testing "POST /auth/otp/send rejects invalid origins with 403 before generating OTP or cookie"
            (doseq [[label headers] invalid-header-cases]
              (let [resp (post-with-headers "/auth/otp/send"
                                            (form-body {:email-address "csrf-otp@example.org"
                                                        :return-to "/"})
                                            {}
                                            headers)]
                (is (= 403 (:status resp)) label)
                (is (= "noindex, nofollow" (:x-robots-tag resp)) label)
                (is (not (some #(str/starts-with? % "auth-otp=") (:set-cookies resp))) label)))
            (is (nil? (local-auth/latest-otp-for-email local-provider "csrf-otp@example.org"))
                "No OTP should be issued for rejected CSRF requests"))

          (testing "POST /auth/otp/verify rejects invalid origins with 403 before consuming OTP or issuing session"
            (let [send-res (req :post "/auth/otp/send"
                                (form-body {:email-address "csrf-verify@example.org"
                                            :return-to "/"})
                                {})
                  otp-jar (:cookies send-res)
                  code (:code (local-auth/latest-otp-for-email local-provider "csrf-verify@example.org"))]
              (is (= 200 (:status send-res)))
              (doseq [[label headers] invalid-header-cases]
                (let [resp (post-with-headers "/auth/otp/verify"
                                              (form-body {:code code})
                                              otp-jar
                                              headers)]
                  (is (= 403 (:status resp)) label)
                  (is (not (some #(str/starts-with? % "auth-token=") (:set-cookies resp))) label)))
              (let [valid-verify (req :post "/auth/otp/verify" (form-body {:code code}) otp-jar)]
                (is (= 303 (:status valid-verify))
                    "Valid OTP code remains unconsumed after rejected CSRF POSTs")
                (is (= "/" (:location valid-verify))))))

          (testing "POST /auth/oauth/google/start and /auth/oauth/google/local reject invalid origins with 403 before issuing tokens or cookies"
            (doseq [[label headers] invalid-header-cases]
              (let [resp (post-with-headers "/auth/oauth/google/start"
                                            (form-body {:return-to "/"})
                                            {}
                                            headers)]
                (is (= 403 (:status resp)) label)
                (is (nil? (:location resp)) label)
                (is (not (some #(str/starts-with? % "auth-oauth=") (:set-cookies resp))) label)))

            (let [valid-start (post-with-headers "/auth/oauth/google/start"
                                                 (form-body {:return-to "/"})
                                                 {}
                                                 {"Sec-Fetch-Site" "same-origin"})
                  oauth-jar (:cookies valid-start)
                  challenge (second (re-find #"code_challenge=([^&]+)" (or (:location valid-start) "")))]
              (is (= 303 (:status valid-start))
                  "Sec-Fetch-Site: same-origin fallback is accepted when Origin is absent")
              (is (seq challenge))
              (doseq [[label headers] invalid-header-cases]
                (let [resp (post-with-headers "/auth/oauth/google/local"
                                              (form-body {:email-address "csrf-local@example.org"
                                                          :code-challenge challenge})
                                              oauth-jar
                                              headers)]
                  (is (= 403 (:status resp)) label)
                  (is (nil? (:location resp)) label)))))

          (testing "POST /auth/logout and /auth/account/delete reject invalid origins with 403 before mutating session or account"
            (let [login (complete-local-google-oauth req "csrf-account@example.org" "/" {})
                  authed-jar (:cookies (:callback login))]
              (is (= 200 (:status (req :get "/account" nil authed-jar))))
              (doseq [[label headers] invalid-header-cases]
                (let [logout-resp (post-with-headers "/auth/logout" "" authed-jar headers)
                      delete-resp (post-with-headers "/auth/account/delete"
                                                     (form-body {:confirm-delete "DELETE"})
                                                     authed-jar
                                                     headers)]
                  (is (= 403 (:status logout-resp)) (str "logout " label))
                  (is (not (cookie-cleared? (:set-cookies logout-resp) "auth-token")) (str "logout " label))
                  (is (= 403 (:status delete-resp)) (str "delete " label))
                  (is (not (cookie-cleared? (:set-cookies delete-resp) "auth-token")) (str "delete " label))))

              (let [acct (users/account ctx "csrf-account@example.org")]
                (is (= 200 (:status (req :get "/account" nil authed-jar)))
                    "Session remains active after rejected CSRF logout/delete attempts")
                (is (true? (:active acct)))
                (is (false? (:deleted acct)))
                (is (= 0 (:version acct)))
                (is (empty? (local-auth/deleted-user-ids local-provider))))

              (let [referer-logout (post-with-headers "/auth/logout" "" authed-jar
                                                      {"Referer" (str origin "/account")})]
                (is (= 303 (:status referer-logout))
                    "Matching Referer origin fallback is accepted when Origin and Sec-Fetch-Site are absent")
                (is (= "/auth/sign-in?notice=signed-out" (:location referer-logout)))
                (is (= 303 (:status (req :get "/account" nil authed-jar)))))))

          (finally (app/stop system))))
      (finally (doseq [file (reverse (file-seq dir))] (io/delete-file file))))))

;; --- Multi-Provider EmailSender HTTP OTP Substitution ---

(deftest auth-config-and-http-otp-support-resend-mailpit-and-recording-email-sender-substitution
  (testing "auth-config auto-selects Resend when :resend/api-key is set and rejects insecure resend/base-url in prod"
    (let [prod-base {:env "production"
                     :auth/public-origin "https://app.example.com"
                     :auth/signing-secret "0123456789abcdef0123456789abcdef"
                     :stytch/project-id "project-live-1"
                     :stytch/secret "secret-live-1"
                     :stytch/public-token "public-token-live-1"
                     :stytch/base-url "https://api.stytch.com"}]
      (is (auth-provider/provider?
           (:auth/provider (auth-config/settings (assoc prod-base
                                                        :resend/api-key "re_live_123"
                                                        :resend/base-url "https://api.resend.com")))))
      (is (auth-provider/provider?
           (:auth/provider (auth-config/settings (assoc prod-base
                                                        :email/provider :none
                                                        :resend/api-key "re_live_123")))))
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"resend/base-url"
           (auth-config/settings (assoc prod-base
                                        :resend/api-key "re_live_123"
                                        :resend/base-url "http://api.resend.com"))))))

  (testing "end-to-end HTTP OTP sign-in works across Resend, Mailpit (with local dev auth), and recording EmailSender"
    (let [http-stub (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
          resend-emails (atom [])
          mailpit-emails (atom [])
          stub-url (str "http://127.0.0.1:" (.getPort (.getAddress http-stub)))
          recorder (email/recording-sender)
          client (-> (HttpClient/newBuilder)
                     (.followRedirects HttpClient$Redirect/NEVER)
                     (.connectTimeout (Duration/ofSeconds 5))
                     .build)]
      (.createContext
       http-stub "/emails"
       (reify HttpHandler
         (handle [_ exchange]
           (with-open [exchange exchange]
             (let [body (json/read-str (slurp (.getRequestBody exchange)) :key-fn keyword)
                   bytes (.getBytes (json/write-str {:id "re-http-1"}) StandardCharsets/UTF_8)]
               (swap! resend-emails conj body)
               (.add (.getResponseHeaders exchange) "Content-Type" "application/json")
               (.sendResponseHeaders exchange 200 (alength bytes))
               (with-open [out (.getResponseBody exchange)]
                 (.write out bytes)))))))
      (.createContext
       http-stub "/api/v1/send"
       (reify HttpHandler
         (handle [_ exchange]
           (with-open [exchange exchange]
             (let [body (json/read-str (slurp (.getRequestBody exchange)) :key-fn keyword)
                   bytes (.getBytes (json/write-str {:ID "mp-http-1"}) StandardCharsets/UTF_8)]
               (swap! mailpit-emails conj body)
               (.add (.getResponseHeaders exchange) "Content-Type" "application/json")
               (.sendResponseHeaders exchange 200 (alength bytes))
               (with-open [out (.getResponseBody exchange)]
                 (.write out bytes)))))))
      (.start http-stub)
      (try
        (doseq [[label cfg-overrides extract-code]
                [["resend-http"
                  {:auth/provider :stytch
                   :stytch/project-id "project-test-1"
                   :stytch/secret "secret-test-1"
                   :stytch/public-token "public-token-test-1"
                   :stytch/base-url stub-url
                   :email/provider :resend
                   :resend/api-key "re_test_key"
                   :resend/base-url stub-url}
                  (fn []
                    (let [sent (last @resend-emails)]
                      (is (= "Grain Starter <auth@example.com>" (:from sent)))
                      (is (= "support@example.com" (:reply_to sent)))
                      (second (re-find #"Your Grain Starter sign-in code: (\d{6})" (:subject sent)))))]
                 ["mailpit-local-dev"
                  {:auth/provider :local
                   :email/provider :mailpit
                   :email/mailpit-url stub-url}
                  (fn []
                    (let [sent (last @mailpit-emails)]
                      (is (= {:Name "Grain Starter" :Email "auth@example.com"} (:From sent)))
                      (is (= [{:Email "support@example.com"}] (:ReplyTo sent)))
                      (is (string? (:HTML sent)))
                      (is (string? (:Text sent)))
                      (second (re-find #"Your Grain Starter sign-in code: (\d{6})" (:Subject sent)))))]
                 ["recording-sender"
                  {:auth/provider :stytch
                   :stytch/project-id "project-test-1"
                   :stytch/secret "secret-test-1"
                   :stytch/public-token "public-token-test-1"
                   :stytch/base-url stub-url
                   :email/provider recorder}
                  (fn []
                    (let [sent (email/last-message recorder)]
                      (is (= "Grain Starter <auth@example.com>" (:from sent)))
                      (is (= "support@example.com" (:reply-to sent)))
                      (second (re-find #"Your Grain Starter sign-in code: (\d{6})" (:subject sent)))))]]]
          (let [dir (.toFile (Files/createTempDirectory "grain-email-otp-http-" (make-array FileAttribute 0)))
                cfg (config/load-env
                     (merge {:env "dev"
                             :webserver/http-port 0
                             :auth/public-origin "http://127.0.0.1:8080"
                             :auth/signing-secret "0123456789abcdef0123456789abcdef"
                             :event-store-conn/database-file (.getPath (io/file dir "events.sqlite"))}
                            cfg-overrides))]
            (try
              (let [system (app/start cfg)
                    jetty (get-in system [::app/http :ai.obney.grain.webserver.core/server :io.pedestal.http/server])
                    origin (str "http://127.0.0.1:" (.getLocalPort (first (.getConnectors jetty))))
                    req (fn [method path form jar] (http-req client origin method path form jar))]
                (try
                  (let [send-res (req :post "/auth/otp/send"
                                      (form-body {:email-address "otp-user@example.org"
                                                  :return-to "/"})
                                      {})
                        code (extract-code)
                        verify-res (req :post "/auth/otp/verify"
                                        (form-body {:code code})
                                        (:cookies send-res))
                        authed-jar (:cookies verify-res)
                        account-res (req :get "/account" nil authed-jar)
                        delete-res (req :post "/auth/account/delete"
                                        (form-body {:confirm-delete "DELETE"})
                                        authed-jar)]
                    (is (= 200 (:status send-res)) label)
                    (is (str/includes? (:body send-res) "mailto:support@example.com") label)
                    (is (re-matches #"\d{6}" (or code "")) label)
                    (is (= 303 (:status verify-res)) label)
                    (is (= "/" (:location verify-res)) label)
                    (is (= 200 (:status account-res)) label)
                    (is (str/includes? (:body account-res) "otp-user@example.org") label)
                    (is (str/includes? (:body account-res) "mailto:support@example.com") label)
                    (is (= 303 (:status delete-res)) label)
                    (is (= "/auth/account-deleted" (:location delete-res)) label))
                  (finally (app/stop system))))
              (finally (doseq [file (reverse (file-seq dir))] (io/delete-file file))))))
        (finally (.stop http-stub 0))))))
