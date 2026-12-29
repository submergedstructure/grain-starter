(ns app.external-identity-deletion-delivery-test
  "Full-stack cross-brick integration tests for post-commit external
   AuthProvider identity deletion automation across user-service,
   auth-provider-stytch, and web-api:
   - Stateless upstream-Grain 5-minute periodic trigger
     :user/retry-external-identity-deletions-tick requires no in-process
     context registry or base wiring, guards each 5-minute period with
     :result/cas to prevent multi-node duplicates, and is acknowledged as a
     no-op with zero Stytch calls when idle.
   - POST /auth/account/delete during a Stytch 503 outage succeeds immediately
     (303 -> /auth/account-deleted), revokes sessions, clears cookies, logs
     secret-free structured Stytch JUL WARNING diagnostics, and retains the
     pending external deletion in :user/external-identity-deletions.
   - Cold restart on SQLite (fresh disposable LMDB cache) recovers the pending
     external deletion once Stytch heals on the next periodic retry trigger,
     never deletes an immediately re-signed-up same-email Account, and makes
     subsequent retry ticks no-op with zero extra Stytch calls once settled.
   - Already-absent 404 Stytch users settle idempotently without WARNING logs
     or infinite retry loops.

   Covered obligations:
   - obligation: contract.SelfServeAuthentication.ImmediateIrreversibleAccountDeletion
   - obligation: rule-success.DeleteAccount
   - obligation: rule-success.RecordExternalIdentityDeleted
   - obligation: surface-actor.BrowserAuthentication
   - obligation: surface-provides.BrowserAuthentication
   - obligation: surface-actor.ExternalIdentityCleanupIntegration
   - obligation: surface-provides.ExternalIdentityCleanupIntegration"
  (:require [ai.obney.grain.event-store-v3.interface :as events]
            [ai.obney.grain.periodic-task.interface :as periodic]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cognitect.transit :as transit]
            [config.core :as config]
            [app.user-service.interface :as users]
            [app.web-api.core :as app])
  (:import [com.sun.net.httpserver HttpHandler HttpServer]
           [java.io ByteArrayInputStream ByteArrayOutputStream]
           [java.net InetSocketAddress URI URLEncoder]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.time Duration Instant]
           [java.util.logging Handler Level LogRecord Logger]))

;; --- HTTP & Event Store Helpers ---

(defn- delete-tree! [dir]
  (when (and dir (.exists (io/file dir)))
    (doseq [file (reverse (file-seq (io/file dir)))]
      (io/delete-file file))))

(defn- wait-until
  [pred timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (if-let [res (pred)]
        res
        (if (< (System/currentTimeMillis) deadline)
          (do (Thread/sleep 100) (recur))
          nil)))))

(defn- url-encode [value]
  (URLEncoder/encode (str value) StandardCharsets/UTF_8))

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

(defn- http-req [client origin method path form jar]
  (let [builder (-> (HttpRequest/newBuilder (URI/create (str origin path)))
                    (.timeout (Duration/ofSeconds 10)))]
    (when-let [hdr (cookie-header jar)]
      (.header builder "Cookie" hdr))
    (when (= :post method)
      (.header builder "Origin" origin)
      (.header builder "Content-Type" "application/x-www-form-urlencoded")
      (.POST builder (HttpRequest$BodyPublishers/ofString (or form ""))))
    (when (= :get method)
      (.GET builder))
    (let [response (.send client (.build builder) (HttpResponse$BodyHandlers/ofString))
          cookies (parse-set-cookies response)]
      {:status (.statusCode response)
       :body (.body response)
       :location (.orElse (.firstValue (.headers response) "location") nil)
       :set-cookies (:raw cookies)
       :cookies (merge-cookies jar (:map cookies))})))

(defn- transit-bytes [value]
  (let [out (ByteArrayOutputStream.)]
    (transit/write (transit/writer out :json) value)
    (.toByteArray out)))

(defn- post-transit [url payload]
  (let [request (-> (HttpRequest/newBuilder (URI/create url))
                    (.timeout (Duration/ofSeconds 5))
                    (.header "Content-Type" "application/transit+json")
                    (.POST (HttpRequest$BodyPublishers/ofByteArray (transit-bytes payload)))
                    .build)
        response (.send (HttpClient/newHttpClient) request (HttpResponse$BodyHandlers/ofByteArray))]
    [(.statusCode response)
     (try
       (transit/read (transit/reader (ByteArrayInputStream. (.body response)) :json))
       (catch Exception _ nil))]))

(defn- read-events [ctx types]
  (into []
        (events/read (:event-store ctx)
                     {:tenant-id (:tenant-id ctx)
                      :types types})))

(defn- retry-trigger-events [ctx]
  (read-events ctx #{:user/external-identity-deletion-retry-triggered}))

(defn- external-deleted-events [ctx]
  (read-events ctx #{:user/external-identity-deleted}))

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
      (f records)
      (finally
        (.removeHandler logger handler)))))

(defn- start-stytch-stub! []
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        state (atom {:delete-mode :ok
                     :next-user-id "stytch-user-1"
                     :next-email "delivery@example.org"
                     :delete-requests []})
        write-json (fn [exchange status payload]
                     (let [bytes (.getBytes (json/write-str payload) StandardCharsets/UTF_8)]
                       (.add (.getResponseHeaders exchange) "Content-Type" "application/json")
                       (.sendResponseHeaders exchange status (alength bytes))
                       (with-open [out (.getResponseBody exchange)]
                         (.write out bytes))))]
    (.createContext
     server "/"
     (reify HttpHandler
       (handle [_ exchange]
         (with-open [exchange exchange]
           (let [path (.getPath (.getRequestURI exchange))
                 raw (slurp (.getRequestBody exchange))
                 body (when (seq raw) (json/read-str raw :key-fn keyword))]
             (cond
               (= path "/v1/otps/email/login_or_create")
               (let [{:keys [next-user-id]} @state]
                 (swap! state assoc :next-email (:email body))
                 (write-json exchange 200 {:email_id "stytch-email-1"
                                           :user_id next-user-id}))

               (= path "/v1/otps/authenticate")
               (let [{:keys [next-user-id next-email]} @state]
                 (if (= "654321" (:code body))
                   (write-json exchange 200
                               {:user_id next-user-id
                                :user {:user_id next-user-id
                                       :emails [{:email_id "stytch-email-1"
                                                 :email next-email
                                                 :verified true}]}})
                   (write-json exchange 401 {:error_message "invalid"})))

               (str/starts-with? path "/v1/users/")
               (let [uid (subs path (count "/v1/users/"))
                     mode (:delete-mode @state)]
                 (swap! state update :delete-requests conj {:user-id uid :mode mode})
                 (case mode
                   :fail-503
                   (write-json exchange 503 {:error_type "service_unavailable"
                                             :error_message "Stytch temporarily unavailable"
                                             :request_id "req-del-outage-503"})

                   :not-found-404
                   (write-json exchange 404 {:error_type "user_not_found"
                                             :error_message "User not found"
                                             :request_id "req-del-404"})

                   (write-json exchange 200 {:user_id uid})))

               :else
               (write-json exchange 404 {})))))))
    (.start server)
    {:server server
     :state state
     :base-url (str "http://127.0.0.1:" (.getPort (.getAddress server)))}))

(defn- otp-sign-in! [req stytch-state email provider-user-id]
  (swap! stytch-state assoc :next-user-id provider-user-id)
  (let [send-res (req :post "/auth/otp/send"
                      (form-body {:email-address email :return-to "/"})
                      {})
        verify-res (req :post "/auth/otp/verify"
                        (form-body {:code "654321"})
                        (:cookies send-res))]
    {:send send-res
     :verify verify-res
     :jar (:cookies verify-res)}))

(defn- emit-retry-tick!
  "Invoke the registered stateless :user/retry-external-identity-deletions-tick handler
   for tick-instant and append its :result/events with :result/cas to ctx's event store."
  [ctx tick-instant]
  (let [tick-handler (get-in @periodic/periodic-trigger-registry*
                             [:user/retry-external-identity-deletions-tick :handler-fn])
        tick-res (tick-handler (:tenant-id ctx) tick-instant)]
    (events/append (:event-store ctx)
                   {:tenant-id (:tenant-id ctx)
                    :events (:result/events tick-res)
                    :cas (:result/cas tick-res)})))

;; --- Full Stack Outage CAS Cold Restart & Idle ---

(deftest full-app-idle-noop-outage-resilience-cas-resignup-and-cold-restart-recovery
  (let [dir (.toFile (Files/createTempDirectory "app-ext-del-delivery-" (make-array FileAttribute 0)))
        db-file (str (io/file dir "events.sqlite"))
        tenant-id (random-uuid)
        stytch-secret "secret-canary-post-commit-delete"
        {:keys [server state base-url]} (start-stytch-stub!)
        client (-> (HttpClient/newBuilder) (.followRedirects HttpClient$Redirect/NEVER) .build)
        start-app! (fn []
                     (app/start
                      (config/load-env
                       {:webserver/http-port 0
                        :webserver/http-host "127.0.0.1"
                        :env "dev"
                        :nrepl-port nil
                        :tenant-id (str tenant-id)
                        :auth/public-origin "http://127.0.0.1:8080"
                        :auth/signing-secret "0123456789abcdef0123456789abcdef"
                        :auth/provider :stytch
                        :stytch/project-id "project-test-post-commit"
                        :stytch/secret stytch-secret
                        :stytch/public-token "public-token-test-post-commit"
                        :stytch/base-url base-url
                        :event-store-conn/type :sqlite
                        :event-store-conn/database-file db-file})))]
    (try
      (testing "idle app runs stateless 5-minute periodic trigger with :result/cas and performs zero Stytch calls when nothing is pending"
        (let [sys0 (start-app!)]
          (try
            (let [ctx0 (::app/context sys0)
                  tick-reg (get @periodic/periodic-trigger-registry*
                                :user/retry-external-identity-deletions-tick)
                  tick-handler (:handler-fn tick-reg)
                  fixed-tick (Instant/parse "2026-12-28T23:00:00Z")]
              (is (ifn? tick-handler)
                  ":user/retry-external-identity-deletions-tick must be registered")
              (is (= {:every 5 :duration :minutes} (:schedule tick-reg)))
              (is (some? (wait-until #(seq (retry-trigger-events ctx0)) 5000))
                  "Interval schedule fires its initial CAS-guarded trigger on startup")
              (let [tick-res (tick-handler (:tenant-id ctx0) fixed-tick)]
                (is (= 1 (count (:result/events tick-res))))
                (is (map? (:result/cas tick-res)))
                (is (nil? (:cognitect.anomalies/category (emit-retry-tick! ctx0 fixed-tick)))
                    "First node CAS append for a 5-minute period must succeed")
                (is (= :cognitect.anomalies/conflict
                       (:cognitect.anomalies/category (emit-retry-tick! ctx0 (.plusSeconds fixed-tick 120))))
                    "Second node CAS append inside the same 5-minute period must conflict")
                (is (nil? (:cognitect.anomalies/category (emit-retry-tick! ctx0 (.plusSeconds fixed-tick 300))))
                    "Next 5-minute period bucket must be admitted"))
              (Thread/sleep 400)
              (is (empty? (:delete-requests @state))
                  "Idle periodic triggers must be acknowledged as no-ops with zero Stytch delete calls"))
            (finally
              (app/stop sys0)))))

      (with-captured-warnings "app.auth-provider-stytch.interface"
        (fn [stytch-warnings]
          (let [email "outage-full-stack@example.org"
                sys1 (start-app!)
                ids (try
                      (let [ctx1 (::app/context sys1)
                            jetty (get-in sys1 [::app/http :ai.obney.grain.webserver.core/server :io.pedestal.http/server])
                            origin (str "http://127.0.0.1:" (.getLocalPort (first (.getConnectors jetty))))
                            req (fn [method path form jar] (http-req client origin method path form jar))
                            login1 (otp-sign-in! req state email "stytch-outage-old-1")
                            jar1 (:jar login1)
                            acct1 (users/account ctx1 email)
                            uid1 (:user-id acct1)]
                        (is (= 303 (:status (:verify login1))))
                        (is (uuid? uid1))
                        (is (= 200 (:status (req :get "/account" nil jar1))))

                        (testing "internal worker query :user/pending-external-identity-deletions rejects external HTTP /query callers"
                          (let [[status _] (post-transit (str origin "/query")
                                                         {:query {:query/name :user/pending-external-identity-deletions}})]
                            (is (contains? #{400 403} status)
                                (str "Internal worker query must reject external HTTP /query callers, got: " status))))

                        (swap! state assoc :delete-mode :fail-503)

                        (let [del-res (req :post "/auth/account/delete"
                                           (form-body {:confirm-delete "DELETE"})
                                           jar1)]
                          (is (= 303 (:status del-res))
                              "POST /auth/account/delete must succeed locally even during Stytch 503 outage")
                          (is (= "/auth/account-deleted" (:location del-res)))
                          (is (= 303 (:status (req :get "/account" nil jar1)))
                              "Old session cookie must stop authenticating immediately during Stytch outage")

                          (testing "periodic retry task returns :result/cas preventing multi-node duplicate appends for the same tick"
                            (let [tick-handler (get-in @periodic/periodic-trigger-registry*
                                                       [:user/retry-external-identity-deletions-tick :handler-fn])
                                  fixed-tick (Instant/parse "2026-12-28T23:30:00Z")
                                  tick-res (when (ifn? tick-handler)
                                             (tick-handler (:tenant-id ctx1) fixed-tick))]
                              (is (= 1 (count (:result/events tick-res)))
                                  (str "Pending external deletion must cause periodic tick to emit 1 trigger event, got: " (pr-str tick-res)))
                              (is (= :user/external-identity-deletion-retry-triggered
                                     (:event/type (first (:result/events tick-res)))))
                              (is (map? (:result/cas tick-res))
                                  "Periodic retry trigger MUST return a :result/cas guard map")
                              (is (fn? (get-in tick-res [:result/cas :predicate-fn]))
                                  "Periodic :result/cas must supply a :predicate-fn")
                              (let [append1 (events/append (:event-store ctx1)
                                                           {:tenant-id (:tenant-id ctx1)
                                                            :events (:result/events tick-res)
                                                            :cas (:result/cas tick-res)})
                                    tick-res-node2 (tick-handler (:tenant-id ctx1) fixed-tick)
                                    append2 (events/append (:event-store ctx1)
                                                           {:tenant-id (:tenant-id ctx1)
                                                            :events (:result/events tick-res-node2)
                                                            :cas (:result/cas tick-res-node2)})]
                                (is (nil? (:cognitect.anomalies/category append1))
                                    (str "First node CAS append for fixed tick must succeed, got: " (pr-str append1)))
                                (is (= :cognitect.anomalies/conflict (:cognitect.anomalies/category append2))
                                    (str "Second node CAS append for the same tick must conflict, got: " (pr-str append2))))))

                          (testing "immediate re-signup with the same email while old cleanup is pending creates a new active Account"
                            (let [login2 (otp-sign-in! req state email "stytch-live-new-2")
                                  acct2 (users/account ctx1 email)]
                              (is (= 303 (:status (:verify login2))))
                              (is (true? (:active acct2)))
                              (is (false? (:deleted acct2)))
                              (is (not= uid1 (:user-id acct2)))
                              (is (= "stytch-live-new-2" (:provider-user-id acct2)))

                              (is (some? (wait-until
                                          #(when (and (some (fn [r] (= "stytch-outage-old-1" (:user-id r)))
                                                            (:delete-requests @state))
                                                      (some (fn [w]
                                                              (and (str/includes? (:message w) "status=503")
                                                                   (str/includes? (:message w) "service_unavailable")
                                                                   (str/includes? (:message w) "req-del-outage-503")))
                                                            @stytch-warnings))
                                             true)
                                          12000))
                                  "Stytch 503 outage must emit structured secret-free JUL WARNING diagnostics during background cleanup")
                              (doseq [{:keys [message]} @stytch-warnings]
                                (is (not (str/includes? (str message) stytch-secret))
                                    "Stytch warning logs must never leak the Stytch secret"))
                              (is (empty? (external-deleted-events ctx1))
                                  "Failed Stytch 503 cleanup must not emit :user/external-identity-deleted")
                              {:uid1 uid1 :uid2 (:user-id acct2)}))))
                      (finally
                        (app/stop sys1)))]

            (testing "cold restart on SQLite with fresh LMDB cache recovers pending deletion on the next periodic retry tick, preserves new Account, and no-ops subsequent retries once settled"
              (swap! state assoc :delete-mode :ok)
              (let [sys2 (start-app!)]
                (try
                  (let [ctx2 (::app/context sys2)
                        next-period (Instant/parse "2026-12-28T23:35:00Z")]
                    (is (nil? (:cognitect.anomalies/category (emit-retry-tick! ctx2 next-period)))
                        "Next 5-minute periodic retry tick must append cleanly on cold-restarted app")
                    (is (some? (wait-until
                                #(when (some (fn [e]
                                               (and (= (:uid1 ids) (:user-id e))
                                                    (= "stytch-outage-old-1" (:provider-user-id e))))
                                             (external-deleted-events ctx2))
                                   true)
                                10000))
                        "Cold-restarted app must retry pending external deletion on periodic tick and confirm :user/external-identity-deleted")
                    (is (not-any? #(= "stytch-live-new-2" (:user-id %)) (:delete-requests @state))
                        "Post-commit retry of old Account must NEVER delete the re-signed-up Account's Stytch user")
                    (let [acct-after (users/account ctx2 email)]
                      (is (= (:uid2 ids) (:user-id acct-after)))
                      (is (true? (:active acct-after)))
                      (is (false? (:deleted acct-after)))
                      (is (= "stytch-live-new-2" (:provider-user-id acct-after))))
                    (let [calls-after-settled (count (:delete-requests @state))]
                      (is (nil? (:cognitect.anomalies/category
                                 (emit-retry-tick! ctx2 (Instant/parse "2026-12-28T23:40:00Z")))))
                      (Thread/sleep 500)
                      (is (= calls-after-settled (count (:delete-requests @state)))
                          "Once settled, subsequent periodic retry ticks must no-op with zero extra Stytch delete calls")))
                  (finally
                    (app/stop sys2))))))))
      (finally
        (.stop server 0)
        (delete-tree! dir)))))

;; --- Stytch 404 Idempotency ---

(deftest stytch-404-already-deleted-settles-idempotently-without-warnings-or-infinite-retries
  (let [dir (.toFile (Files/createTempDirectory "app-ext-del-404-" (make-array FileAttribute 0)))
        db-file (str (io/file dir "events.sqlite"))
        {:keys [server state base-url]} (start-stytch-stub!)
        client (-> (HttpClient/newBuilder) (.followRedirects HttpClient$Redirect/NEVER) .build)
        sys (app/start
             (config/load-env
              {:webserver/http-port 0
               :webserver/http-host "127.0.0.1"
               :env "dev"
               :nrepl-port nil
               :auth/public-origin "http://127.0.0.1:8080"
               :auth/signing-secret "0123456789abcdef0123456789abcdef"
               :auth/provider :stytch
               :stytch/project-id "project-test-404"
               :stytch/secret "secret-test-404"
               :stytch/public-token "public-token-test-404"
               :stytch/base-url base-url
               :event-store-conn/type :sqlite
               :event-store-conn/database-file db-file}))]
    (try
      (let [ctx (::app/context sys)
            jetty (get-in sys [::app/http :ai.obney.grain.webserver.core/server :io.pedestal.http/server])
            origin (str "http://127.0.0.1:" (.getLocalPort (first (.getConnectors jetty))))
            req (fn [method path form jar] (http-req client origin method path form jar))]

        (testing "Stytch 404 on DELETE /v1/users/:id settles idempotently with zero warnings and no retry loop"
          (with-captured-warnings "app.auth-provider-stytch.interface"
            (fn [warnings]
              (let [email "gone-404@example.org"
                    login (otp-sign-in! req state email "stytch-already-deleted-404")
                    uid (:user-id (users/account ctx email))]
                (swap! state assoc :delete-mode :not-found-404)
                (let [del-res (req :post "/auth/account/delete"
                                   (form-body {:confirm-delete "DELETE"})
                                   (:jar login))]
                  (is (= 303 (:status del-res)))
                  (is (= "/auth/account-deleted" (:location del-res)))
                  (is (some? (wait-until
                              #(when (some (fn [e]
                                             (and (= uid (:user-id e))
                                                  (= "stytch-already-deleted-404" (:provider-user-id e))))
                                           (external-deleted-events ctx))
                                 true)
                              8000))
                      "Stytch 404 user must settle idempotently via :user/external-identity-deleted")
                  (is (empty? @warnings)
                      (str "Already-absent 404 Stytch user must not log a WARNING, got: " (pr-str @warnings)))
                  (let [calls-after-settle (count (filter #(= "stytch-already-deleted-404" (:user-id %))
                                                          (:delete-requests @state)))]
                    (is (= 1 calls-after-settle))
                    (is (nil? (:cognitect.anomalies/category
                               (emit-retry-tick! ctx (Instant/parse "2026-12-28T23:45:00Z")))))
                    (Thread/sleep 500)
                    (is (= calls-after-settle
                           (count (filter #(= "stytch-already-deleted-404" (:user-id %))
                                          (:delete-requests @state))))
                        "Settled 404 Stytch deletion must never retry infinitely"))))))))
      (finally
        (app/stop sys)
        (.stop server 0)
        (delete-tree! dir)))))
