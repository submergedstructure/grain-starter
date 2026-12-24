(ns app.email-mailpit.interface-test
  (:require [clojure.data.json :as json]
            [clojure.test :refer [deftest is testing]]
            [app.email.interface :as email]
            [app.email-mailpit.interface :as mailpit])
  (:import [com.sun.net.httpserver HttpHandler HttpServer]
           [java.net InetSocketAddress]
           [java.nio.charset StandardCharsets]))

(deftest captures-html-and-plain-text-and-classifies-delivery-errors
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        request (atom nil)
        response-spec (atom {:status 200 :body {:ID "mailpit-msg-1"}})
        url (str "http://127.0.0.1:" (.getPort (.getAddress server)))
        sender (mailpit/sender {:from "Grain Starter <auth@example.com>" :url url})
        message {:from "Grain Starter <auth@example.com>"
                 :to "reader@example.test"
                 :reply-to "support@example.com"
                 :subject "Sign in"
                 :text "Line 1\nLine 2"
                 :html "<p>Line 1</p>"}]
    (.createContext server "/api/v1/send"
                    (reify HttpHandler
                      (handle [_ exchange]
                        (with-open [exchange exchange]
                          (reset! request [(.getRequestMethod exchange)
                                           (.getFirst (.getRequestHeaders exchange) "Content-Type")
                                           (json/read-str (slurp (.getRequestBody exchange))
                                                          :key-fn keyword)])
                          (let [{:keys [status body]} @response-spec
                                bytes (.getBytes (json/write-str body) StandardCharsets/UTF_8)]
                            (.add (.getResponseHeaders exchange) "Content-Type" "application/json")
                            (.sendResponseHeaders exchange status (alength bytes))
                            (with-open [out (.getResponseBody exchange)]
                              (.write out bytes)))))))
    (.start server)
    (try
      (is (email/sender? sender))
      (is (= :mailpit (email/sender-kind sender)))

      (testing "delivers From, To, ReplyTo, Subject, Text, and HTML to Mailpit"
        (is (= {:message-id "mailpit-msg-1"} (email/send-email! sender message)))
        (is (= ["POST" "application/json"
                {:From {:Name "Grain Starter" :Email "auth@example.com"}
                 :To [{:Email "reader@example.test"}]
                 :ReplyTo [{:Email "support@example.com"}]
                 :Subject "Sign in"
                 :Text "Line 1\nLine 2"
                 :HTML "<p>Line 1</p>"}]
               @request)))

      (testing "classifies HTTP errors with :email/category"
        (doseq [[status expected-cat] [[400 :invalid] [422 :invalid] [429 :rate-limited] [503 :unavailable]]]
          (reset! response-spec {:status status :body {:error "failed"}})
          (is (= expected-cat
                 (try
                   (email/send-email! sender message)
                   nil
                   (catch clojure.lang.ExceptionInfo ex
                     (:email/category (ex-data ex)))))
              (str "HTTP " status))))

      (testing "rejects incomplete message locally with :invalid"
        (is (= :invalid
               (try
                 (email/send-email! sender {:to "reader@example.test" :subject "Sign in"})
                 nil
                 (catch clojure.lang.ExceptionInfo ex
                   (:email/category (ex-data ex)))))))
      (finally (.stop server 0)))

    (testing "transport failure throws :unavailable"
      (is (= :unavailable
             (try
               (email/send-email! sender message)
               nil
               (catch clojure.lang.ExceptionInfo ex
                 (:email/category (ex-data ex)))))))))
