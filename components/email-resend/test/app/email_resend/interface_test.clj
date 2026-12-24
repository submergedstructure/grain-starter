(ns app.email-resend.interface-test
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [app.email.interface :as email]
            [app.email-resend.interface :as resend])
  (:import [com.sun.net.httpserver HttpHandler HttpServer]
           [java.net InetSocketAddress]
           [java.nio.charset StandardCharsets]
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

(deftest resend-sender-posts-email-payload-and-handles-errors-without-leaking-secrets
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        requests (atom [])
        response-spec (atom {:status 200 :body {:id "re-msg-123"}})
        base-url (str "http://127.0.0.1:" (.getPort (.getAddress server)))
        api-key-canary "re_secret_canary_987654321"
        otp-code-canary "739204"
        recipient-canary "secret-user@example.org"
        assert-secret-free (fn [warnings]
                             (doseq [{:keys [message]} warnings
                                     canary [api-key-canary otp-code-canary recipient-canary "Bearer "]]
                               (is (not (str/includes? (str message) canary))
                                   (str "Resend warning must never leak API key, recipient, or OTP code: " message))))]
    (.createContext
     server "/"
     (reify HttpHandler
       (handle [_ exchange]
         (with-open [exchange exchange]
           (let [method (.getRequestMethod exchange)
                 path (.getPath (.getRequestURI exchange))
                 auth (.getFirst (.getRequestHeaders exchange) "Authorization")
                 raw (slurp (.getRequestBody exchange))
                 body (when (seq raw) (json/read-str raw :key-fn keyword))
                 {:keys [status] resp-body :body} @response-spec]
             (swap! requests conj {:method method :path path :auth auth :body body})
             (write-json exchange status resp-body))))))
    (.start server)
    (try
      (let [s (resend/sender {:api-key api-key-canary
                              :base-url base-url})
            msg (email/otp-email-message {:to recipient-canary
                                          :code otp-code-canary
                                          :expiration-minutes 10})]
        (is (email/sender? s))
        (is (= :resend (email/sender-kind s)))

        (testing "200 response sends Bearer auth and expected JSON fields and returns :message-id"
          (let [{:keys [result warnings]}
                (with-captured-warnings "app.email-resend"
                  #(email/send-email! s msg))
                req (last @requests)]
            (is (= {:message-id "re-msg-123"} result))
            (is (empty? warnings))
            (is (= "POST" (:method req)))
            (is (= "/emails" (:path req)))
            (is (= (str "Bearer " api-key-canary) (:auth req)))
            (is (= "Grain Starter <auth@example.com>" (get-in req [:body :from])))
            (is (= [recipient-canary] (get-in req [:body :to])))
            (is (= "support@example.com" (get-in req [:body :reply_to])))
            (is (= (str "Your Grain Starter sign-in code: " otp-code-canary) (get-in req [:body :subject])))
            (is (str/includes? (get-in req [:body :text]) otp-code-canary))
            (is (str/includes? (get-in req [:body :html]) otp-code-canary))))

        (testing "error HTTP statuses map cleanly and log secret-free structured warnings"
          (doseq [[status err-name err-msg expected-category]
                  [[400 "validation_error" "Invalid from address" :invalid]
                   [422 "validation_error" "Recipient invalid" :invalid]
                   [429 "rate_limit_exceeded" "Too many requests" :rate-limited]
                   [401 "invalid_api_key" "API key is invalid" :unavailable]
                   [503 "application_error" "Temporary outage" :unavailable]]]
            (reset! response-spec {:status status
                                   :body {:name err-name :message err-msg}})
            (let [{:keys [result warnings]}
                  (with-captured-warnings "app.email-resend"
                    #(try
                       (email/send-email! s msg)
                       nil
                       (catch clojure.lang.ExceptionInfo ex
                         (:email/category (ex-data ex)))))]
              (is (= expected-category result) (str "HTTP " status))
              (is (some (fn [{:keys [message]}]
                          (let [text (str message)]
                            (and (str/includes? text (str status))
                                 (str/includes? text err-name)
                                 (str/includes? text err-msg))))
                        warnings)
                  (pr-str warnings))
              (assert-secret-free warnings))))

        (testing "2xx response missing :id throws :unavailable and logs secret-free warning"
          (reset! response-spec {:status 200 :body {}})
          (let [{:keys [result warnings]}
                (with-captured-warnings "app.email-resend"
                  #(try
                     (email/send-email! s msg)
                     nil
                     (catch clojure.lang.ExceptionInfo ex
                       (:email/category (ex-data ex)))))]
            (is (= :unavailable result))
            (is (some #(str/includes? (str (:message %)) "missing-id") warnings))
            (assert-secret-free warnings))))
      (finally (.stop server 0)))

    (testing "transport failure throws :unavailable and logs secret-free warning"
      (let [unreachable (resend/sender {:api-key api-key-canary
                                        :base-url base-url})
            msg (email/otp-email-message {:to recipient-canary
                                          :code otp-code-canary
                                          :expiration-minutes 10})
            {:keys [result warnings]}
            (with-captured-warnings "app.email-resend"
              #(try
                 (email/send-email! unreachable msg)
                 nil
                 (catch clojure.lang.ExceptionInfo ex
                   (:email/category (ex-data ex)))))]
        (is (= :unavailable result))
        (is (pos? (count warnings)))
        (assert-secret-free warnings)))))
