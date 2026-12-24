(ns app.email-mailpit.interface
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [app.email.interface.protocol :as protocol])
  (:import [java.net URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.time Duration]))

(defn- non-blank [value]
  (when (string? value)
    (let [trimmed (str/trim value)]
      (when (seq trimmed) trimmed))))

(defn- parse-mailbox [raw]
  (when-let [trimmed (non-blank raw)]
    (if-let [[_ display addr] (re-matches #"^(.*?)<([^<>]+)>$" trimmed)]
      (let [clean-name (non-blank (str/replace display #"^\"|\"$" ""))
            clean-addr (non-blank addr)]
        (when clean-addr
          (cond-> {:Email clean-addr}
            clean-name (assoc :Name clean-name))))
      {:Email trimmed})))

(defn- parse-json-body [body]
  (when (and (string? body) (not (str/blank? body)))
    (try
      (json/read-str body :key-fn keyword)
      (catch Exception _ nil))))

(defn sender
  "Build a local Mailpit HTTP EmailSender targeting POST /api/v1/send."
  ([{:keys [from url]}]
   (sender from url))
  ([default-from url]
   (let [clean-url (non-blank url)
         fallback-from (non-blank default-from)]
     (when-not clean-url
       (throw (ex-info "Configure Mailpit base url" {})))
     (let [endpoint (.resolve (URI/create clean-url) "/api/v1/send")
           client (-> (HttpClient/newBuilder)
                      (.connectTimeout (Duration/ofSeconds 5))
                      .build)]
       (reify protocol/EmailSender
         (sender-kind [_] :mailpit)

         (send-email! [_ {:keys [from to reply-to subject text html]}]
           (let [clean-from (parse-mailbox (or (non-blank from) fallback-from))
                 clean-to (parse-mailbox to)
                 clean-reply-to (parse-mailbox reply-to)
                 clean-subject (non-blank subject)
                 clean-text (non-blank text)
                 clean-html (non-blank html)]
             (when-not (and clean-from clean-to clean-subject (or clean-text clean-html))
               (throw (ex-info "Email message requires from, to, subject, and text or html body"
                               {:email/category :invalid})))
             (let [payload (cond-> {:From clean-from
                                    :To [clean-to]
                                    :Subject clean-subject}
                             clean-reply-to (assoc :ReplyTo [clean-reply-to])
                             clean-text (assoc :Text clean-text)
                             clean-html (assoc :HTML clean-html))
                   response (try
                              (.send client
                                     (-> (HttpRequest/newBuilder endpoint)
                                         (.timeout (Duration/ofSeconds 5))
                                         (.header "Content-Type" "application/json")
                                         (.header "Accept" "application/json")
                                         (.POST (HttpRequest$BodyPublishers/ofString (json/write-str payload)))
                                         .build)
                                     (HttpResponse$BodyHandlers/ofString))
                              (catch Exception cause
                                (throw (ex-info "Mailpit delivery failed"
                                                {:email/category :unavailable}
                                                cause))))
                   status (.statusCode response)
                   body (parse-json-body (.body response))]
               (cond
                 (<= 200 status 299)
                 {:message-id (or (non-blank (:ID body))
                                  (str "mailpit-" (random-uuid)))}

                 (= 429 status)
                 (throw (ex-info "Mailpit rate limit exceeded"
                                 {:email/category :rate-limited :status status}))

                 (contains? #{400 422} status)
                 (throw (ex-info "Mailpit rejected the message as invalid"
                                 {:email/category :invalid :status status}))

                 :else
                 (throw (ex-info "Mailpit rejected the message"
                                 {:email/category :unavailable :status status})))))))))))
