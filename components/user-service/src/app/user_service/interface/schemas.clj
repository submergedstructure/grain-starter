(ns app.user-service.interface.schemas
  (:require [ai.obney.grain.schema-util.interface :refer [defschemas]]))

(def non-empty-string
  "Non-blank text."
  [:and :string
   [:re {:error/message "Value must contain at least one non-whitespace character."}
    #"\S"]])

(def email-address
  "WHATWG HTML email syntax. The length bound applies to the address between
   optional whitespace, consistent with String.strip during normalization.
   https://html.spec.whatwg.org/multipage/input.html#valid-e-mail-address"
  [:and :string
   [:re {:error/message "Use 1 to 254 characters for the email address."}
    #"\A\p{javaWhitespace}*+\P{javaWhitespace}{1,254}\p{javaWhitespace}*+\z"]
   [:re {:error/message "Enter a valid email address."}
    (str #"\A\p{javaWhitespace}*+"
         #"[a-zA-Z0-9.!#$%&'*+/=?^_`{|}~-]+@[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(?:\.[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*"
         #"\p{javaWhitespace}*+\z")]])

(def auth-method
  [:enum :google-oauth :email-otp])

(def turnstile-outcome
  [:enum :passed :rejected :unavailable :bypassed-unconfigured])

(def signup-pacing-outcome
  [:enum :allowed :rate-limited])

(def signup-abuse-signal-kind
  [:enum
   :turnstile-rejected
   :turnstile-unavailable
   :disposable-email-rejected
   :disposable-email-burst
   :signup-network-limit-hit])

(def address
  [:map [:email-address :user/email-address]])

(def identity-fields
  "Stored event payload. Historical events may carry addresses accepted before syntax validation."
  [:map [:email-address :string] [:user-id :uuid]])

(def authenticated-event
  [:map
   [:email-address :string]
   [:user-id :uuid]
   [:provider-user-id {:optional true} [:maybe :string]]
   [:auth-method :user/auth-method]
   [:created :boolean]])

(def deleted-event
  [:map
   [:email-address :string]
   [:user-id :uuid]
   [:provider-user-id {:optional true} [:maybe :string]]])

(def authenticate-command
  [:map
   [:email-address :user/email-address]
   [:provider-user-id {:optional true} [:maybe :string]]
   [:auth-method :user/auth-method]])

(def logout
  [:map {:closed true}
   [:command/name {:optional true} [:= :user/logout]]
   [:command/id {:optional true} :uuid]
   [:command/timestamp {:optional true} :time/offset-date-time]])

(def delete-account
  [:map {:closed true}
   [:command/name {:optional true} [:= :user/delete-account]]
   [:command/id {:optional true} :uuid]
   [:command/timestamp {:optional true} :time/offset-date-time]])

(def record-external-identity-deleted-command
  "Internal worker command payload confirming that an external AuthProvider identity for a permanently deleted Account has been removed."
  [:map
   [:user-id :uuid]
   [:provider-user-id :user/non-empty-string]])

(def external-identity-deleted-event
  "Event recorded once external AuthProvider identity deletion is confirmed for a permanently deleted Account."
  [:map
   [:user-id :uuid]
   [:provider-user-id :user/non-empty-string]
   [:cleaned-at :user/non-empty-string]])

(def external-identity-deletion-retry-triggered-event
  "Periodic trigger event prompting the single-owner external identity deletion automation to retry pending deletions after transient AuthProvider outages."
  [:map
   [:tick-at :user/non-empty-string]])

(def external-identity-deletion-state
  "Projected pending external AuthProvider identity deletion record per deleted Account in the version-1 To-Do Read Model."
  [:map
   [:user-id :uuid]
   [:provider-user-id :user/non-empty-string]
   [:cleaned :boolean]
   [:requested-at :user/non-empty-string]
   [:cleaned-at {:optional true} [:maybe :user/non-empty-string]]
   [:revision :uuid]])

(def pending-external-identity-deletions-query
  "Inputs for reading deleted Accounts whose external AuthProvider identity deletion is still pending."
  [:map
   [:limit {:optional true} [:int {:min 1 :max 100}]]])

(def account
  [:map
   [:email-address :string]
   [:user-id :uuid]
   [:active :boolean]
   [:deleted :boolean]
   [:version :int]
   [:revision :uuid]
   [:provider-user-id {:optional true} [:maybe :string]]])

(defschemas schemas
  {:user/non-empty-string non-empty-string
   :user/email-address email-address
   :user/auth-method auth-method
   :user/turnstile-outcome turnstile-outcome
   :user/signup-pacing-outcome signup-pacing-outcome
   :user/signup-abuse-signal-kind signup-abuse-signal-kind
   :user/authenticate authenticate-command
   :user/deactivate address
   :user/logout logout
   :user/delete-account delete-account
   :user/record-external-identity-deleted record-external-identity-deleted-command
   :user/pending-external-identity-deletions pending-external-identity-deletions-query})
