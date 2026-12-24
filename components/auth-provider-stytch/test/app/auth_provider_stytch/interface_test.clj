(ns app.auth-provider-stytch.interface-test
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [app.auth-provider.interface :as auth-provider]
            [app.auth-provider-stytch.interface :as stytch]
            [app.email.interface :as email])
  (:import [com.sun.net.httpserver HttpHandler HttpServer]
           [java.net InetSocketAddress]
           [java.nio.charset StandardCharsets]
           [java.util Base64]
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

(defn- write-json [exchange status payload]
  (let [bytes (.getBytes (json/write-str payload) StandardCharsets/UTF_8)]
    (.add (.getResponseHeaders exchange) "Content-Type" "application/json")
    (.sendResponseHeaders exchange status (alength bytes))
    (with-open [out (.getResponseBody exchange)]
      (.write out bytes))))

(deftest stytch-rest-endpoints-and-error-handling
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        requests (atom [])
        state (atom {:otp-send-status 200
                     :otp-auth-status 200
                     :otp-verified true
                     :oauth-auth-status 200
                     :oauth-verified true
                     :delete-status 200})
        base-url (str "http://127.0.0.1:" (.getPort (.getAddress server)))
        expected-auth (str "Basic " (.encodeToString (Base64/getEncoder)
                                                     (.getBytes "proj-1:sec-1" StandardCharsets/UTF_8)))]
    (.createContext
     server "/"
     (reify HttpHandler
       (handle [_ exchange]
         (with-open [exchange exchange]
           (let [method (.getRequestMethod exchange)
                 path (.getPath (.getRequestURI exchange))
                 auth (.getFirst (.getRequestHeaders exchange) "Authorization")
                 raw (slurp (.getRequestBody exchange))
                 body (when (seq raw) (json/read-str raw :key-fn keyword))]
             (swap! requests conj {:method method :path path :auth auth :body body})
             (cond
               (= path "/v1/otps/email/login_or_create")
               (let [status (:otp-send-status @state)]
                 (write-json exchange status
                             (if (= 200 status)
                               {:email_id "email-test-1" :user_id "user-test-1"}
                               {:error_message "rate limit"})))

               (= path "/v1/otps/authenticate")
               (let [status (:otp-auth-status @state)]
                 (write-json exchange status
                             (if (= 200 status)
                               {:user_id "user-test-1"
                                :user {:user_id "user-test-1"
                                       :emails [{:email_id "email-test-1"
                                                 :email "user@example.org"
                                                 :verified (:otp-verified @state)}]}}
                               {:error_message "invalid code"})))

               (= path "/v1/oauth/authenticate")
               (let [status (:oauth-auth-status @state)]
                 (write-json exchange status
                             (if (= 200 status)
                               {:user_id "user-test-1"
                                :user {:user_id "user-test-1"
                                       :emails [{:email_id "email-test-1"
                                                 :email "user@example.org"
                                                 :verified (:oauth-verified @state)}]}}
                               {:error_message "bad token"})))

               (str/starts-with? path "/v1/users/")
               (write-json exchange (:delete-status @state) {:user_id "user-test-1"})

               :else
               (write-json exchange 404 {:error_message "not found"})))))))
    (.start server)
    (try
      (let [p (stytch/provider {:project-id "proj-1"
                                :secret "sec-1"
                                :public-token "pub-token-1"
                                :base-url base-url})]
        (is (auth-provider/provider? p))
        (is (= :stytch (auth-provider/provider-kind p)))

        (testing "google OAuth start URL encodes public_token, redirect URLs, PKCE challenge, and provider_prompt=select_account without state"
          (let [url (auth-provider/google-oauth-start-url
                     p {:callback-url "https://app.example.org/auth/oauth/google/callback"
                        :code-challenge "abc123challenge"})]
            (is (str/starts-with? url (str base-url "/v1/public/oauth/google/start?")))
            (is (str/includes? url "public_token=pub-token-1"))
            (is (str/includes? url "login_redirect_url=https%3A%2F%2Fapp.example.org%2Fauth%2Foauth%2Fgoogle%2Fcallback"))
            (is (str/includes? url "signup_redirect_url=https%3A%2F%2Fapp.example.org%2Fauth%2Foauth%2Fgoogle%2Fcallback"))
            (is (str/includes? url "code_challenge=abc123challenge"))
            (is (str/includes? url "provider_prompt=select_account"))
            (is (not (str/includes? url "state=")))))

        (testing "email OTP send and verify use Basic Auth and require verified email"
          (is (= {:method-id "email-test-1" :provider-user-id "user-test-1"}
                 (auth-provider/send-email-otp! p {:email "user@example.org" :expiration-minutes 10})))
          (is (= expected-auth (:auth (last @requests))))
          (is (= {:email "user@example.org" :email-verified? true :provider-user-id "user-test-1"}
                 (auth-provider/authenticate-email-otp! p {:method-id "email-test-1" :code "123456"})))
          (swap! state assoc :otp-auth-status 401)
          (is (nil? (auth-provider/authenticate-email-otp! p {:method-id "email-test-1" :code "000000"})))
          (swap! state assoc :otp-auth-status 200 :otp-verified false)
          (is (nil? (auth-provider/authenticate-email-otp! p {:method-id "email-test-1" :code "123456"})))
          (swap! state assoc :otp-send-status 429)
          (is (= :rate-limited
                 (try
                   (auth-provider/send-email-otp! p {:email "user@example.org"})
                   nil
                   (catch clojure.lang.ExceptionInfo ex
                     (:auth-provider/category (ex-data ex)))))))

        (testing "google OAuth token exchange forwards code_verifier and rejects unverified emails"
          (is (= {:email "user@example.org" :email-verified? true :provider-user-id "user-test-1"}
                 (auth-provider/authenticate-oauth! p {:token "oauth-tok" :code-verifier "verifier-1"})))
          (is (= {:token "oauth-tok" :code_verifier "verifier-1"} (:body (last @requests))))
          (swap! state assoc :oauth-verified false)
          (is (nil? (auth-provider/authenticate-oauth! p {:token "oauth-tok" :code-verifier "verifier-1"})))
          (swap! state assoc :oauth-verified true :oauth-auth-status 400)
          (is (nil? (auth-provider/authenticate-oauth! p {:token "bad-tok" :code-verifier "verifier-1"}))))

        (testing "user deletion treats 200 and 404 as deleted and throws unavailable on 503"
          (is (= {:deleted true} (auth-provider/delete-user! p "user-test-1")))
          (is (= "DELETE" (:method (last @requests))))
          (is (= "/v1/users/user-test-1" (:path (last @requests))))
          (swap! state assoc :delete-status 404)
          (is (= {:deleted true} (auth-provider/delete-user! p "user-test-1")))
          (swap! state assoc :delete-status 503)
          (is (= :unavailable
                 (try
                   (auth-provider/delete-user! p "user-test-1")
                   nil
                   (catch clojure.lang.ExceptionInfo ex
                     (:auth-provider/category (ex-data ex))))))))
      (finally (.stop server 0)))))

;; --- OAuth Failure Diagnostic Logging ---

(deftest authenticate-oauth-emits-secret-free-structured-warning-logs
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        response-spec (atom {:status 200 :body {}})
        base-url (str "http://127.0.0.1:" (.getPort (.getAddress server)))
        secret-canary "stytch-secret-canary-xyz"
        token-canary "oauth-token-canary-xyz"
        verifier-canary "pkce-verifier-canary-xyz"
        assert-secret-free (fn [warnings]
                             (doseq [{:keys [message]} warnings
                                     canary [secret-canary token-canary verifier-canary "Basic "]]
                               (is (not (str/includes? (str message) canary))
                                   (str "Stytch warning must never leak secrets or tokens: " message))))]
    (.createContext
     server "/"
     (reify HttpHandler
       (handle [_ exchange]
         (with-open [exchange exchange]
           (let [{:keys [status body]} @response-spec]
             (write-json exchange status body))))))
    (.start server)
    (try
      (let [p (stytch/provider {:project-id "proj-diag-1"
                                :secret secret-canary
                                :public-token "pub-diag-1"
                                :base-url base-url})]
        (testing "400, 401, and 404 responses log HTTP status, error_type, error_message, and request_id without leaking secrets"
          (doseq [[status error-type error-message request-id]
                  [[400 "oauth_token_not_found" "OAuth token was already used or expired." "req-400-abc"]
                   [401 "pkce_mismatch" "PKCE verifier mismatch." "req-401-def"]
                   [404 "oauth_not_found" "OAuth token not found." "req-404-ghi"]]]
            (reset! response-spec {:status status
                                   :body {:error_type error-type
                                          :error_message error-message
                                          :request_id request-id}})
            (let [{:keys [result warnings]}
                  (with-captured-warnings "app.auth-provider-stytch"
                    #(auth-provider/authenticate-oauth! p {:token token-canary
                                                           :code-verifier verifier-canary}))]
              (is (nil? result))
              (is (pos? (count warnings)) (str "Expected warning for HTTP " status))
              (is (some (fn [{:keys [message]}]
                          (let [text (str message)]
                            (and (str/includes? text (str status))
                                 (str/includes? text error-type)
                                 (str/includes? text error-message)
                                 (str/includes? text request-id))))
                        warnings)
                  (pr-str warnings))
              (assert-secret-free warnings))))

        (testing "2xx response missing user_id logs warning with reason and request_id without leaking secrets"
          (reset! response-spec {:status 200
                                 :body {:request_id "req-200-no-uid"
                                        :user {:emails [{:email_id "email-1"
                                                         :email "user@example.org"
                                                         :verified true}]}}})
          (let [{:keys [result warnings]}
                (with-captured-warnings "app.auth-provider-stytch"
                  #(auth-provider/authenticate-oauth! p {:token token-canary
                                                         :code-verifier verifier-canary}))]
            (is (nil? result))
            (is (pos? (count warnings)))
            (is (some (fn [{:keys [message]}]
                        (let [text (str message)]
                          (and (str/includes? text "missing-user-id")
                               (str/includes? text "req-200-no-uid"))))
                      warnings)
                (pr-str warnings))
            (assert-secret-free warnings)))

        (testing "2xx response without verified email logs warning with reason and request_id without leaking secrets"
          (reset! response-spec {:status 200
                                 :body {:request_id "req-200-unverified"
                                        :user_id "user-test-1"
                                        :user {:user_id "user-test-1"
                                               :emails [{:email_id "email-1"
                                                         :email "user@example.org"
                                                         :verified false}]}}})
          (let [{:keys [result warnings]}
                (with-captured-warnings "app.auth-provider-stytch"
                  #(auth-provider/authenticate-oauth! p {:token token-canary
                                                         :code-verifier verifier-canary}))]
            (is (nil? result))
            (is (pos? (count warnings)))
            (is (some (fn [{:keys [message]}]
                        (let [text (str message)]
                          (and (str/includes? text "unverified-email")
                               (str/includes? text "req-200-unverified"))))
                      warnings)
                (pr-str warnings))
            (assert-secret-free warnings)))

        (testing "503 response throws unavailable and logs structured warning without leaking secrets"
          (reset! response-spec {:status 503
                                 :body {:error_type "service_unavailable"
                                        :error_message "OAuth backend unavailable."
                                        :request_id "req-oauth-503"}})
          (let [{:keys [result warnings]}
                (with-captured-warnings "app.auth-provider-stytch"
                  #(try
                     (auth-provider/authenticate-oauth! p {:token token-canary
                                                           :code-verifier verifier-canary})
                     nil
                     (catch clojure.lang.ExceptionInfo ex
                       (:auth-provider/category (ex-data ex)))))]
            (is (= :unavailable result))
            (is (some (fn [{:keys [message]}]
                        (let [text (str message)]
                          (and (str/includes? text "503")
                               (str/includes? text "service_unavailable")
                               (str/includes? text "OAuth backend unavailable.")
                               (str/includes? text "req-oauth-503"))))
                      warnings)
                (pr-str warnings))
            (assert-secret-free warnings))))
      (finally (.stop server 0)))))

;; --- OTP and User Delete Diagnostic Logging ---

(deftest otp-and-user-delete-emit-secret-free-structured-warning-logs
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        response-spec (atom {:status 200 :body {}})
        base-url (str "http://127.0.0.1:" (.getPort (.getAddress server)))
        secret-canary "stytch-secret-canary-xyz"
        public-token-canary "pub-token-canary-xyz"
        email-canary "secret-user@example.org"
        otp-code-canary "847291"
        assert-secret-free (fn [warnings]
                             (doseq [{:keys [message]} warnings
                                     canary [secret-canary public-token-canary email-canary otp-code-canary "Basic "]]
                               (is (not (str/includes? (str message) canary))
                                   (str "Stytch warning must never leak secrets, codes, or emails: " message))))
        has-structured-warning? (fn [warnings status error-type error-message request-id]
                                  (boolean
                                   (some (fn [{:keys [message]}]
                                           (let [text (str message)]
                                             (and (str/includes? text (str status))
                                                  (str/includes? text error-type)
                                                  (str/includes? text error-message)
                                                  (str/includes? text request-id))))
                                         warnings)))]
    (.createContext
     server "/"
     (reify HttpHandler
       (handle [_ exchange]
         (with-open [exchange exchange]
           (let [{:keys [status body]} @response-spec]
             (write-json exchange status body))))))
    (.start server)
    (try
      (let [p (stytch/provider {:project-id "proj-diag-2"
                                :secret secret-canary
                                :public-token public-token-canary
                                :base-url base-url})]
        (testing "send-email-otp! logs structured secret-free warnings on non-2xx and incomplete 2xx responses"
          (doseq [[status error-type error-message request-id expected-category]
                  [[400 "invalid_email" "Email address is invalid." "req-otp-send-400" :invalid]
                   [429 "rate_limit_exceeded" "Too many OTP sends." "req-otp-send-429" :rate-limited]
                   [503 "service_unavailable" "OTP delivery down." "req-otp-send-503" :unavailable]]]
            (reset! response-spec {:status status
                                   :body {:error_type error-type
                                          :error_message error-message
                                          :request_id request-id}})
            (let [{:keys [result warnings]}
                  (with-captured-warnings "app.auth-provider-stytch"
                    #(try
                       (auth-provider/send-email-otp! p {:email email-canary :expiration-minutes 10})
                       nil
                       (catch clojure.lang.ExceptionInfo ex
                         (:auth-provider/category (ex-data ex)))))]
              (is (= expected-category result) (str "HTTP " status))
              (is (has-structured-warning? warnings status error-type error-message request-id)
                  (pr-str warnings))
              (assert-secret-free warnings)))

          (reset! response-spec {:status 200
                                 :body {:request_id "req-otp-send-200-incomplete"
                                        :user_id "user-1"}})
          (let [{:keys [result warnings]}
                (with-captured-warnings "app.auth-provider-stytch"
                  #(try
                     (auth-provider/send-email-otp! p {:email email-canary :expiration-minutes 10})
                     nil
                     (catch clojure.lang.ExceptionInfo ex
                       (:auth-provider/category (ex-data ex)))))]
            (is (= :unavailable result))
            (is (some (fn [{:keys [message]}]
                        (let [text (str message)]
                          (and (str/includes? text "200")
                               (str/includes? text "req-otp-send-200-incomplete"))))
                      warnings)
                (pr-str warnings))
            (assert-secret-free warnings)))

        (testing "authenticate-email-otp! logs structured secret-free warnings on non-2xx and incomplete 2xx responses"
          (doseq [[status error-type error-message request-id]
                  [[400 "otp_code_invalid" "Invalid OTP code." "req-otp-auth-400"]
                   [401 "otp_code_expired" "Expired OTP code." "req-otp-auth-401"]
                   [404 "otp_code_not_found" "OTP code not found." "req-otp-auth-404"]]]
            (reset! response-spec {:status status
                                   :body {:error_type error-type
                                          :error_message error-message
                                          :request_id request-id}})
            (let [{:keys [result warnings]}
                  (with-captured-warnings "app.auth-provider-stytch"
                    #(auth-provider/authenticate-email-otp! p {:method-id "email-method-1"
                                                               :code otp-code-canary}))]
              (is (nil? result) (str "HTTP " status))
              (is (has-structured-warning? warnings status error-type error-message request-id)
                  (pr-str warnings))
              (assert-secret-free warnings)))

          (doseq [[status error-type error-message request-id expected-category]
                  [[429 "rate_limit_exceeded" "Too many OTP attempts." "req-otp-auth-429" :rate-limited]
                   [503 "service_unavailable" "OTP verification down." "req-otp-auth-503" :unavailable]]]
            (reset! response-spec {:status status
                                   :body {:error_type error-type
                                          :error_message error-message
                                          :request_id request-id}})
            (let [{:keys [result warnings]}
                  (with-captured-warnings "app.auth-provider-stytch"
                    #(try
                       (auth-provider/authenticate-email-otp! p {:method-id "email-method-1"
                                                                 :code otp-code-canary})
                       nil
                       (catch clojure.lang.ExceptionInfo ex
                         (:auth-provider/category (ex-data ex)))))]
              (is (= expected-category result) (str "HTTP " status))
              (is (has-structured-warning? warnings status error-type error-message request-id)
                  (pr-str warnings))
              (assert-secret-free warnings)))

          (doseq [[request-id body]
                  [["req-otp-auth-200-no-uid"
                    {:request_id "req-otp-auth-200-no-uid"
                     :user {:emails [{:email_id "email-method-1"
                                      :email email-canary
                                      :verified true}]}}]
                   ["req-otp-auth-200-unverified"
                    {:request_id "req-otp-auth-200-unverified"
                     :user_id "user-1"
                     :user {:user_id "user-1"
                            :emails [{:email_id "email-method-1"
                                      :email email-canary
                                      :verified false}]}}]]]
            (reset! response-spec {:status 200 :body body})
            (let [{:keys [result warnings]}
                  (with-captured-warnings "app.auth-provider-stytch"
                    #(auth-provider/authenticate-email-otp! p {:method-id "email-method-1"
                                                               :code otp-code-canary}))]
              (is (nil? result) request-id)
              (is (some (fn [{:keys [message]}]
                          (let [text (str message)]
                            (and (str/includes? text "200")
                                 (str/includes? text request-id))))
                        warnings)
                  (pr-str warnings))
              (assert-secret-free warnings))))

        (testing "delete-user! stays silent on 200 and expected 404, and logs structured secret-free warnings on other errors"
          (reset! response-spec {:status 200 :body {:user_id "user-del-1" :request_id "req-del-200"}})
          (let [{:keys [result warnings]}
                (with-captured-warnings "app.auth-provider-stytch"
                  #(auth-provider/delete-user! p "user-del-1"))]
            (is (= {:deleted true} result))
            (is (empty? warnings)))

          (reset! response-spec {:status 404
                                 :body {:error_type "user_not_found"
                                        :error_message "User not found."
                                        :request_id "req-del-404"}})
          (let [{:keys [result warnings]}
                (with-captured-warnings "app.auth-provider-stytch"
                  #(auth-provider/delete-user! p "user-del-404"))]
            (is (= {:deleted true} result))
            (is (empty? warnings) "Expected 404 on delete must not emit a warning"))

          (doseq [[status error-type error-message request-id]
                  [[401 "unauthorized" "Invalid project credentials." "req-del-401"]
                   [500 "internal_error" "Internal server error." "req-del-500"]
                   [503 "service_unavailable" "Delete endpoint unavailable." "req-del-503"]]]
            (reset! response-spec {:status status
                                   :body {:error_type error-type
                                          :error_message error-message
                                          :request_id request-id}})
            (let [{:keys [result warnings]}
                  (with-captured-warnings "app.auth-provider-stytch"
                    #(try
                       (auth-provider/delete-user! p "user-del-err")
                       nil
                       (catch clojure.lang.ExceptionInfo ex
                         (:auth-provider/category (ex-data ex)))))]
              (is (= :unavailable result) (str "HTTP " status))
              (is (has-structured-warning? warnings status error-type error-message request-id)
                  (pr-str warnings))
              (assert-secret-free warnings)))))
      (finally (.stop server 0)))

    (testing "transport failure on delete-user! throws unavailable and logs a secret-free warning"
      (let [unreachable-p (stytch/provider {:project-id "proj-diag-3"
                                            :secret secret-canary
                                            :public-token public-token-canary
                                            :base-url base-url})
            {:keys [result warnings]}
            (with-captured-warnings "app.auth-provider-stytch"
              #(try
                 (auth-provider/delete-user! unreachable-p "user-del-transport")
                 nil
                 (catch clojure.lang.ExceptionInfo ex
                   (:auth-provider/category (ex-data ex)))))]
        (is (= :unavailable result))
        (is (pos? (count warnings)))
        (assert-secret-free warnings)))))

;; --- Custom EmailSender OTP Delivery with Stytch OAuth ---

(deftest stytch-provider-with-custom-email-sender-delivers-otps-and-keeps-stytch-oauth
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        stytch-requests (atom [])
        base-url (str "http://127.0.0.1:" (.getPort (.getAddress server)))
        now (atom 1700000000)
        recorder (email/recording-sender)]
    (.createContext
     server "/"
     (reify HttpHandler
       (handle [_ exchange]
         (with-open [exchange exchange]
           (let [method (.getRequestMethod exchange)
                 path (.getPath (.getRequestURI exchange))
                 raw (slurp (.getRequestBody exchange))
                 body (when (seq raw) (json/read-str raw :key-fn keyword))]
             (swap! stytch-requests conj {:method method :path path :body body})
             (cond
               (= path "/v1/oauth/authenticate")
               (write-json exchange 200
                           {:user_id "user-stytch-oauth-1"
                            :user {:user_id "user-stytch-oauth-1"
                                   :emails [{:email_id "email-oauth-1"
                                             :email "user@example.org"
                                             :verified true}]}})

               (str/starts-with? path "/v1/users/")
               (write-json exchange 200 {:user_id "user-stytch-oauth-1"})

               :else
               (write-json exchange 500 {:error_message "unexpected stytch otp call"})))))))
    (.start server)
    (try
      (let [p (stytch/provider {:project-id "proj-custom-1"
                                :secret "sec-custom-1"
                                :public-token "pub-custom-1"
                                :base-url base-url
                                :email-sender recorder
                                :otp-from "Grain Starter <auth@example.com>"
                                :otp-reply-to "support@example.com"
                                :otp-clock #(deref now)
                                :otp-max-attempts 3
                                :otp-resend-cooldown-seconds 60
                                :otp-max-sends-per-hour 4})]
        (testing "send-email-otp! delivers via EmailSender without calling Stytch OTP endpoints and verifies once"
          (let [{:keys [method-id provider-user-id]}
                (auth-provider/send-email-otp! p {:email "  User@Example.org " :expiration-minutes 10})
                sent (email/last-message recorder)
                code (second (re-find #"Your Grain Starter sign-in code: (\d{6})" (:subject sent)))]
            (is (string? method-id))
            (is (nil? provider-user-id))
            (is (empty? @stytch-requests))
            (is (= "Grain Starter <auth@example.com>" (:from sent)))
            (is (= "user@example.org" (:to sent)))
            (is (= "support@example.com" (:reply-to sent)))
            (is (re-matches #"\d{6}" (or code "")))
            (is (nil? (auth-provider/authenticate-email-otp! p {:method-id method-id :code "000000"})))
            (is (= {:email "user@example.org" :email-verified? true}
                   (auth-provider/authenticate-email-otp! p {:method-id method-id :code code})))
            (is (nil? (auth-provider/authenticate-email-otp! p {:method-id method-id :code code}))
                "OTP code must be single-use")))

        (testing "server-side resend cooldown and delivery failure rollback"
          (is (= :rate-limited
                 (try
                   (auth-provider/send-email-otp! p {:email "user@example.org" :expiration-minutes 10})
                   nil
                   (catch clojure.lang.ExceptionInfo ex
                     (:auth-provider/category (ex-data ex))))))
          (swap! now + 61)
          (email/set-fail-category! recorder :unavailable)
          (is (= :unavailable
                 (try
                   (auth-provider/send-email-otp! p {:email "user@example.org" :expiration-minutes 10})
                   nil
                   (catch clojure.lang.ExceptionInfo ex
                     (:auth-provider/category (ex-data ex))))))
          (email/set-fail-category! recorder nil)
          (let [{:keys [method-id]}
                (auth-provider/send-email-otp! p {:email "user@example.org" :expiration-minutes 10})]
            (is (string? method-id) "Failed email send must not burn resend cooldown")))

        (testing "expiration invalidates code after TTL"
          (swap! now + 61)
          (let [{:keys [method-id]}
                (auth-provider/send-email-otp! p {:email "expire@example.org" :expiration-minutes 10})
                code (second (re-find #"(\d{6})" (:subject (email/last-message recorder))))]
            (swap! now + 600)
            (is (nil? (auth-provider/authenticate-email-otp! p {:method-id method-id :code code})))))

        (testing "exceeding max verification attempts locks out and burns the challenge"
          (let [{:keys [method-id]}
                (auth-provider/send-email-otp! p {:email "lockout@example.org" :expiration-minutes 10})
                code (second (re-find #"(\d{6})" (:subject (email/last-message recorder))))
                wrong (if (= "000000" code) "999999" "000000")]
            (is (nil? (auth-provider/authenticate-email-otp! p {:method-id method-id :code wrong})))
            (is (nil? (auth-provider/authenticate-email-otp! p {:method-id method-id :code wrong})))
            (is (= :rate-limited
                   (try
                     (auth-provider/authenticate-email-otp! p {:method-id method-id :code wrong})
                     nil
                     (catch clojure.lang.ExceptionInfo ex
                       (:auth-provider/category (ex-data ex))))))
            (is (nil? (auth-provider/authenticate-email-otp! p {:method-id method-id :code code}))
                "Burned challenge must not verify even with the original code")))

        (testing "Google OAuth and Stytch user deletion remain on Stytch Consumer Auth"
          (is (= {:email "user@example.org"
                  :email-verified? true
                  :provider-user-id "user-stytch-oauth-1"}
                 (auth-provider/authenticate-oauth! p {:token "oauth-tok" :code-verifier "verifier-1"})))
          (is (= {:deleted true} (auth-provider/delete-user! p nil)))
          (is (= {:deleted true} (auth-provider/delete-user! p "user-stytch-oauth-1")))
          (is (= #{"/v1/oauth/authenticate" "/v1/users/user-stytch-oauth-1"}
                 (set (map :path @stytch-requests))))))
      (finally (.stop server 0)))))
