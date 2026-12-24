(ns app.auth-provider.interface.protocol)

(defprotocol AuthProvider
  "Provider-neutral contract for external authentication (Email 6-digit OTP, Google OAuth, and user deletion)."
  (provider-kind [provider]
    "Return a keyword identifying this authentication provider, such as :stytch or :local.")
  (send-email-otp! [provider opts]
    "Send a 6-digit email OTP using {:email string :expiration-minutes pos-int}.
     Returns {:method-id string :provider-user-id (optional string) :dev-code (optional string)}.
     Throws ex-info with :auth-provider/category (:invalid, :rate-limited, :unavailable) on failure.")
  (authenticate-email-otp! [provider opts]
    "Verify {:method-id string :code string}.
     Returns {:email string :email-verified? boolean :provider-user-id string} on success,
     or nil when the code is invalid or expired.
     Throws ex-info with :auth-provider/category :unavailable on transport or provider failure.")
  (google-oauth-start-url [provider opts]
    "Build the redirect URL that starts Google OAuth given
     {:callback-url string :code-challenge string}.")
  (authenticate-oauth! [provider opts]
    "Verify an OAuth callback {:token string :code-verifier string}.
     Returns {:email string :email-verified? boolean :provider-user-id string} on success,
     or nil when the token or PKCE verifier is invalid or expired.
     Throws ex-info with :auth-provider/category :unavailable on transport or provider failure.")
  (delete-user! [provider provider-user-id]
    "Permanently delete the provider user identified by provider-user-id.
     Treats an already-absent user as deleted and returns {:deleted true}.
     Throws ex-info with :auth-provider/category :unavailable on failure."))
