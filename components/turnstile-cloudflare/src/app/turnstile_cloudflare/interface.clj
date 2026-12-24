(ns app.turnstile-cloudflare.interface
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [app.turnstile.interface.protocol :as protocol])
  (:import [java.net URI URLEncoder]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.time Duration]
           [java.util.logging Logger]))

(def default-verify-url
  "Default Cloudflare Turnstile siteverify endpoint."
  "https://challenges.cloudflare.com/turnstile/v0/siteverify")

(def ^:private turnstile-logger
  (Logger/getLogger "app.turnstile-cloudflare.interface"))

(defn- non-blank [value]
  (when (string? value)
    (let [trimmed (str/trim value)]
      (when (seq trimmed) trimmed))))

(defn- url-encode [value]
  (URLEncoder/encode (str value) StandardCharsets/UTF_8))

(defn- form-encode [params]
  (str/join "&"
            (map (fn [[k v]]
                   (str (url-encode (name k)) "=" (url-encode v)))
                 params)))

(defn- parse-json-body [body]
  (when (and (string? body) (not (str/blank? body)))
    (try
      (json/read-str body :key-fn keyword)
      (catch Exception _ nil))))

(defn- log-http-warning! [status]
  (.warning ^Logger turnstile-logger
            (str "turnstile-siteverify-http-error status=" status)))

(defn- log-malformed-warning! [status]
  (.warning ^Logger turnstile-logger
            (str "turnstile-siteverify-malformed status=" status)))

(defn- log-transport-warning! [cause]
  (.warning ^Logger turnstile-logger
            (str "turnstile-siteverify-transport-error exception=" (.getSimpleName (class cause)))))

(defn- post-siteverify! [client verify-uri timeout-ms payload]
  (try
    (let [request (-> (HttpRequest/newBuilder verify-uri)
                      (.timeout (Duration/ofMillis (long timeout-ms)))
                      (.header "Content-Type" "application/x-www-form-urlencoded")
                      (.header "Accept" "application/json")
                      (.POST (HttpRequest$BodyPublishers/ofString (form-encode payload)))
                      .build)
          response (.send client request (HttpResponse$BodyHandlers/ofString))]
      {:status (.statusCode response)
       :body (parse-json-body (.body response))})
    (catch Exception cause
      (log-transport-warning! cause)
      {:transport-error true})))

(defn verifier
  "Build a Cloudflare Turnstile siteverify TurnstileVerifier adapter."
  [{:keys [site-key secret-key verify-url timeout-ms]}]
  (let [clean-site-key (non-blank site-key)
        clean-secret-key (non-blank secret-key)
        clean-url (or (non-blank verify-url) default-verify-url)
        timeout (long (or timeout-ms 5000))]
    (when-not (and clean-site-key clean-secret-key clean-url)
      (throw (ex-info "Configure Cloudflare Turnstile site-key, secret-key, and verify-url" {})))
    (let [verify-uri (URI/create clean-url)
          client (-> (HttpClient/newBuilder)
                     (.connectTimeout (Duration/ofSeconds 5))
                     .build)]
      (reify protocol/TurnstileVerifier
        (verifier-kind [_] :cloudflare)
        (configured? [_] true)
        (site-key [_] clean-site-key)
        (verify-token! [_ {:keys [token remote-ip]}]
          (let [clean-token (non-blank token)
                clean-ip (non-blank remote-ip)]
            (if-not clean-token
              {:outcome :rejected :error-codes ["missing-input-response"]}
              (let [payload (cond-> {:secret clean-secret-key
                                     :response clean-token}
                              clean-ip (assoc :remoteip clean-ip))
                    {:keys [transport-error status body]} (post-siteverify! client verify-uri timeout payload)]
                (cond
                  transport-error
                  {:outcome :unavailable}

                  (= 200 status)
                  (if (and (map? body) (boolean? (:success body)))
                    (if (:success body)
                      {:outcome :passed}
                      (let [codes (vec (or (:error-codes body) (:error_codes body) []))]
                        (cond-> {:outcome :rejected}
                          (seq codes) (assoc :error-codes codes))))
                    (do
                      (log-malformed-warning! status)
                      {:outcome :unavailable}))

                  :else
                  (do
                    (log-http-warning! status)
                    {:outcome :unavailable}))))))))))
