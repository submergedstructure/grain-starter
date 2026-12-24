(ns app.email-ses.interface
  (:require [clojure.string :as str]
            [cognitect.aws.client.api :as aws]
            [app.email.interface.protocol :as protocol]))

(defn- non-blank [value]
  (when (string? value)
    (let [trimmed (str/trim value)]
      (when (seq trimmed) trimmed))))

(defn- anomaly->email-category [anomaly]
  (case anomaly
    :cognitect.anomalies/incorrect :invalid
    :cognitect.anomalies/busy :rate-limited
    :unavailable))

(defn sender
  "Build an AWS SESv2 EmailSender using the AWS default credential chain."
  ([{:keys [from region]}]
   (sender from region))
  ([default-from region]
   (let [fallback-from (non-blank default-from)
         clean-region (non-blank region)
         client (delay (aws/client (cond-> {:api :sesv2}
                                     clean-region (assoc :region clean-region))))]
     (reify protocol/EmailSender
       (sender-kind [_] :ses)

       (send-email! [_ {:keys [from to reply-to subject text html]}]
         (let [clean-from (or (non-blank from) fallback-from)
               clean-to (non-blank to)
               clean-reply-to (non-blank reply-to)
               clean-subject (non-blank subject)
               clean-text (non-blank text)
               clean-html (non-blank html)]
           (when-not (and clean-from clean-to clean-subject (or clean-text clean-html))
             (throw (ex-info "Email message requires from, to, subject, and text or html body"
                             {:email/category :invalid})))
           (let [body (cond-> {}
                        clean-text (assoc :Text {:Data clean-text})
                        clean-html (assoc :Html {:Data clean-html}))
                 request (cond-> {:FromEmailAddress clean-from
                                  :Destination {:ToAddresses [clean-to]}
                                  :Content {:Simple {:Subject {:Data clean-subject}
                                                     :Body body}}}
                           clean-reply-to (assoc :ReplyToAddresses [clean-reply-to]))
                 result (try
                          (aws/invoke @client {:op :SendEmail :request request})
                          (catch Exception cause
                            (throw (ex-info "SES could not deliver the message"
                                            {:email/category :unavailable}
                                            cause))))]
             (if-let [anomaly (:cognitect.anomalies/category result)]
               (throw (ex-info "SES could not deliver the message"
                               {:email/category (anomaly->email-category anomaly)
                                :cognitect.anomalies/category anomaly}))
               {:message-id (or (non-blank (:MessageId result))
                                (str "ses-" (random-uuid)))}))))))))
