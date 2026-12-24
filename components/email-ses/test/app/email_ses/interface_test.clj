(ns app.email-ses.interface-test
  (:require [clojure.test :refer [deftest is testing]]
            [cognitect.aws.client.api :as aws]
            [app.email.interface :as email]
            [app.email-ses.interface :as ses]))

(deftest delivers-html-and-plain-text-through-ses-and-classifies-errors
  (let [sender (ses/sender {:from "Grain Starter <auth@example.com>" :region "us-east-1"})
        message {:from "Grain Starter <auth@example.com>"
                 :to "user@example.org"
                 :reply-to "support@example.com"
                 :subject "Sign-in code"
                 :text "Your code is 123456."
                 :html "<p>Your code is <strong>123456</strong>.</p>"}
        result (atom {:MessageId "ses-msg-123"})]
    (is (email/sender? sender))
    (is (= :ses (email/sender-kind sender)))
    (with-redefs [aws/client identity
                  aws/invoke (fn [client request]
                               (is (= {:api :sesv2 :region "us-east-1"} client))
                               (is (= {:op :SendEmail
                                       :request {:FromEmailAddress "Grain Starter <auth@example.com>"
                                                 :Destination {:ToAddresses ["user@example.org"]}
                                                 :ReplyToAddresses ["support@example.com"]
                                                 :Content {:Simple {:Subject {:Data "Sign-in code"}
                                                                    :Body {:Text {:Data "Your code is 123456."}
                                                                           :Html {:Data "<p>Your code is <strong>123456</strong>.</p>"}}}}}}
                                      request))
                               @result)]
      (testing "returns :message-id on success"
        (is (= {:message-id "ses-msg-123"} (email/send-email! sender message))))

      (testing "maps AWS anomalies to :email/category"
        (doseq [[anomaly expected-cat]
                [[:cognitect.anomalies/incorrect :invalid]
                 [:cognitect.anomalies/busy :rate-limited]
                 [:cognitect.anomalies/unavailable :unavailable]
                 [:cognitect.anomalies/fault :unavailable]]]
          (reset! result {:cognitect.anomalies/category anomaly})
          (is (= expected-cat
                 (try
                   (email/send-email! sender message)
                   nil
                   (catch clojure.lang.ExceptionInfo ex
                     (:email/category (ex-data ex)))))
              (pr-str anomaly)))))))
