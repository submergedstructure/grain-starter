(ns app.signup-hardening-delivery-test
  "Cross-brick HTTP integration, Cloudflare Turnstile siteverify adapter,
   startup configuration fail-fast, Content-Security-Policy, per-network
   new-Account pacing, and structured JUL WARNING redaction tests."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [config.core :as config]
            [app.email.interface :as email]
            [app.turnstile.interface :as turnstile]
            [app.user-service.interface :as users]
            [app.web-api.auth-config :as auth-config]
            [app.web-api.core :as app])
  (:import [com.sun.net.httpserver HttpHandler HttpServer]
           [java.net InetSocketAddress URI URLDecoder URLEncoder]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.time Duration]
           [java.util.logging Handler Level LogRecord Logger]))

;; --- HTTP Cookie Log Capture & Stub Helpers ---

(defn- delete-tree! [dir]
  (when (and dir (.exists (io/file dir)))
    (doseq [file (reverse (file-seq (io/file dir)))]
      (io/delete-file file))))

(defn- url-encode [value]
  (URLEncoder/encode (str value) StandardCharsets/UTF_8))

(defn- form-body [params]
  (str/join "&" (map (fn [[k v]] (str (url-encode (name k)) "=" (url-encode v))) params)))

(defn- parse-form-or-json [content-type raw]
  (let [ct (str/lower-case (str content-type))]
    (if (str/includes? ct "application/json")
      (json/read-str raw :key-fn keyword)
      (into {}
            (keep (fn [pair]
                    (let [[k v] (str/split pair #"=" 2)]
                      (when (seq k)
                        [(keyword (URLDecoder/decode k StandardCharsets/UTF_8))
                         (URLDecoder/decode (or v "") StandardCharsets/UTF_8)]))))
            (str/split (or raw "") #"&")))))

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

(defn- cookie-cleared? [set-cookies cookie-name]
  (boolean
   (some (fn [header]
           (let [lower (str/lower-case (str header))]
             (and (str/starts-with? header (str cookie-name "="))
                  (or (str/starts-with? header (str cookie-name "=;"))
                      (= header (str cookie-name "=")))
                  (str/includes? lower "max-age=0"))))
         set-cookies)))

(defn- first-header [response header-name]
  (first (get-in response [:headers (str/lower-case header-name)])))

(defn- http-req
  ([client origin method path form jar]
   (http-req client origin method path form jar {}))
  ([client origin method path form jar extra-headers]
   (let [builder (-> (HttpRequest/newBuilder (URI/create (str origin path)))
                     (.timeout (Duration/ofSeconds 10)))
         hdrs (cond-> (or extra-headers {})
                (and (= :post method)
                     (not (some #(= "origin" (str/lower-case (name %))) (keys extra-headers))))
                (assoc "Origin" origin))]
     (when-let [c (cookie-header jar)]
       (.header builder "Cookie" c))
     (doseq [[k v] hdrs]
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
        :set-cookies (:raw cookies)
        :cookies (merge-cookies (or jar {}) (:map cookies))}))))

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

(defn- with-turnstile-stub [f]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        requests (atom [])
        response-spec (atom {:status 200 :body {:success true}})
        verify-url (str "http://127.0.0.1:" (.getPort (.getAddress server)) "/turnstile/v0/siteverify")]
    (.createContext
     server "/turnstile/v0/siteverify"
     (reify HttpHandler
       (handle [_ exchange]
         (with-open [exchange exchange]
           (let [method (.getRequestMethod exchange)
                 ctype (.getFirst (.getRequestHeaders exchange) "Content-Type")
                 raw (slurp (.getRequestBody exchange))
                 parsed (parse-form-or-json ctype raw)
                 {:keys [status] resp-body :body} @response-spec
                 bytes (.getBytes (json/write-str resp-body) StandardCharsets/UTF_8)]
             (swap! requests conj {:method method :content-type ctype :params parsed})
             (.add (.getResponseHeaders exchange) "Content-Type" "application/json")
             (.sendResponseHeaders exchange status (alength bytes))
             (with-open [out (.getResponseBody exchange)]
               (.write out bytes)))))))
    (.start server)
    (try
      (f {:verify-url verify-url
          :requests requests
          :response-spec response-spec
          :stop-server! #(.stop server 0)})
      (finally
        (try (.stop server 0) (catch Exception _ nil))))))

(defn- with-running-app [overrides f]
  (let [dir (.toFile (Files/createTempDirectory "grain-signup-hardening-http-" (make-array FileAttribute 0)))
        opts (config/load-env
              (merge {:env "dev"
                      :webserver/http-port 0
                      :webserver/http-host "127.0.0.1"
                      :auth/public-origin "http://127.0.0.1:8080"
                      :auth/signing-secret "test-signing-secret-at-least-32-characters-long"
                      :nrepl-port nil
                      :event-store-conn/type :sqlite
                      :event-store-conn/database-file (str (io/file dir "events.sqlite"))}
                     overrides))
        system (app/start opts)
        client (-> (HttpClient/newBuilder)
                   (.followRedirects HttpClient$Redirect/NEVER)
                   (.connectTimeout (Duration/ofSeconds 5))
                   .build)]
    (try
      (let [ctx (::app/context system)
            jetty (get-in system [::app/http :ai.obney.grain.webserver.core/server :io.pedestal.http/server])
            port (.getLocalPort (first (.getConnectors jetty)))
            origin (str "http://127.0.0.1:" port)]
        (f {:ctx ctx
            :origin origin
            :req (fn
                   ([method path form jar] (http-req client origin method path form jar))
                   ([method path form jar hdrs] (http-req client origin method path form jar hdrs)))}))
      (finally
        (app/stop system)
        (delete-tree! dir)))))

(defn- extract-dev-otp-code [html]
  (second (re-find #"id=\"dev-otp-code\">(\d{6})<" (str html))))

(defn- complete-local-google-oauth-http [req email return-to headers]
  (let [start-res (req :post "/auth/oauth/google/start"
                       (form-body {:return-to (or return-to "/")})
                       {} headers)
        oauth-jar (:cookies start-res)
        local-url (:location start-res)
        challenge (second (re-find #"code_challenge=([^&]+)" (or local-url "")))
        submit (req :post "/auth/oauth/google/local"
                    (form-body {:email-address email :code-challenge (or challenge "")})
                    oauth-jar headers)
        cb-url (:location submit)
        cb (req :get cb-url nil oauth-jar headers)]
    {:start start-res
     :submit submit
     :callback cb}))

(defn- csp-directive-allows? [csp directive origin]
  (when (string? csp)
    (some (fn [part]
            (let [trimmed (str/trim part)]
              (and (str/starts-with? (str/lower-case trimmed) (str (str/lower-case directive) " "))
                   (str/includes? trimmed origin))))
          (str/split csp #";"))))

;; --- Startup Configuration Fail-Fast & Local Dev Defaults ---

(deftest turnstile-configuration-fail-fast-and-local-defaults
  (let [prod-base {:env "production"
                   :auth/public-origin "https://app.example.com"
                   :auth/signing-secret "0123456789abcdef0123456789abcdef"
                   :auth/provider :stytch
                   :stytch/project-id "project-live-1"
                   :stytch/secret "secret-live-1"
                   :stytch/public-token "public-token-live-1"
                   :stytch/base-url "https://api.stytch.com"}]
    (testing "unconfigured Turnstile defaults smoothly to noop verifier in local dev"
      (let [s (auth-config/settings {:env "dev"
                                     :auth/public-origin "http://127.0.0.1:8080"
                                     :auth/signing-secret "0123456789abcdef0123456789abcdef"})]
        (is (turnstile/verifier? (:auth/turnstile-verifier s)))
        (is (false? (turnstile/configured? (:auth/turnstile-verifier s))))))

    (testing "partial Turnstile config (site-key only or secret-key only) fails fast at startup"
      (is (thrown? clojure.lang.ExceptionInfo
                   (auth-config/settings (assoc prod-base :turnstile/site-key "0x4AAAAAAA_ONLY_SITE"))))
      (is (thrown? clojure.lang.ExceptionInfo
                   (auth-config/settings (assoc prod-base :turnstile/secret-key "0x4AAAAAAA_ONLY_SECRET"))))
      (is (thrown? clojure.lang.ExceptionInfo
                   (auth-config/settings (assoc prod-base :turnstile/provider :cloudflare)))))

    (testing "complete Turnstile config assembles configured Cloudflare verifier and rejects non-HTTPS verify-url in production"
      (let [s (auth-config/settings (assoc prod-base
                                           :turnstile/site-key "0x4AAAAAAA_SITE"
                                           :turnstile/secret-key "0x4AAAAAAA_SECRET"))]
        (is (turnstile/verifier? (:auth/turnstile-verifier s)))
        (is (true? (turnstile/configured? (:auth/turnstile-verifier s))))
        (is (= :cloudflare (turnstile/verifier-kind (:auth/turnstile-verifier s))))
        (is (= "0x4AAAAAAA_SITE" (turnstile/site-key (:auth/turnstile-verifier s)))))
      (is (thrown? clojure.lang.ExceptionInfo
                   (auth-config/settings (assoc prod-base
                                                :turnstile/site-key "0x4AAAAAAA_SITE"
                                                :turnstile/secret-key "0x4AAAAAAA_SECRET"
                                                :turnstile/verify-url "http://challenges.cloudflare.com/turnstile/v0/siteverify")))))

    (testing "explicit :turnstile/provider :none disables Turnstile cleanly"
      (let [s (auth-config/settings (assoc prod-base :turnstile/provider :none))]
        (is (false? (turnstile/configured? (:auth/turnstile-verifier s))))))))

;; --- End-to-End Cloudflare Turnstile HTTP Enforcement & CSP ---

(deftest cloudflare-turnstile-http-enforcement-csp-and-zero-email-burn
  (with-turnstile-stub
    (fn [{:keys [verify-url requests response-spec stop-server!]}]
      (let [site-key "0x4AAAAAAA_HTTP_SITE_KEY"
            secret-canary "turnstile-secret-canary-987654321"
            token-canary "turnstile-response-canary-abcdef12345"
            recorder (email/recording-sender)]
        (with-running-app
          {:auth/provider :stytch
           :stytch/project-id "project-test-1"
           :stytch/secret "secret-test-1"
           :stytch/public-token "public-token-test-1"
           :stytch/base-url "http://127.0.0.1:9"
           :email/provider recorder
           :turnstile/site-key site-key
           :turnstile/secret-key secret-canary
           :turnstile/verify-url verify-url}
          (fn [{:keys [ctx req]}]
            (let [raw-ip "203.0.113.55"
                  hdrs {"CF-Connecting-IP" raw-ip "CF-IPASN" "AS13335"}]
              (is (nil? (:cognitect.anomalies/category
                         (users/authenticate! ctx {:email-address "existing-http@example.org"
                                                   :auth-method :email-otp}))))

              (testing "GET /auth/sign-in allows challenges.cloudflare.com in CSP script-src/frame-src and renders widget on OTP form only"
                (let [res (req :get "/auth/sign-in" nil {})
                      csp (first-header res "content-security-policy")
                      body (:body res)]
                  (is (= 200 (:status res)))
                  (is (csp-directive-allows? csp "script-src" "https://challenges.cloudflare.com")
                      (str "CSP script-src must allow https://challenges.cloudflare.com, got: " csp))
                  (is (csp-directive-allows? csp "frame-src" "https://challenges.cloudflare.com")
                      (str "CSP frame-src must allow https://challenges.cloudflare.com, got: " csp))
                  (is (str/includes? body "https://challenges.cloudflare.com/turnstile/v0/api.js"))
                  (is (str/includes? body (str "data-sitekey=\"" site-key "\"")))))

              (testing "missing Turnstile token returns HTTP 400 identically for new and returning emails with zero emails burned"
                (let [new-res (req :post "/auth/otp/send"
                                   (form-body {:email-address "brandnew-http@example.org"
                                               :return-to "/"})
                                   {} hdrs)
                      ret-res (req :post "/auth/otp/send"
                                   (form-body {:email-address "existing-http@example.org"
                                               :return-to "/"})
                                   {} hdrs)]
                  (is (= 400 (:status new-res)))
                  (is (= 400 (:status ret-res)))
                  (is (empty? (email/sent-messages recorder)))
                  (is (re-find #"(?i)google" (:body new-res)))))

              (testing "Cloudflare siteverify rejection returns HTTP 400, zero emails burned, redacted warning"
                (reset! response-spec {:status 200 :body {:success false :error-codes ["timeout-or-duplicate"]}})
                (let [{:keys [result warnings]}
                      (with-captured-warnings "app.user-service"
                        #(req :post "/auth/otp/send"
                              (form-body {:email-address "secret-http-user@example.org"
                                          :return-to "/"
                                          :cf-turnstile-response token-canary})
                              {} hdrs))
                      last-req (last @requests)]
                  (is (= 400 (:status result)))
                  (is (empty? (email/sent-messages recorder)))
                  (is (= "POST" (:method last-req)))
                  (is (= secret-canary (get-in last-req [:params :secret])))
                  (is (= token-canary (get-in last-req [:params :response])))
                  (is (= raw-ip (get-in last-req [:params :remoteip])))
                  (is (some #(and (str/includes? (:message %) "turnstile_rejected")
                                  (str/includes? (:message %) "203.0.113.0/24")
                                  (str/includes? (:message %) "AS13335"))
                            warnings)
                      (pr-str warnings))
                  (doseq [{:keys [message]} warnings
                          canary [secret-canary token-canary raw-ip "secret-http-user"]]
                    (is (not (str/includes? (str message) canary))
                        (str "Warning leaked canary " canary ": " message)))))

              (testing "Cloudflare siteverify 503 outage fails closed with HTTP 503 and zero emails burned"
                (reset! response-spec {:status 503 :body {:error "outage"}})
                (let [{:keys [result warnings]}
                      (with-captured-warnings "app.user-service"
                        #(req :post "/auth/otp/send"
                              (form-body {:email-address "outage-http-user@example.org"
                                          :return-to "/"
                                          :cf-turnstile-response token-canary})
                              {} hdrs))]
                  (is (= 503 (:status result)))
                  (is (empty? (email/sent-messages recorder)))
                  (is (re-find #"(?i)google" (:body result)))
                  (is (some #(str/includes? (:message %) "turnstile_unavailable") warnings)
                      (pr-str warnings))
                  (doseq [{:keys [message]} warnings
                          canary [secret-canary token-canary raw-ip "outage-http-user"]]
                    (is (not (str/includes? (str message) canary))))))

              (testing "valid Cloudflare siteverify token sends OTP email and renders Turnstile on verify-otp resend form"
                (reset! response-spec {:status 200 :body {:success true}})
                (let [send-res (req :post "/auth/otp/send"
                                    (form-body {:email-address "verified-http@example.org"
                                                :return-to "/dashboard"
                                                :cf-turnstile-response "good-turnstile-token"})
                                    {} hdrs)]
                  (is (= 200 (:status send-res)))
                  (is (= 1 (count (email/sent-messages recorder))))
                  (is (str/includes? (:body send-res) (str "data-sitekey=\"" site-key "\"")))
                  (let [verify-page-res (req :get "/auth/otp/verify" nil (:cookies send-res) hdrs)
                        verify-csp (first-header verify-page-res "content-security-policy")
                        resend-missing (req :post "/auth/otp/send"
                                            (form-body {:email-address "verified-http@example.org"
                                                        :return-to "/dashboard"})
                                            (:cookies send-res) hdrs)]
                    (is (= 200 (:status verify-page-res)))
                    (is (csp-directive-allows? verify-csp "script-src" "https://challenges.cloudflare.com"))
                    (is (csp-directive-allows? verify-csp "frame-src" "https://challenges.cloudflare.com"))
                    (is (str/includes? (:body verify-page-res) (str "data-sitekey=\"" site-key "\"")))
                    (is (= 400 (:status resend-missing))
                        "Resend from /auth/otp/verify without Turnstile token must fail with HTTP 400")
                    (is (= 1 (count (email/sent-messages recorder)))))

                  (testing "Turnstile siteverify transport outage fails closed with HTTP 503 and zero emails burned"
                    (stop-server!)
                    (let [{:keys [result warnings]}
                          (with-captured-warnings "app.user-service"
                            #(req :post "/auth/otp/send"
                                  (form-body {:email-address "transport-outage@example.org"
                                              :return-to "/"
                                              :cf-turnstile-response token-canary})
                                  {} hdrs))]
                      (is (= 503 (:status result)))
                      (is (= 1 (count (email/sent-messages recorder))))
                      (is (some #(str/includes? (:message %) "turnstile_unavailable") warnings)
                          (pr-str warnings))
                      (doseq [{:keys [message]} warnings
                              canary [secret-canary token-canary raw-ip "transport-outage"]]
                        (is (not (str/includes? (str message) canary)))))))))))))))

;; --- Disposable Email Rejection & Per-Network Pacing Over HTTP ---

(deftest disposable-email-rejection-and-per-network-pacing-http-end-to-end
  (with-running-app
    {}
    (fn [{:keys [ctx req]}]
      (let [classroom-ip "198.51.100.77"
            classroom-hdrs {"CF-Connecting-IP" classroom-ip "CF-IPASN" "AS64512"}
            other-hdrs {"CF-Connecting-IP" "198.51.100.78"}
            returning-email "teacher@example.org"]

        (testing "pre-existing returning active Account is created cleanly"
          (is (nil? (:cognitect.anomalies/category
                     (users/authenticate! ctx {:email-address returning-email :auth-method :email-otp})))))

        (testing "disposable email domain returns HTTP 400 on POST /auth/otp/send, creates zero Account, preserves return-to"
          (let [res (req :post "/auth/otp/send"
                         (form-body {:email-address "bot1@mailinator.com"
                                     :return-to "/dashboard"})
                         {} classroom-hdrs)]
            (is (= 400 (:status res)))
            (is (re-find #"(?i)google" (:body res)))
            (is (str/includes? (:body res) "value=\"/dashboard\""))
            (is (nil? (users/account ctx "bot1@mailinator.com")))))

        (testing "10 new Email OTP sign-ups succeed on shared network; 11th returns HTTP 429 suggesting Google OAuth & support"
          (let [racer-send (req :post "/auth/otp/send"
                                (form-body {:email-address "student-race-11@example.org"
                                            :return-to "/"})
                                {} classroom-hdrs)
                racer-code (extract-dev-otp-code (:body racer-send))]
            (is (= 200 (:status racer-send)))
            (is (re-matches #"\d{6}" (or racer-code "")))

            (dotimes [i 10]
              (let [email (str "student-" i "@example.org")
                    send-res (req :post "/auth/otp/send"
                                  (form-body {:email-address email :return-to "/"})
                                  {} classroom-hdrs)
                    code (extract-dev-otp-code (:body send-res))
                    verify-res (req :post "/auth/otp/verify"
                                    (form-body {:code code})
                                    (:cookies send-res) classroom-hdrs)]
                (is (= 200 (:status send-res)) (str "Send #" (inc i)))
                (is (= 303 (:status verify-res)) (str "Verify #" (inc i)))))

            (let [blocked-send (req :post "/auth/otp/send"
                                    (form-body {:email-address "student-11@example.org"
                                                :return-to "/"})
                                    {} classroom-hdrs)
                  blocked-race (req :post "/auth/otp/verify"
                                    (form-body {:code racer-code})
                                    (:cookies racer-send) classroom-hdrs)]
              (is (= 429 (:status blocked-send)))
              (is (re-find #"(?i)google" (:body blocked-send)))
              (is (str/includes? (:body blocked-send) "support@example.com"))
              (is (nil? (users/account ctx "student-11@example.org")))

              (is (= 429 (:status blocked-race)))
              (is (nil? (users/account ctx "student-race-11@example.org"))))))

        (testing "Google OAuth immediately succeeds for accounts #11..#15 on same network, while #16 redirects cleanly"
          (dotimes [i 5]
            (let [email (str "oauth-student-" (+ 11 i) "@example.org")
                  {:keys [start callback]} (complete-local-google-oauth-http req email "/" classroom-hdrs)]
              (is (= 303 (:status start)))
              (is (= 303 (:status callback)))
              (is (= "/" (:location callback)))
              (is (some? (users/account ctx email)))))

          (let [{:keys [start callback]} (complete-local-google-oauth-http req "oauth-student-16@example.org"
                                                                           "/dashboard" classroom-hdrs)
                loc (:location callback)
                uri (when (seq loc) (URI/create loc))
                params (when uri (parse-query-map (.getRawQuery uri)))
                sign-in-after (when (seq loc) (req :get loc nil {} classroom-hdrs))]
            (is (= 303 (:status start)) "POST /auth/oauth/google/start must never be blocked")
            (is (= 303 (:status callback)))
            (is (cookie-cleared? (:set-cookies callback) "auth-oauth")
                "OAuth ceiling hit must clear pending PKCE cookie")
            (is (= "/auth/sign-in" (when uri (.getPath uri))))
            (is (= "signup-rate-limited" (get params "error")))
            (is (= "/dashboard" (get params "return-to")))
            (is (nil? (users/account ctx "oauth-student-16@example.org")))
            (is (= 200 (:status sign-in-after)))
            (is (str/includes? (:body sign-in-after) "support@example.com"))))

        (testing "returning active Account still signs in freely via Email OTP and Google OAuth on the saturated network"
          (let [ret-send (req :post "/auth/otp/send"
                              (form-body {:email-address returning-email :return-to "/"})
                              {} classroom-hdrs)
                ret-code (extract-dev-otp-code (:body ret-send))
                ret-verify (req :post "/auth/otp/verify"
                                (form-body {:code ret-code})
                                (:cookies ret-send) classroom-hdrs)
                ret-oauth (:callback (complete-local-google-oauth-http req returning-email "/" classroom-hdrs))]
            (is (= 200 (:status ret-send)))
            (is (= 303 (:status ret-verify)))
            (is (= "/" (:location ret-verify)))
            (is (= 303 (:status ret-oauth)))
            (is (= "/" (:location ret-oauth)))))

        (testing "another network remains completely unaffected"
          (let [other-send (req :post "/auth/otp/send"
                                (form-body {:email-address "other-net@example.org" :return-to "/"})
                                {} other-hdrs)]
            (is (= 200 (:status other-send)))))))))
