(ns app.email.interface
  (:require [clojure.string :as str]
            [app.email.interface.protocol :as protocol]))

(def default-otp-from
  "Default From header for transactional authentication emails."
  "Grain Starter <auth@example.com>")

(def default-support-email
  "Default support and Reply-To email address."
  "support@example.com")

(defn- escape-html [s]
  (-> (str s)
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;")
      (str/replace "'" "&#39;")))

(defn- non-blank [value]
  (when (string? value)
    (let [trimmed (str/trim value)]
      (when (seq trimmed) trimmed))))

(defn sender?
  "Return true when value satisfies the EmailSender protocol."
  [value]
  (satisfies? protocol/EmailSender value))

(defn sender-kind
  "Return the keyword identifying the configured EmailSender."
  [sender]
  (protocol/sender-kind sender))

(defn send-email!
  "Send a transactional email through the configured EmailSender."
  [sender message]
  (protocol/send-email! sender message))

(defn otp-email-message
  "Build a plain-text and HTML 6-digit OTP email message map."
  [{:keys [from reply-to to code expiration-minutes]}]
  (let [recipient (non-blank to)
        clean-code (non-blank code)
        sender-from (or (non-blank from) default-otp-from)
        support-reply (or (non-blank reply-to) default-support-email)
        minutes (max 1 (min 60 (int (or expiration-minutes 10))))
        minute-label (if (= 1 minutes) "1 minute" (str minutes " minutes"))]
    (when-not recipient
      (throw (ex-info "Recipient email address is required" {:email/category :invalid})))
    (when-not clean-code
      (throw (ex-info "OTP code is required" {:email/category :invalid})))
    {:from sender-from
     :to recipient
     :reply-to support-reply
     :subject (str "Your Grain Starter sign-in code: " clean-code)
     :text (str "Your Grain Starter sign-in code is: " clean-code "\n\n"
                "Enter this 6-digit code in the browser tab where you requested it. "
                "The code expires in " minute-label " and can only be used once.\n\n"
                "If you did not request this code, you can safely ignore this email.\n"
                "Need help? Reply to this email or write to " support-reply ".\n")
     :html (str "<!doctype html><html lang=\"en\"><body style=\"margin:0;padding:24px;background:#faf9f6;"
                "font-family:system-ui,-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;color:#1d1f23;line-height:1.5;\">"
                "<div style=\"max-width:480px;margin:0 auto;background:#ffffff;border:1px solid #e4e1d8;"
                "border-radius:12px;padding:28px;\">"
                "<p style=\"margin:0 0 12px;font-weight:800;font-size:18px;color:#1d1f23;letter-spacing:-0.02em;\">Grain Starter</p>"
                "<h1 style=\"margin:0 0 12px;font-size:20px;line-height:1.3;color:#1d1f23;\">Your sign-in code</h1>"
                "<p style=\"margin:0 0 18px;font-size:15px;color:#3e434d;\">"
                "Enter this 6-digit code in the browser tab where you requested it:</p>"
                "<div style=\"margin:0 0 18px;padding:16px 20px;background:#faf9f6;border:1px solid #e4e1d8;"
                "border-radius:8px;text-align:center;font-size:32px;font-weight:700;letter-spacing:0.28em;"
                "font-variant-numeric:tabular-nums;color:#1d1f23;\">"
                (escape-html clean-code)
                "</div>"
                "<p style=\"margin:0 0 14px;font-size:14px;color:#5a606c;\">"
                "This code expires in " (escape-html minute-label) " and can only be used once. "
                "If you did not request it, you can safely ignore this email.</p>"
                "<hr style=\"border:none;border-top:1px solid #e4e1d8;margin:20px 0;\">"
                "<p style=\"margin:0;font-size:13px;color:#5a606c;\">"
                "Need help? Reply to this email or contact "
                "<a href=\"mailto:" (escape-html support-reply) "\" style=\"color:#1d1f23;font-weight:600;\">"
                (escape-html support-reply) "</a>.</p>"
                "</div></body></html>")}))

(defn recording-sender
  "Build an in-memory recording EmailSender for automated tests."
  ([] (recording-sender {}))
  ([{:keys [fail-category]}]
   (let [state (atom {:messages []
                      :fail-category fail-category})]
     (with-meta
       (reify protocol/EmailSender
         (sender-kind [_] :recording)
         (send-email! [_ message]
           (when-let [category (:fail-category @state)]
             (throw (ex-info "Simulated email delivery failure"
                             {:email/category category})))
           (let [msg-id (str "rec-email-" (random-uuid))]
             (swap! state update :messages conj (assoc message :message-id msg-id))
             {:message-id msg-id})))
       {::state state}))))

(defn sent-messages
  "Return the vector of messages recorded by a recording-sender."
  [sender]
  (when-let [state (::state (meta sender))]
    (:messages @state)))

(defn last-message
  "Return the most recent message recorded by a recording-sender."
  [sender]
  (last (sent-messages sender)))

(defn clear-messages!
  "Clear all messages recorded by a recording-sender."
  [sender]
  (when-let [state (::state (meta sender))]
    (swap! state assoc :messages [])))

(defn set-fail-category!
  "Configure a simulated failure category (:invalid, :rate-limited, :unavailable, or nil) on a recording-sender."
  [sender category]
  (when-let [state (::state (meta sender))]
    (swap! state assoc :fail-category category)))
