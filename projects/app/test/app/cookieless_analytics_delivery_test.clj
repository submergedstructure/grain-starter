(ns app.cookieless-analytics-delivery-test
  "Cross-brick HTTP delivery, startup fail-fast validation, provider substitution
   (noop, stub, Umami Cloud, and self-hosted Umami), dynamic CSP scoping,
   Datastar head injection, cache-busted static asset delivery, route exclusions,
   and zero Set-Cookie posture tests."
  (:require [ai.obney.grain.datastar.ui :as ui]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [config.core :as config]
            [integrant.core :as ig]
            [app.analytics.interface :as analytics]
            [app.analytics-umami.interface :as analytics-umami]
            [app.user-service.interface :as users]
            [app.web-api.core :as app])
  (:import [java.net URI]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.security MessageDigest]
           [java.time Duration]))

;; --- HTTP & Fixture Helpers ---

(def ^:private static-asset-resource-prefix
  "web-api/public/assets/")

(defn- delete-tree! [dir]
  (when (and dir (.exists (io/file dir)))
    (doseq [file (reverse (file-seq (io/file dir)))]
      (io/delete-file file))))

(defn- resource-bytes [resource-path]
  (when-let [res (io/resource resource-path)]
    (with-open [in (.openStream res)]
      (.readAllBytes in))))

(defn- sha256-prefix-12 [^bytes data]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256") data)]
    (subs (apply str (map #(format "%02x" (bit-and % 0xff)) digest)) 0 12)))

(defn- http-req
  ([method url] (http-req method url {}))
  ([method url headers]
   (let [client (-> (HttpClient/newBuilder)
                    (.followRedirects HttpClient$Redirect/NEVER)
                    .build)
         builder (-> (HttpRequest/newBuilder (URI/create url))
                     (.timeout (Duration/ofSeconds 10)))
         builder (reduce (fn [b [k v]] (.header b k v)) builder headers)
         builder (case method
                   :head (.method builder "HEAD" (HttpRequest$BodyPublishers/noBody))
                   (.GET builder))
         resp (.send client (.build builder) (HttpResponse$BodyHandlers/ofByteArray))]
     {:status (.statusCode resp)
      :headers (into {} (map (fn [[k vs]] [(str/lower-case k) (vec vs)])) (.map (.headers resp)))
      :body (String. ^bytes (.body resp) StandardCharsets/UTF_8)})))

(defn- first-header [resp header-name]
  (first (get-in resp [:headers (str/lower-case header-name)])))

(defn- parse-csp-directives [csp-header]
  (into {}
        (keep (fn [part]
                (let [trimmed (str/trim part)]
                  (when (seq trimmed)
                    (let [tokens (str/split trimmed #"\s+")]
                      [(str/lower-case (first tokens)) (set (rest tokens))])))))
        (str/split (str csp-header) #";")))

(defn- csp-directive-allows? [csp-header directive token]
  (contains? (get (parse-csp-directives csp-header) (str/lower-case directive)) token))

(defn- find-script-tags [html]
  (vec (re-seq #"(?is)<script\b[^>]*>.*?</script>" (str html))))

(defn- script-open-tag [script-html]
  (first (re-seq #"(?is)<script\b[^>]*>" (str script-html))))

(defn- script-body [script-html]
  (or (second (re-find #"(?is)<script\b[^>]*>(.*?)</script>" (str script-html))) ""))

(defn- attr-val [tag attr-name]
  (or (second (re-find (re-pattern (str "(?is)\\b" attr-name "\\s*=\\s*\"([^\"]*)\"")) (str tag)))
      (second (re-find (re-pattern (str "(?is)\\b" attr-name "\\s*=\\s*'([^']*)'")) (str tag)))))

(defn- has-boolean-attr? [tag attr-name]
  (boolean (re-find (re-pattern (str "(?is)\\b" attr-name "(?:\\s*=|\\s|>)")) (str tag))))

(defn- with-running-app [extra-opts f]
  (let [dir (.toFile (Files/createTempDirectory "grain-analytics-delivery-" (make-array FileAttribute 0)))
        opts (config/load-env (merge {:webserver/http-port 0
                                      :webserver/http-host "127.0.0.1"
                                      :env "dev"
                                      :nrepl-port nil
                                      :auth/signing-secret "test-signing-secret-at-least-32-characters-long"
                                      :event-store-conn/type :sqlite
                                      :event-store-conn/database-file (str (io/file dir "events.sqlite"))}
                                     extra-opts))
        system (app/start opts)]
    (try
      (let [ctx (::app/context system)
            jetty (get-in system [::app/http :ai.obney.grain.webserver.core/server :io.pedestal.http/server])
            port (.getLocalPort (first (.getConnectors jetty)))
            origin (str "http://127.0.0.1:" port)]
        (f {:ctx ctx :origin origin}))
      (finally
        (app/stop system)
        (delete-tree! dir)))))

(defn- with-datastar-page [analytics-provider f]
  (let [ctx {:analytics/provider analytics-provider
             :query-registry {::probe {:datastar/path "/test/analytics-probe"
                                       :authorized? (constantly true)
                                       :handler-fn (fn [{:keys [query-registry]}]
                                                     {:datastar/hiccup (ui/hiccup [:main#probe "Probe"]
                                                                                  {:query-registry query-registry})})}}}
        server (ig/init-key ::app/http {:context ctx
                                        :host "127.0.0.1"
                                        :port 0
                                        :ui-asset-root "/assets"})]
    (try
      (let [jetty (get-in server [:ai.obney.grain.webserver.core/server :io.pedestal.http/server])
            port (.getLocalPort (first (.getConnectors jetty)))
            origin (str "http://127.0.0.1:" port)]
        (f {:origin origin}))
      (finally
        (ig/halt-key! ::app/http server)))))

(defn- assert-startup-fails! [label extra-opts]
  (let [dir (.toFile (Files/createTempDirectory "grain-analytics-bad-cfg-" (make-array FileAttribute 0)))]
    (try
      (let [opts (config/load-env (merge {:webserver/http-port 0
                                          :webserver/http-host "127.0.0.1"
                                          :env "dev"
                                          :nrepl-port nil
                                          :auth/signing-secret "test-signing-secret-at-least-32-characters-long"
                                          :event-store-conn/type :sqlite
                                          :event-store-conn/database-file (str (io/file dir "events.sqlite"))}
                                         extra-opts))
            outcome (try
                      (let [sys (app/start opts)]
                        (app/stop sys)
                        {:started true})
                      (catch Throwable ex
                        {:started false :error ex}))]
        (is (false? (:started outcome))
            (str label ": app/start must fail fast on invalid analytics configuration"))
        (when-let [err (:error outcome)]
          (is (re-find #"(?i)analytics|umami"
                       (str (ex-message err) " " (pr-str (ex-data err))))
              (str label ": startup failure must cite analytics/umami validation, got: " (ex-message err)))))
      (finally
        (delete-tree! dir)))))

;; --- Default Disabled & Explicit None ---

(deftest default-disabled-and-explicit-none-emit-zero-tags-and-zero-csp-origins
  (doseq [[label opts]
          [["default unconfigured" {}]
           ["explicit provider none with leftover keys"
            {:analytics/provider "none"
             :analytics/umami-website-id "11111111-2222-4333-8444-555555555555"
             :analytics/umami-domains "app.example.com"}]
           ["explicit noop-provider instance"
            {:analytics/provider (analytics/noop-provider)}]]]
    (testing label
      (with-running-app opts
        (fn [{:keys [ctx origin]}]
          (let [otp (users/start-email-otp! ctx "disabled-analytics@example.org" nil "/")
                verified (users/verify-email-otp! ctx (:challenge-token otp) (:dev-code otp))
                session-hdr {"Cookie" (str "auth-token=" (:session-token verified))}]
            (doseq [[path hdrs public?]
                    [["/" {} true]
                     ["/auth/sign-in" {} true]
                     ["/account" session-hdr false]
                     ["/auth/account-deleted" {} true]]]
              (let [resp (http-req :get (str origin path) hdrs)
                    csp (str (first-header resp "content-security-policy"))
                    body (:body resp)]
                (is (= 200 (:status resp)) (str label " " path))
                (is (not (str/includes? body "umami-analytics.js")) path)
                (is (not (str/includes? body "cloud.umami.is")) path)
                (is (not (str/includes? body "data-website-id")) path)
                (is (not (str/includes? (str/lower-case csp) "umami"))
                    (str label " " path " CSP must omit Umami origins when disabled: " csp))
                (is (not (str/includes? (str/lower-case csp) "connect-src"))
                    (str label " " path " CSP must not add connect-src when disabled: " csp))
                (when public?
                  (is (nil? (first-header resp "set-cookie"))
                      (str label " " path " must emit zero Set-Cookie headers")))))))))))

;; --- Startup Fail-Fast Validation ---

(deftest startup-fails-fast-on-partial-or-invalid-analytics-configuration
  (assert-startup-fails!
   "website-id without domains"
   {:analytics/umami-website-id "11111111-2222-4333-8444-555555555555"})
  (assert-startup-fails!
   "domains without website-id"
   {:analytics/umami-domains "app.example.com"})
  (assert-startup-fails!
   "unknown provider"
   {:analytics/provider "plausible"
    :analytics/umami-website-id "11111111-2222-4333-8444-555555555555"
    :analytics/umami-domains "app.example.com"})
  (assert-startup-fails!
   "malformed website-id"
   {:analytics/provider "umami"
    :analytics/umami-website-id "bad\"quote"
    :analytics/umami-domains "app.example.com"})
  (assert-startup-fails!
   "malformed allowed domains"
   {:analytics/provider "umami"
    :analytics/umami-website-id "11111111-2222-4333-8444-555555555555"
    :analytics/umami-domains "https://app.example.com"})
  (assert-startup-fails!
   "non-HTTPS loopback script-url outside dev"
   {:env "prod"
    :auth/public-origin "https://app.example.com"
    :auth/provider "stytch"
    :stytch/project-id "project-test-1"
    :stytch/secret "secret-test-1"
    :stytch/public-token "public-token-test-1"
    :stytch/base-url "https://api.stytch.com"
    :analytics/provider "umami"
    :analytics/umami-website-id "11111111-2222-4333-8444-555555555555"
    :analytics/umami-domains "app.example.com"
    :analytics/umami-script-url "http://127.0.0.1:9999/script.js"})
  (assert-startup-fails!
   "script-url with query string"
   {:analytics/provider "umami"
    :analytics/umami-website-id "11111111-2222-4333-8444-555555555555"
    :analytics/umami-domains "app.example.com"
    :analytics/umami-script-url "https://cloud.umami.is/script.js?debug=1"}))

;; --- Enabled Umami Cloud Delivery & CSP ---

(deftest enabled-umami-cloud-delivery-across-html-and-datastar-pages-with-exclusions
  (let [helper-bytes (resource-bytes (str static-asset-resource-prefix "umami-analytics.js"))
        expected-helper-src (when helper-bytes
                              (str "/assets/umami-analytics.js?v=" (sha256-prefix-12 helper-bytes)))
        website-id "11111111-2222-4333-8444-555555555555"]
    (is (some? helper-bytes) "Expected web-api/public/assets/umami-analytics.js on classpath")
    (with-running-app {:analytics/provider "umami"
                       :analytics/umami-website-id website-id
                       :analytics/umami-domains "app.example.com"}
      (fn [{:keys [ctx origin]}]
        (let [otp (users/start-email-otp! ctx "enabled-user@example.org" nil "/")
              verified (users/verify-email-otp! ctx (:challenge-token otp) (:dev-code otp))
              session-hdr {"Cookie" (str "auth-token=" (:session-token verified))}
              otp-page-hdr {"Cookie" (str "auth-otp=" (:challenge-token (users/start-email-otp! ctx "otp-verify@example.org" nil "/")))}
              oauth-start (users/start-google-oauth ctx "/")
              oauth-hdr {"Cookie" (str "auth-oauth=" (:state-token oauth-start))}]

          (testing "cache-busted /assets/umami-analytics.js serves public cookie-free JavaScript for GET and HEAD"
            (when expected-helper-src
              (let [get-resp (http-req :get (str origin expected-helper-src))
                    head-resp (http-req :head (str origin expected-helper-src))
                    ct (str/lower-case (str (first-header get-resp "content-type")))
                    cc (str/lower-case (str (first-header get-resp "cache-control")))]
                (is (= 200 (:status get-resp)))
                (is (= 200 (:status head-resp)))
                (is (= "" (:body head-resp)))
                (is (str/includes? ct "javascript"))
                (is (str/includes? cc "public"))
                (is (not (str/includes? cc "no-store")))
                (is (nil? (first-header get-resp "set-cookie")))
                (is (nil? (first-header head-resp "set-cookie"))))))

          (testing "all participating starter HTML pages emit deferred Umami scripts and scoped CSP with zero inline scripts"
            (doseq [[label path hdrs public?]
                    [["Home" "/" {} true]
                     ["Auth Sign In" "/auth/sign-in" {} true]
                     ["Auth OTP Verify" "/auth/otp/verify" otp-page-hdr false]
                     ["Account" "/account" session-hdr false]
                     ["Auth Account Deleted" "/auth/account-deleted" {} true]]]
              (let [resp (http-req :get (str origin path) hdrs)
                    csp (first-header resp "content-security-policy")
                    body (:body resp)
                    scripts (find-script-tags body)
                    helper-idx (first (keep-indexed (fn [i s]
                                                      (when (= expected-helper-src (attr-val (script-open-tag s) "src"))
                                                        i))
                                                    scripts))
                    umami-idx (first (keep-indexed (fn [i s]
                                                     (when (= "https://cloud.umami.is/script.js" (attr-val (script-open-tag s) "src"))
                                                       i))
                                                   scripts))
                    helper-tag (when (some? helper-idx) (script-open-tag (nth scripts helper-idx)))
                    umami-tag (when (some? umami-idx) (script-open-tag (nth scripts umami-idx)))]
                (is (= 200 (:status resp)) (str label " (" path ")"))
                (is (some? helper-idx) (str label ": missing cache-busted /assets/umami-analytics.js"))
                (is (some? umami-idx) (str label ": missing https://cloud.umami.is/script.js"))
                (when (and (some? helper-idx) (some? umami-idx))
                  (is (< helper-idx umami-idx) (str label ": helper must precede Umami script")))
                (when helper-tag
                  (is (has-boolean-attr? helper-tag "defer") label))
                (when umami-tag
                  (is (has-boolean-attr? umami-tag "defer") label)
                  (is (= website-id (attr-val umami-tag "data-website-id")) label)
                  (is (= "app.example.com" (attr-val umami-tag "data-domains")) label)
                  (is (= "grainUmamiBeforeSend" (attr-val umami-tag "data-before-send")) label)
                  (is (= "true" (attr-val umami-tag "data-exclude-hash")) label)
                  (is (nil? (attr-val umami-tag "data-host-url")) label))
                (doseq [s scripts]
                  (is (some? (attr-val (script-open-tag s) "src"))
                      (str label ": zero inline <script> blocks permitted"))
                  (is (str/blank? (script-body s))
                      (str label ": <script> tag must have empty inline body")))
                (is (csp-directive-allows? csp "script-src" "https://cloud.umami.is")
                    (str label ": CSP script-src must allow https://cloud.umami.is, got: " csp))
                (is (csp-directive-allows? csp "connect-src" "'self'")
                    (str label ": CSP connect-src must allow 'self', got: " csp))
                (is (csp-directive-allows? csp "connect-src" "https://cloud.umami.is")
                    (str label ": CSP connect-src must allow https://cloud.umami.is, got: " csp))
                (is (csp-directive-allows? csp "connect-src" "https://api-gateway.umami.dev")
                    (str label ": CSP connect-src must allow https://api-gateway.umami.dev, got: " csp))
                (is (csp-directive-allows? csp "connect-src" "https://gateway.umami.is")
                    (str label ": CSP connect-src must allow https://gateway.umami.is, got: " csp))
                (when public?
                  (is (nil? (first-header resp "set-cookie"))
                      (str label ": public response must emit zero Set-Cookie headers")))
                (when (= "/account" path)
                  (let [body-only (or (second (re-find #"(?is)<body\b[^>]*>(.*?)</body>" body)) body)]
                    (is (not (re-find #"(?i)analytics|umami|opt[- ]?out|cookie consent" body-only))
                        "/account must render zero cookie banners and zero in-app analytics opt-out controls"))))))

          (testing "excluded pages and non-HTML endpoints never emit analytics tags"
            (doseq [[label path hdrs]
                    [["Local Google OAuth" "/auth/oauth/google/local?code_challenge=pkce" oauth-hdr]
                     ["Healthcheck" "/healthcheck" {}]]]
              (let [resp (http-req :get (str origin path) hdrs)
                    body (:body resp)]
                (is (= 200 (:status resp)) (str label " (" path ")"))
                (is (not (str/includes? body "umami-analytics.js")) label)
                (is (not (str/includes? body "cloud.umami.is")) label)
                (is (not (str/includes? body "data-website-id")) label))))))))

  (testing "Datastar pages receive provider head elements and scoped CSP when enabled and stay silent when noop"
    (let [umami-provider (analytics-umami/provider {:env "production"
                                                    :analytics/provider "umami"
                                                    :analytics/umami-website-id "datastar-site-1"
                                                    :analytics/umami-domains "app.example.com"})]
      (with-datastar-page umami-provider
        (fn [{:keys [origin]}]
          (let [resp (http-req :get (str origin "/test/analytics-probe"))
                csp (first-header resp "content-security-policy")
                body (:body resp)]
            (is (= 200 (:status resp)))
            (is (str/includes? body "/assets/umami-analytics.js?v="))
            (is (str/includes? body "https://cloud.umami.is/script.js"))
            (is (str/includes? body "data-before-send=\"grainUmamiBeforeSend\""))
            (is (csp-directive-allows? csp "script-src" "https://cloud.umami.is"))
            (is (csp-directive-allows? csp "connect-src" "https://api-gateway.umami.dev")))))
      (with-datastar-page (analytics/noop-provider)
        (fn [{:keys [origin]}]
          (let [resp (http-req :get (str origin "/test/analytics-probe"))
                csp (str (first-header resp "content-security-policy"))
                body (:body resp)]
            (is (= 200 (:status resp)))
            (is (not (str/includes? body "umami-analytics.js")))
            (is (not (str/includes? body "data-website-id")))
            (is (not (str/includes? (str/lower-case csp) "umami")))))))))

;; --- Self-Hosted Umami & Provider Substitution ---

(deftest self-hosted-umami-scopes-csp-without-cloud-gateway-origins
  (with-running-app {:analytics/provider "umami"
                     :analytics/umami-website-id "22222222-3333-4444-8555-666666666666"
                     :analytics/umami-domains "app.example.org"
                     :analytics/umami-script-url "https://analytics.example.org/script.js"
                     :analytics/umami-host-url "https://collect.example.org"}
    (fn [{:keys [origin]}]
      (let [resp (http-req :get (str origin "/"))
            csp (first-header resp "content-security-policy")
            scripts (find-script-tags (:body resp))
            umami-tag (some #(let [t (script-open-tag %)]
                               (when (= "https://analytics.example.org/script.js" (attr-val t "src"))
                                 t))
                            scripts)]
        (is (= 200 (:status resp)))
        (is (some? umami-tag))
        (is (= "https://collect.example.org" (attr-val umami-tag "data-host-url")))
        (is (csp-directive-allows? csp "script-src" "https://analytics.example.org"))
        (is (csp-directive-allows? csp "connect-src" "'self'"))
        (is (csp-directive-allows? csp "connect-src" "https://analytics.example.org"))
        (is (csp-directive-allows? csp "connect-src" "https://collect.example.org"))
        (is (not (csp-directive-allows? csp "connect-src" "https://api-gateway.umami.dev")))
        (is (not (csp-directive-allows? csp "connect-src" "https://gateway.umami.is")))))))

(deftest stub-analytics-provider-substitutes-cleanly-through-http-and-datastar
  (let [stub (analytics/stub-provider {:script-url "https://stub.analytics.example/tracker.js"
                                       :script-origins ["https://stub.analytics.example"]
                                       :connect-origins ["https://stub.analytics.example" "https://ingest.analytics.example"]})]
    (with-running-app {:analytics/provider stub}
      (fn [{:keys [origin]}]
        (let [resp (http-req :get (str origin "/"))
              csp (first-header resp "content-security-policy")
              body (:body resp)]
          (is (= 200 (:status resp)))
          (is (str/includes? body "https://stub.analytics.example/tracker.js"))
          (is (str/includes? body "data-analytics-stub=\"true\""))
          (is (not (str/includes? body "umami-analytics.js")))
          (is (csp-directive-allows? csp "script-src" "https://stub.analytics.example"))
          (is (csp-directive-allows? csp "connect-src" "'self'"))
          (is (csp-directive-allows? csp "connect-src" "https://stub.analytics.example"))
          (is (csp-directive-allows? csp "connect-src" "https://ingest.analytics.example")))))
    (with-datastar-page stub
      (fn [{:keys [origin]}]
        (let [resp (http-req :get (str origin "/test/analytics-probe"))
              csp (first-header resp "content-security-policy")]
          (is (= 200 (:status resp)))
          (is (str/includes? (:body resp) "https://stub.analytics.example/tracker.js"))
          (is (csp-directive-allows? csp "script-src" "https://stub.analytics.example"))
          (is (csp-directive-allows? csp "connect-src" "https://ingest.analytics.example")))))))
