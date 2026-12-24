(ns app.email.interface-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [app.email.interface :as email]))

(deftest otp-email-message-builds-plain-and-html-bodies
  (testing "defaults to Grain Starter <auth@example.com> and support@example.com reply-to"
    (let [msg (email/otp-email-message {:to "user@example.org"
                                        :code "482910"
                                        :expiration-minutes 10})]
      (is (= "Grain Starter <auth@example.com>" (:from msg)))
      (is (= "user@example.org" (:to msg)))
      (is (= "support@example.com" (:reply-to msg)))
      (is (= "Your Grain Starter sign-in code: 482910" (:subject msg)))
      (is (str/includes? (:text msg) "482910"))
      (is (str/includes? (:text msg) "10 minutes"))
      (is (str/includes? (:text msg) "support@example.com"))
      (is (str/includes? (:html msg) "482910"))
      (is (str/includes? (:html msg) "mailto:support@example.com"))))

  (testing "escapes HTML in custom reply-to and code values and handles singular 1 minute"
    (let [msg (email/otp-email-message {:from "Custom <auth@example.com>"
                                        :reply-to "help+<tag>@example.com"
                                        :to "user@example.org"
                                        :code "000001"
                                        :expiration-minutes 1})]
      (is (= "Custom <auth@example.com>" (:from msg)))
      (is (str/includes? (:text msg) "1 minute"))
      (is (not (str/includes? (:text msg) "1 minutes")))
      (is (str/includes? (:html msg) "help+&lt;tag&gt;@example.com"))
      (is (not (str/includes? (:html msg) "<tag>"))))))

(deftest recording-sender-captures-messages-and-simulates-failures
  (let [sender (email/recording-sender)]
    (is (email/sender? sender))
    (is (= :recording (email/sender-kind sender)))
    (let [res (email/send-email! sender (email/otp-email-message {:to "a@example.org"
                                                                  :code "123456"
                                                                  :expiration-minutes 10}))]
      (is (string? (:message-id res)))
      (is (= 1 (count (email/sent-messages sender))))
      (is (= "a@example.org" (:to (email/last-message sender)))))
    (email/clear-messages! sender)
    (is (empty? (email/sent-messages sender)))
    (email/set-fail-category! sender :rate-limited)
    (is (= :rate-limited
           (try
             (email/send-email! sender {:to "a@example.org" :from "a@b.c" :subject "s" :text "t" :html "h"})
             nil
             (catch clojure.lang.ExceptionInfo ex
               (:email/category (ex-data ex))))))))
