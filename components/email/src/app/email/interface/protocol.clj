(ns app.email.interface.protocol)

(defprotocol EmailSender
  "Provider-neutral contract for transactional outbound email delivery."
  (sender-kind [sender]
    "Return a keyword identifying this email sender backend, such as :resend, :ses, :mailpit, or :recording.")
  (send-email! [sender message]
    "Send a transactional email described by
     {:from string :to string :reply-to (optional string) :subject string :text string :html string}.
     Returns {:message-id string} on success.
     Throws ex-info with :email/category (:invalid, :rate-limited, or :unavailable) on failure."))
