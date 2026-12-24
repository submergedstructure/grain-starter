(ns app.turnstile-cloudflare.interface-test
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [app.turnstile.interface :as turnstile]
            [app.turnstile-cloudflare.interface :as cf])
  (:import [com.sun.net.httpserver HttpHandler HttpServer]
           [java.net InetSocketAddress URLDecoder]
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

(defn- parse-form [raw]
  (into {}
        (keep (fn [pair]
                (let [[k v] (str/split pair #"=" 2)]
                  (when (seq k)
                    [(keyword (URLDecoder/decode k StandardCharsets/UTF_8))
                     (URLDecoder/decode (or v "") StandardCharsets/UTF_8)]))))
        (str/split (or raw "") #"&")))

(deftest cloudflare-siteverify-verifier-handles-outcomes-and-redacts-secrets
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        requests (atom [])
        response-spec (atom {:status 200 :raw (json/write-str {:success true})})
        verify-url (str "http://127.0.0.1:" (.getPort (.getAddress server)) "/turnstile/v0/siteverify")
        secret-canary "cf-secret-canary-987654321"
        token-canary "cf-token-canary-abcdef12345"
        ip-canary "203.0.113.42"
        assert-secret-free (fn [warnings]
                             (doseq [{:keys [message]} warnings
                                     canary [secret-canary token-canary ip-canary]]
                               (is (not (str/includes? (str message) canary))
                                   (str "Warning must never leak secret/token/IP: " message))))]
    (.createContext
     server "/turnstile/v0/siteverify"
     (reify HttpHandler
       (handle [_ exchange]
         (with-open [exchange exchange]
           (let [method (.getRequestMethod exchange)
                 raw (slurp (.getRequestBody exchange))
                 {:keys [status] resp-raw :raw} @response-spec
                 bytes (.getBytes (str resp-raw) StandardCharsets/UTF_8)]
             (swap! requests conj {:method method :params (parse-form raw)})
             (.add (.getResponseHeaders exchange) "Content-Type" "application/json")
             (.sendResponseHeaders exchange status (alength bytes))
             (with-open [out (.getResponseBody exchange)]
               (.write out bytes)))))))
    (.start server)
    (try
      (let [v (cf/verifier {:site-key "0x4AAAAAAA_SITE"
                            :secret-key secret-canary
                            :verify-url verify-url})]
        (is (turnstile/verifier? v))
        (is (= :cloudflare (turnstile/verifier-kind v)))
        (is (true? (turnstile/configured? v)))
        (is (= "0x4AAAAAAA_SITE" (turnstile/site-key v)))

        (testing "blank token rejects without calling Cloudflare"
          (is (= {:outcome :rejected :error-codes ["missing-input-response"]}
                 (turnstile/verify-token! v {:token "   " :remote-ip ip-canary})))
          (is (empty? @requests)))

        (testing "200 success true passes and sends secret, response, and remoteip"
          (let [{:keys [result warnings]}
                (with-captured-warnings "app.turnstile-cloudflare"
                  #(turnstile/verify-token! v {:token token-canary :remote-ip ip-canary}))
                req (last @requests)]
            (is (= {:outcome :passed} result))
            (is (empty? warnings))
            (is (= "POST" (:method req)))
            (is (= secret-canary (get-in req [:params :secret])))
            (is (= token-canary (get-in req [:params :response])))
            (is (= ip-canary (get-in req [:params :remoteip])))))

        (testing "200 success false rejects with error codes"
          (reset! response-spec {:status 200
                                 :raw (json/write-str {:success false :error-codes ["timeout-or-duplicate"]})})
          (is (= {:outcome :rejected :error-codes ["timeout-or-duplicate"]}
                 (turnstile/verify-token! v {:token token-canary :remote-ip ip-canary}))))

        (testing "200 malformed JSON returns :unavailable and logs secret-free warning"
          (reset! response-spec {:status 200 :raw "{not-json"})
          (let [{:keys [result warnings]}
                (with-captured-warnings "app.turnstile-cloudflare"
                  #(turnstile/verify-token! v {:token token-canary :remote-ip ip-canary}))]
            (is (= {:outcome :unavailable} result))
            (is (pos? (count warnings)))
            (assert-secret-free warnings)))

        (testing "non-200 status returns :unavailable and logs secret-free warning"
          (reset! response-spec {:status 503 :raw (json/write-str {:error "down"})})
          (let [{:keys [result warnings]}
                (with-captured-warnings "app.turnstile-cloudflare"
                  #(turnstile/verify-token! v {:token token-canary :remote-ip ip-canary}))]
            (is (= {:outcome :unavailable} result))
            (is (some #(str/includes? (:message %) "503") warnings))
            (assert-secret-free warnings))))
      (finally (.stop server 0)))

    (testing "transport failure returns :unavailable and logs secret-free warning"
      (let [v (cf/verifier {:site-key "0x4AAAAAAA_SITE"
                            :secret-key secret-canary
                            :verify-url verify-url})
            {:keys [result warnings]}
            (with-captured-warnings "app.turnstile-cloudflare"
              #(turnstile/verify-token! v {:token token-canary :remote-ip ip-canary}))]
        (is (= {:outcome :unavailable} result))
        (is (pos? (count warnings)))
        (assert-secret-free warnings)))

    (testing "missing credentials throw ex-info"
      (is (thrown? clojure.lang.ExceptionInfo (cf/verifier {:site-key "only-site"})))
      (is (thrown? clojure.lang.ExceptionInfo (cf/verifier {:secret-key "only-secret"}))))))
