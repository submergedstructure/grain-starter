(ns app.email-resend.interface
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [app.email.interface.protocol :as protocol])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.time Duration]
           [java.util.logging Logger]))

(def ^:private resend-logger
  (Logger/getLogger "app.email-resend.interface"))

(defn- non-blank [value]
  (when (string? value)
    (let [trimmed (str/trim value)]
      (when (seq trimmed) trimmed))))

(defn- log-http-warning! [status body]
  (.warning ^Logger resend-logger
            (str "resend-email-send-failed"
                 " status=" status
                 " error_name=" (or (:name body) "unknown")
                 " error_message=" (or (:message body) "none"))))

(defn- log-incomplete-warning! [status reason]
  (.warning ^Logger resend-logger
            (str "resend-email-send-incomplete"
                 " status=" status
                 " reason=" reason)))

(defn- log-transport-warning! [cause]
  (.warning ^Logger resend-logger
            (str "resend-email-send-transport-failed"
                 " exception=" (.getSimpleName (class cause)))))

(defn- parse-json-body [body]
  (when (and (string? body) (not (str/blank? body)))
    (try
      (json/read-str body :key-fn keyword)
      (catch Exception _ nil))))

(defn- post-email! [client base-url bearer-header payload]
  (try
    (let [endpoint (URI/create (str base-url "/emails"))
          request (-> (HttpRequest/newBuilder endpoint)
                      (.timeout (Duration/ofSeconds 10))
                      (.header "Authorization" bearer-header)
                      (.header "Content-Type" "application/json")
                      (.header "Accept" "application/json")
                      (.POST (HttpRequest$BodyPublishers/ofString (json/write-str payload)))
                      .build)
          response (.send client request (HttpResponse$BodyHandlers/ofString))
          status (.statusCode response)
          body (parse-json-body (.body response))]
      {:status status :body body})
    (catch Exception cause
      (log-transport-warning! cause)
      (throw (ex-info "Resend email delivery failed"
                      {:email/category :unavailable}
                      cause)))))

(defn sender
  "Build a Resend HTTPS EmailSender targeting POST /emails."
  [{:keys [api-key base-url]}]
  (let [clean-key (non-blank api-key)
        clean-base (some-> (or (non-blank base-url) "https://api.resend.com")
                           (str/replace #"/$" ""))]
    (when-not (and clean-key clean-base)
      (throw (ex-info "Configure Resend api-key and base-url" {})))
    (let [bearer-header (str "Bearer " clean-key)
          client (-> (HttpClient/newBuilder)
                     (.connectTimeout (Duration/ofSeconds 5))
                     .build)]
      (reify protocol/EmailSender
        (sender-kind [_] :resend)

        (send-email! [_ {:keys [from to reply-to subject text html]}]
          (let [clean-from (non-blank from)
                clean-to (non-blank to)
                clean-reply-to (non-blank reply-to)
                clean-subject (non-blank subject)
                clean-text (non-blank text)
                clean-html (non-blank html)]
            (when-not (and clean-from clean-to clean-subject (or clean-text clean-html))
              (throw (ex-info "Email message requires from, to, subject, and text or html body"
                              {:email/category :invalid})))
            (let [payload (cond-> {:from clean-from
                                   :to [clean-to]
                                   :subject clean-subject}
                            clean-reply-to (assoc :reply_to clean-reply-to)
                            clean-text (assoc :text clean-text)
                            clean-html (assoc :html clean-html))
                  {:keys [status body]} (post-email! client clean-base bearer-header payload)]
              (cond
                (<= 200 status 299)
                (let [message-id (non-blank (:id body))]
                  (if message-id
                    {:message-id message-id}
                    (do
                      (log-incomplete-warning! status "missing-id")
                      (throw (ex-info "Resend email response did not include an id"
                                      {:email/category :unavailable :status status})))))

                (= 429 status)
                (do
                  (log-http-warning! status body)
                  (throw (ex-info "Resend email rate limit exceeded"
                                  {:email/category :rate-limited :status status})))

                (contains? #{400 422} status)
                (do
                  (log-http-warning! status body)
                  (throw (ex-info (or (:message body) "Invalid email request")
                                  {:email/category :invalid :status status})))

                :else
                (do
                  (log-http-warning! status body)
                  (throw (ex-info "Resend email delivery is temporarily unavailable"
                                  {:email/category :unavailable :status status})))))))))))
