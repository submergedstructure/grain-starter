(ns app.user-service.views
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [app.analytics.interface :as analytics])
  (:import [java.net URLEncoder]
           [java.nio.charset StandardCharsets]
           [java.security MessageDigest]))

(defn- escape-html [s]
  (-> (str s)
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;")
      (str/replace "'" "&#39;")))

(defn- url-encode [s]
  (URLEncoder/encode (str s) StandardCharsets/UTF_8))

(def ^:private brand-name "Grain Starter")
(def ^:private default-support-email "support@example.com")
(def ^:private static-asset-resource-prefix "web-api/public/assets/")

(defn- compute-asset-revision [filename]
  (when-let [res (io/resource (str static-asset-resource-prefix filename))]
    (with-open [in (.openStream res)]
      (let [digest (.digest (MessageDigest/getInstance "SHA-256") (.readAllBytes in))]
        (subs (apply str (map #(format "%02x" (bit-and % 0xff)) digest)) 0 12)))))

(def ^:private asset-revision
  (memoize compute-asset-revision))

(defn versioned-asset-path
  "Build a cache-busted asset path with a 12-hex SHA-256 query revision derived from classpath bytes."
  [asset-root filename]
  (let [base (str asset-root "/" filename)]
    (if-let [revision (asset-revision filename)]
      (str base "?v=" revision)
      base)))

(defn- resolve-support-email [value]
  (if (and (string? value) (not (str/blank? value)))
    (str/trim value)
    default-support-email))

(defn- support-link-html [support-email]
  (let [addr (resolve-support-email support-email)]
    (str "<a class=\"auth-link\" href=\"mailto:" (escape-html addr) "\">" (escape-html addr) "</a>")))

(def ^:private auth-css
  (str
   "*, *::before, *::after { box-sizing: border-box; }"
   "body { margin: 0; font-family: system-ui, -apple-system, BlinkMacSystemFont, 'Segoe UI', sans-serif; "
   "background: #faf9f6; color: #1d1f23; line-height: 1.5; }"
   ".auth-shell { max-width: 56rem; margin: 0 auto; padding: 1.25rem 1.25rem 3rem; }"
   ".app-topbar { display: flex; align-items: center; justify-content: space-between; gap: 0.75rem; "
   "flex-wrap: wrap; padding-bottom: 0.85rem; margin-bottom: 1.4rem; border-bottom: 1px solid #e4e1d8; }"
   ".app-nav-group { display: flex; align-items: center; gap: 0.75rem; flex-wrap: wrap; }"
   ".app-brand { display: inline-flex; align-items: center; gap: 0.42rem; text-decoration: none; color: #1d1f23; "
   "font-weight: 800; font-size: 1rem; letter-spacing: -0.025em; padding: 0.15rem 0.2rem 0.15rem 0; border-radius: 0.45rem; white-space: nowrap; }"
   ".app-brand:hover { color: #2f4858; }"
   ".app-nav-link { padding: 0.32rem 0.5rem; border-radius: 0.45rem; text-decoration: none; "
   "color: #3e434d; font-weight: 600; font-size: 0.88rem; white-space: nowrap; }"
   ".app-nav-link:hover { background: #f1efe8; color: #1d1f23; }"
   ".app-nav-link[aria-current='page'] { background: #1d1f23; color: #ffffff; }"
   ".app-auth-controls { display: flex; align-items: center; gap: 0.5rem; flex-wrap: wrap; font-size: 0.86rem; color: #5a606c; }"
   ".app-auth-form { margin: 0; }"
   ".auth-card { max-width: 28rem; margin: 1.5rem auto 0; background: #ffffff; border: 1px solid #e4e1d8; "
   "border-radius: 0.85rem; padding: 1.75rem; box-shadow: 0 2px 10px rgb(29 31 35 / 0.04); }"
   ".account-card { max-width: 40rem; margin: 1.25rem auto 0; background: #ffffff; border: 1px solid #e4e1d8; "
   "border-radius: 0.85rem; padding: 1.5rem 1.75rem; box-shadow: 0 2px 10px rgb(29 31 35 / 0.04); }"
   ".account-danger-card { border-color: #e6b8b8; background: #fffafa; margin-top: 1.25rem; }"
   "h1 { margin: 0 0 0.5rem; font-size: 1.45rem; line-height: 1.25; }"
   "h2 { margin: 0 0 0.5rem; font-size: 1.12rem; line-height: 1.3; }"
   "p.auth-subtitle { margin: 0 0 1.25rem; color: #5a606c; font-size: 0.94rem; }"
   ".auth-banner { padding: 0.75rem 0.95rem; border-radius: 0.55rem; margin-bottom: 1rem; font-size: 0.92rem; }"
   ".auth-banner-error { background: #fdf2f2; border: 1px solid #e6b8b8; color: #8c1d21; }"
   ".auth-banner-notice { background: #f2f7f4; border: 1px solid #b9d8c4; color: #1f5133; }"
   ".auth-banner-dev { background: #fff8e6; border: 1px solid #e7d08d; color: #614700; }"
   ".auth-btn { display: inline-flex; align-items: center; justify-content: center; gap: 0.5rem; "
   "padding: 0.65rem 1rem; border-radius: 0.5rem; border: 1px solid #d7d2c5; background: #ffffff; "
   "color: #1d1f23; font-weight: 600; font-size: 0.95rem; cursor: pointer; text-decoration: none; }"
   ".auth-btn:hover { background: #f5f3ed; }"
   ".auth-btn-full { width: 100%; }"
   ".auth-btn-primary { background: #1d1f23; border-color: #1d1f23; color: #ffffff; }"
   ".auth-btn-primary:hover { background: #32363e; border-color: #32363e; }"
   ".auth-btn-danger { background: #b42318; border-color: #b42318; color: #ffffff; }"
   ".auth-btn-danger:hover { background: #912018; border-color: #912018; }"
   ".auth-btn-sm { padding: 0.35rem 0.7rem; font-size: 0.86rem; }"
   ".auth-divider { display: flex; align-items: center; gap: 0.75rem; margin: 1.25rem 0; color: #6e7480; font-size: 0.85rem; }"
   ".auth-divider::before, .auth-divider::after { content: ''; flex: 1; height: 1px; background: #e4e1d8; }"
   ".auth-field { display: flex; flex-direction: column; gap: 0.35rem; margin-bottom: 0.95rem; }"
   ".auth-field label { font-size: 0.88rem; font-weight: 600; color: #2f333b; }"
   ".auth-input { width: 100%; padding: 0.6rem 0.75rem; border: 1px solid #cfc9bc; border-radius: 0.5rem; "
   "font-size: 1rem; background: #ffffff; color: #1d1f23; }"
   ".auth-input:focus { outline: 2px solid #1d1f23; outline-offset: 1px; border-color: #1d1f23; }"
   ".auth-otp-input { letter-spacing: 0.35em; font-variant-numeric: tabular-nums; font-size: 1.3rem; text-align: center; font-weight: 700; }"
   ".auth-turnstile { margin: 0.75rem 0; }"
   ".auth-footnote { margin: 1rem 0 0; font-size: 0.84rem; color: #5a606c; }"
   ".auth-actions-row { display: flex; align-items: center; justify-content: space-between; gap: 0.75rem; flex-wrap: wrap; margin-top: 1rem; }"
   ".auth-link { color: #1d1f23; font-weight: 600; text-decoration: none; }"
   ".auth-link:hover { text-decoration: underline; }"
   "sb-modal.account-modal { --sb-surface-raised: #ffffff; --sb-border: #e4e1d8; --sb-text-1: #1d1f23; "
   "--sb-text-2: #5a606c; --sb-surface-overlay: rgb(29 31 35 / 0.45); --sb-brand: #1d1f23; --sb-radius: 0.75rem; }"
   "sb-modal.account-modal::part(panel) { inline-size: min(32rem, 100vw - 2rem); }"
   ".modal-footer-actions { display: flex; align-items: center; justify-content: flex-end; gap: 0.65rem; flex-wrap: wrap; }"))

(defn- page-shell [{:keys [title description noindex? ui-asset-root head-extra analytics-provider body]}]
  (let [asset-root (or ui-asset-root "/assets")]
    (str "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">"
         "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
         (when noindex? "<meta name=\"robots\" content=\"noindex, nofollow\">")
         "<title>" (escape-html title) "</title>"
         (when (seq description)
           (str "<meta name=\"description\" content=\"" (escape-html description) "\">"))
         "<style>" auth-css "</style>"
         (or head-extra "")
         (or (analytics/head-html analytics-provider asset-root) "")
         "</head><body><div class=\"auth-shell\">"
         body
         "</div></body></html>")))

(defn- nav-bar [{:keys [active email]}]
  (str "<nav class=\"app-topbar\" aria-label=\"Primary navigation\">"
       "<div class=\"app-nav-group\">"
       "<a class=\"app-brand\" href=\"/\" data-nav-link=\"brand\">"
       "<span class=\"app-brand-name\">" brand-name "</span></a>"
       "</div>"
       "<div class=\"app-auth-controls\">"
       (if email
         (str "<a class=\"app-nav-link\" href=\"/account\" data-nav-link=\"account\""
              (when (= :account active) " aria-current=\"page\"")
              " data-signed-in-email=\"" (escape-html email) "\">"
              (escape-html email) "</a>"
              "<form class=\"app-auth-form\" method=\"post\" action=\"/auth/logout\">"
              "<button class=\"auth-btn auth-btn-sm\" type=\"submit\">Sign out</button>"
              "</form>")
         "<a class=\"auth-btn auth-btn-sm\" href=\"/auth/sign-in\">Sign in</a>")
       "</div>"
       "</nav>"))

(defn- turnstile-head-script [site-key]
  (when (and (string? site-key) (not (str/blank? site-key)))
    "<script src=\"https://challenges.cloudflare.com/turnstile/v0/api.js\" async defer></script>"))

(defn- turnstile-widget-html [site-key]
  (when (and (string? site-key) (not (str/blank? site-key)))
    (str "<div class=\"auth-turnstile\">"
         "<div class=\"cf-turnstile\" data-sitekey=\"" (escape-html (str/trim site-key)) "\"></div>"
         "</div>")))

(defn home-page
  "Render the Grain Starter landing page for both signed-out visitors and authenticated users."
  [{:keys [email ui-asset-root analytics-provider]}]
  (page-shell
   {:title brand-name
    :description "Grain Starter web application."
    :noindex? false
    :ui-asset-root ui-asset-root
    :analytics-provider analytics-provider
    :body
    (str (nav-bar {:active :home :email email})
         "<main class=\"account-card\" id=\"home-page\">"
         (if email
           (str "<h1>Signed in to " brand-name "</h1>"
                "<p class=\"auth-subtitle\">Signed in as <strong id=\"home-email\">" (escape-html email) "</strong>.</p>"
                "<div class=\"auth-actions-row\">"
                "<a class=\"auth-btn auth-btn-primary\" href=\"/account\">Manage account</a>"
                "<form class=\"app-auth-form\" method=\"post\" action=\"/auth/logout\">"
                "<button class=\"auth-btn\" type=\"submit\">Sign out</button>"
                "</form>"
                "</div>")
           (str "<h1>Welcome to " brand-name "</h1>"
                "<p class=\"auth-subtitle\">Sign in with Google or a 6-digit email code to create or access your account.</p>"
                "<div class=\"auth-actions-row\">"
                "<a class=\"auth-btn auth-btn-primary\" href=\"/auth/sign-in\">Sign in</a>"
                "</div>"))
         "</main>")}))

(defn sign-in-page
  "Render the native in-app sign-in page offering Google OAuth and Email 6-digit OTP."
  [{:keys [return-to error notice email ui-asset-root turnstile-site-key support-email analytics-provider]}]
  (let [target (or return-to "/")
        asset-root (or ui-asset-root "/assets")]
    (page-shell
     {:title (str "Sign in — " brand-name)
      :noindex? true
      :ui-asset-root asset-root
      :analytics-provider analytics-provider
      :head-extra (str "<script defer src=\"" (escape-html (versioned-asset-path asset-root "auth-sign-in.js")) "\"></script>"
                       (or (turnstile-head-script turnstile-site-key) ""))
      :description "Sign in or create an account with Google or a 6-digit email code."
      :body
      (str (nav-bar {:active :sign-in})
           "<main class=\"auth-card\" id=\"auth-sign-in-page\">"
           "<h1>Sign in to " brand-name "</h1>"
           "<p class=\"auth-subtitle\">Continue with Google or enter a 6-digit email code in this tab. New users get an account automatically.</p>"
           (when error
             (str "<div id=\"auth-error-banner\" class=\"auth-banner auth-banner-error\" role=\"alert\">"
                  (escape-html error) "</div>"))
           (when notice
             (str "<div id=\"auth-notice-banner\" class=\"auth-banner auth-banner-notice\" role=\"status\">"
                  (escape-html notice) "</div>"))
           "<form id=\"google-oauth-form\" method=\"post\" action=\"/auth/oauth/google/start\">"
           "<input type=\"hidden\" name=\"return-to\" value=\"" (escape-html target) "\">"
           "<button id=\"google-sign-in-btn\" class=\"auth-btn auth-btn-full\" type=\"submit\">Continue with Google</button>"
           "</form>"
           "<div class=\"auth-divider\"><span>or sign in with a 6-digit email code</span></div>"
           "<form id=\"email-otp-request-form\" method=\"post\" action=\"/auth/otp/send\">"
           "<input type=\"hidden\" name=\"return-to\" value=\"" (escape-html target) "\">"
           "<div class=\"auth-field\">"
           "<label for=\"auth-email-input\">Email address</label>"
           "<input id=\"auth-email-input\" class=\"auth-input\" type=\"email\" name=\"email-address\" "
           "autocomplete=\"email\" maxlength=\"254\" required"
           (when (seq email) (str " value=\"" (escape-html email) "\""))
           " placeholder=\"you@example.com\">"
           "</div>"
           (or (turnstile-widget-html turnstile-site-key) "")
           "<button id=\"send-otp-btn\" class=\"auth-btn auth-btn-primary auth-btn-full\" type=\"submit\">Send 6-digit code</button>"
           "</form>"
           "<p class=\"auth-footnote\">Signing in with Google or an email code using the same verified email always opens the same account. Need help? Contact "
           (support-link-html support-email) ".</p>"
           "</main>")})))

(defn verify-otp-page
  "Render the in-tab 6-digit Email OTP verification screen."
  [{:keys [email return-to error notice dev-code ui-asset-root turnstile-site-key support-email analytics-provider]}]
  (let [target (or return-to "/")]
    (page-shell
     {:title (str "Enter 6-digit code — " brand-name)
      :noindex? true
      :ui-asset-root ui-asset-root
      :analytics-provider analytics-provider
      :head-extra (turnstile-head-script turnstile-site-key)
      :description "Enter your 6-digit email verification code to complete sign-in."
      :body
      (str (nav-bar {:active :sign-in})
           "<main class=\"auth-card\" id=\"auth-verify-otp-page\">"
           "<h1>Enter your 6-digit code</h1>"
           "<p class=\"auth-subtitle\">We sent a 6-digit sign-in code to <strong>"
           (escape-html email)
           "</strong>. Enter it here in the same browser tab to sign in.</p>"
           (when (seq dev-code)
             (str "<div id=\"dev-otp-hint\" class=\"auth-banner auth-banner-dev\" role=\"status\">"
                  "Local development mode code: <strong id=\"dev-otp-code\">"
                  (escape-html dev-code) "</strong></div>"))
           (when error
             (str "<div id=\"auth-error-banner\" class=\"auth-banner auth-banner-error\" role=\"alert\">"
                  (escape-html error) "</div>"))
           (when notice
             (str "<div id=\"auth-notice-banner\" class=\"auth-banner auth-banner-notice\" role=\"status\">"
                  (escape-html notice) "</div>"))
           "<form id=\"email-otp-verify-form\" method=\"post\" action=\"/auth/otp/verify\">"
           "<div class=\"auth-field\">"
           "<label for=\"otp-code-input\">6-digit code</label>"
           "<input id=\"otp-code-input\" class=\"auth-input auth-otp-input\" type=\"text\" name=\"code\" "
           "inputmode=\"numeric\" pattern=\"[0-9]{6}\" autocomplete=\"one-time-code\" maxlength=\"6\" "
           "placeholder=\"000000\" required autofocus>"
           "</div>"
           "<button id=\"verify-otp-btn\" class=\"auth-btn auth-btn-primary auth-btn-full\" type=\"submit\">Verify and sign in</button>"
           "</form>"
           "<div class=\"auth-actions-row\">"
           "<form id=\"resend-otp-form\" method=\"post\" action=\"/auth/otp/send\">"
           "<input type=\"hidden\" name=\"email-address\" value=\"" (escape-html email) "\">"
           "<input type=\"hidden\" name=\"return-to\" value=\"" (escape-html target) "\">"
           (or (turnstile-widget-html turnstile-site-key) "")
           "<button id=\"resend-otp-btn\" class=\"auth-btn auth-btn-sm\" type=\"submit\">Resend code</button>"
           "</form>"
           "<a class=\"auth-link\" href=\"/auth/sign-in?return-to=" (url-encode target) "\">Use a different email</a>"
           "</div>"
           "<p class=\"auth-footnote\">Didn't receive your code? Check your spam folder, resend above, or contact "
           (support-link-html support-email) ".</p>"
           "</main>")})))

(defn local-google-oauth-page
  "Render the development-only simulated Google OAuth consent screen for credential-free local runs and browser tests."
  [{:keys [code-challenge error]}]
  (page-shell
   {:title (str "Local Google Sign-In (Development Only) — " brand-name)
    :noindex? true
    :description "Development-only local Google OAuth simulator."
    :body
    (str (nav-bar {:active :sign-in})
         "<main class=\"auth-card\" id=\"local-google-oauth-page\">"
         "<div class=\"auth-banner auth-banner-dev\" role=\"status\">Local development Google OAuth simulator (unavailable in production).</div>"
         "<h1>Continue with Google (Local Dev)</h1>"
         "<p class=\"auth-subtitle\">Choose any verified email address to complete the PKCE Google OAuth callback locally without cloud credentials.</p>"
         (when error
           (str "<div id=\"auth-error-banner\" class=\"auth-banner auth-banner-error\" role=\"alert\">"
                (escape-html error) "</div>"))
         "<form id=\"local-google-oauth-form\" method=\"post\" action=\"/auth/oauth/google/local\">"
         "<input type=\"hidden\" name=\"code-challenge\" value=\"" (escape-html (or code-challenge "")) "\">"
         "<div class=\"auth-field\">"
         "<label for=\"local-google-email-input\">Simulated Google account email</label>"
         "<input id=\"local-google-email-input\" class=\"auth-input\" type=\"email\" name=\"email-address\" "
         "maxlength=\"254\" required autofocus placeholder=\"user@example.org\">"
         "</div>"
         "<button id=\"local-google-continue-btn\" class=\"auth-btn auth-btn-primary auth-btn-full\" type=\"submit\">Continue with Google</button>"
         "</form>"
         "</main>")}))

(defn account-page
  "Render the authenticated user's account settings page with sign-out and confirmed self-serve account deletion."
  [{:keys [email error ui-asset-root support-email analytics-provider]}]
  (let [asset-root (or ui-asset-root "/assets")]
    (page-shell
     {:title (str "Account — " brand-name)
      :noindex? true
      :ui-asset-root asset-root
      :analytics-provider analytics-provider
      :description "Manage your account, active sessions, and account deletion settings."
      :head-extra
      (str "<script type=\"module\" src=\"" (escape-html asset-root) "/datastar-rocket-1.0.5.js\"></script>"
           "<script type=\"module\" src=\"" (escape-html asset-root) "/starbase-modal-95880e351cf3.js\"></script>")
      :body
      (str (nav-bar {:active :account :email email})
           "<main id=\"account-page\">"
           "<section class=\"account-card\">"
           "<h1>Account</h1>"
           "<p class=\"auth-subtitle\">Signed in as <strong id=\"account-email\">" (escape-html email) "</strong>. "
           "Your session stays active for 30 days and refreshes automatically on activity.</p>"
           (when error
             (str "<div id=\"account-error-banner\" class=\"auth-banner auth-banner-error\" role=\"alert\">"
                  (escape-html error) "</div>"))
           "<div class=\"auth-actions-row\">"
           "<a class=\"auth-btn auth-btn-primary\" href=\"/\">Return home</a>"
           "<form id=\"account-sign-out-form\" method=\"post\" action=\"/auth/logout\">"
           "<button id=\"account-sign-out-btn\" class=\"auth-btn\" type=\"submit\">Sign out of all sessions</button>"
           "</form>"
           "</div>"
           "<p class=\"auth-footnote\">Questions or account support? Email " (support-link-html support-email) ".</p>"
           "</section>"
           "<section class=\"account-card account-danger-card\" aria-labelledby=\"delete-account-heading\">"
           "<h2 id=\"delete-account-heading\">Delete Account</h2>"
           "<p class=\"auth-subtitle\">Permanently delete your account, sign out across all sessions, and remove your external sign-in identity. This cannot be undone; you can sign up again later with the same email as a brand-new account.</p>"
           "<button id=\"open-delete-account-modal-btn\" class=\"auth-btn auth-btn-danger\" type=\"button\" "
           "data-on:click=\"document.getElementById('delete-account-modal').show()\">Delete Account</button>"
           "</section>"
           "<sb-modal id=\"delete-account-modal\" class=\"account-modal\" heading=\"Permanently delete your account?\" close-label=\"Cancel account deletion\">"
           "<p>Deleting <strong>" (escape-html email) "</strong> takes effect immediately and cannot be undone:</p>"
           "<ul>"
           "<li>All active sessions are signed out immediately.</li>"
           "<li>Your external sign-in identity is removed.</li>"
           "<li>You may sign up fresh later with the same email as a brand-new account.</li>"
           "</ul>"
           "<form id=\"confirm-delete-account-form\" method=\"post\" action=\"/auth/account/delete\">"
           "<input type=\"hidden\" name=\"confirm-delete\" value=\"DELETE\">"
           "<div class=\"modal-footer-actions\">"
           "<button id=\"cancel-delete-account-btn\" class=\"auth-btn\" type=\"button\" data-sb-close=\"cancel\">Cancel</button>"
           "<button id=\"confirm-delete-account-btn\" class=\"auth-btn auth-btn-danger\" type=\"submit\">Permanently delete account</button>"
           "</div>"
           "</form>"
           "</sb-modal>"
           "</main>")})))

(defn account-deleted-page
  "Render the confirmation page shown immediately after self-serve account deletion."
  ([] (account-deleted-page {}))
  ([{:keys [ui-asset-root support-email analytics-provider]}]
   (page-shell
    {:title (str "Account deleted — " brand-name)
     :noindex? true
     :ui-asset-root ui-asset-root
     :analytics-provider analytics-provider
     :description "Your account has been permanently deleted."
     :body
     (str (nav-bar {:active :sign-in})
          "<main class=\"auth-card\" id=\"account-deleted-page\">"
          "<h1>Your account has been deleted</h1>"
          "<p class=\"auth-subtitle\">You have been signed out across all sessions and your sign-in identity has been removed.</p>"
          "<div class=\"auth-actions-row\">"
          "<a id=\"deleted-go-home-link\" class=\"auth-btn auth-btn-primary\" href=\"/\">Return home</a>"
          "<a id=\"deleted-sign-in-link\" class=\"auth-btn\" href=\"/auth/sign-in\">Create a new account</a>"
          "</div>"
          "<p class=\"auth-footnote\">Need help? Contact " (support-link-html support-email) ".</p>"
          "</main>")})))
