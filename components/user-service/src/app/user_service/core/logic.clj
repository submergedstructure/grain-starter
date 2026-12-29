(ns app.user-service.core.logic
  (:require [ai.obney.grain.event-store-v3.interface :as es]
            [clojure.string :as str]
            [malli.core :as m]
            [app.auth-provider.interface :as auth-provider]
            [app.jwt.interface :as jwt]
            [app.turnstile.interface :as turnstile]
            [app.user-service.core.events :as events]
            [app.user-service.interface.schemas])
  (:import java.net.Inet4Address
           java.net.Inet6Address
           java.net.InetAddress
           java.net.URI
           java.net.URLEncoder
           java.nio.charset.StandardCharsets
           java.security.MessageDigest
           java.security.SecureRandom
           java.time.Instant
           java.util.Base64
           java.util.Locale
           java.util.UUID
           java.util.logging.Logger))

(def session-ttl-seconds (* 30 86400))
(def session-refresh-interval-seconds 86400)
(def otp-expiration-minutes 10)
(def otp-resend-cooldown-seconds 60)
(def oauth-state-ttl-seconds 600)
(def otp-challenge-ttl-seconds 600)
(def default-return-to "/")
(def default-support-email "support@example.com")

(defn support-email
  "Return the configured support/reply-to email address in ctx, or default-support-email."
  [ctx]
  (let [configured (:email/reply-to ctx)]
    (if (and (string? configured) (not (str/blank? configured)))
      (str/trim configured)
      default-support-email)))
(def signup-network-window-hours 24)
(def signup-network-window-seconds (* signup-network-window-hours 3600))
(def signup-network-otp-limit 10)
(def signup-network-oauth-limit 15)
(def disposable-email-burst-threshold 3)

(defn now
  "Return the current Unix timestamp in seconds, honoring an optional :auth/now-sec override in ctx."
  ([] (.getEpochSecond (Instant/now)))
  ([ctx]
   (if-let [override (:auth/now-sec ctx)]
     (long override)
     (now))))

(defn now-iso-string
  "Return the current UTC ISO-8601 timestamp string, honoring an optional :auth/now-sec override in ctx."
  ([] (str (Instant/now)))
  ([ctx]
   (if-let [override (:auth/now-sec ctx)]
     (str (Instant/ofEpochSecond (long override)))
     (now-iso-string))))

(defn normalize
  "Validate and canonicalize an email address to lowercase after stripping whitespace."
  [address]
  (when (m/validate :user/email-address address)
    (.toLowerCase (.strip ^String address) Locale/ROOT)))

(defn valid-otp-code?
  "Return true when code is a 6-digit numeric OTP string."
  [code]
  (boolean (and (string? code)
                (re-matches #"\d{6}" (str/trim code)))))

(defn safe-return-to
  "Validate a same-origin relative return path, rejecting external hosts, protocol-relative URLs,
   control characters, and /auth/ endpoints. Defaults to /."
  [raw]
  (let [trimmed (when (string? raw) (str/trim raw))]
    (if (and (seq trimmed)
             (<= (count trimmed) 512)
             (str/starts-with? trimmed "/")
             (not (str/starts-with? trimmed "//"))
             (not (str/starts-with? trimmed "/\\"))
             (not (re-find #"[\r\n\u0000\\]" trimmed))
             (not= trimmed "/auth")
             (not (str/starts-with? trimmed "/auth/"))
             (not (str/starts-with? trimmed "/auth?")))
      trimmed
      default-return-to)))

(defn random-urlsafe-token
  "Generate a cryptographically random base64url token of n-bytes entropy."
  [n-bytes]
  (let [buf (byte-array n-bytes)]
    (.nextBytes (SecureRandom.) buf)
    (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) buf)))

(defn pkce-challenge
  "Compute the RFC 7636 S256 PKCE code challenge for verifier."
  [verifier]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256")
                        (.getBytes ^String verifier StandardCharsets/UTF_8))]
    (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) digest)))

(defn account-state
  "Fold a user event into the keyed :user/accounts projection state."
  [state event]
  (assoc
   (case (:event/type event)
     :user/authenticated
     (if (or (:created event) (nil? state) (:deleted state))
       (cond-> {:user-id (:user-id event)
                :email-address (:email-address event)
                :active true
                :deleted false
                :version 0}
         (:provider-user-id event) (assoc :provider-user-id (:provider-user-id event)))
       (cond-> (assoc state :active true :deleted false)
         (:provider-user-id event) (assoc :provider-user-id (:provider-user-id event))))

     :user/deactivated
     (-> state
         (assoc :active false)
         (update :version (fnil inc 0)))

     :user/logged-out
     (-> state
         (update :version (fnil inc 0)))

     :user/deleted
     (-> state
         (assoc :active false :deleted true)
         (update :version (fnil inc 0))
         (dissoc :provider-user-id)))
   :revision (:event/id event)))

(defn transition
  "Build a CAS-guarded event append map keyed by canonical email address."
  [state type body]
  (let [{:keys [user-id email-address]} body
        address-tag [:email (UUID/nameUUIDFromBytes (.getBytes ^String email-address StandardCharsets/UTF_8))]]
    {:command-result/events [(es/->event {:type type :tags #{[:user user-id] address-tag} :body body})]
     :command-result/cas {:types events/types :tags #{address-tag} :reverse? true :limit 1
                          :predicate-fn (fn [history]
                                          (= (:revision state)
                                             (reduce (fn [_ e] (reduced (:event/id e))) nil history)))}}))

(defn signed-session-token
  "Sign a 30-day rolling session JWT bound to tenant, account, and current session version."
  [ctx account]
  (let [issued-at (now ctx)
        expiry (+ issued-at session-ttl-seconds)]
    (jwt/sign (:auth/secret ctx) "session"
              {:tenant-id (str (:tenant-id ctx))
               :user-id (str (:user-id account))
               :email (:email-address account)
               :version (:version account)
               :iat issued-at}
              expiry)))

(defn session-needs-refresh?
  "Return true when a valid session JWT is older than the rolling refresh interval."
  [claims now-sec]
  (boolean
   (when-let [exp (:exp claims)]
     (<= (- exp now-sec) (- session-ttl-seconds session-refresh-interval-seconds)))))

(defn signed-oauth-state-token
  "Sign a short-lived HttpOnly cookie token binding PKCE code-verifier and return-to."
  [ctx {:keys [code-verifier return-to]}]
  (let [issued-at (now ctx)]
    (jwt/sign (:auth/secret ctx) "oauth-state"
              {:tenant-id (str (:tenant-id ctx))
               :code-verifier code-verifier
               :return-to (safe-return-to return-to)}
              (+ issued-at oauth-state-ttl-seconds))))

(defn verify-oauth-state-token
  "Verify and decode a signed OAuth state cookie token."
  [ctx token]
  (jwt/claims (:auth/secret ctx) "oauth-state" (:tenant-id ctx) token (now ctx)))

(defn signed-otp-challenge-token
  "Sign a short-lived HttpOnly cookie token binding the active email OTP method-id, email, resend clock, and return-to."
  [ctx {:keys [email method-id sent-at return-to]}]
  (let [issued-at (or sent-at (now ctx))]
    (jwt/sign (:auth/secret ctx) "otp-challenge"
              {:tenant-id (str (:tenant-id ctx))
               :email email
               :method-id method-id
               :sent-at issued-at
               :return-to (safe-return-to return-to)}
              (+ issued-at otp-challenge-ttl-seconds))))

(defn verify-otp-challenge-token
  "Verify and decode a signed email OTP challenge cookie token."
  [ctx token]
  (jwt/claims (:auth/secret ctx) "otp-challenge" (:tenant-id ctx) token (now ctx)))

(defn resend-cooldown-remaining
  "Return the number of seconds remaining before another OTP may be sent for the same email."
  [sent-at now-sec]
  (max 0 (- otp-resend-cooldown-seconds (- now-sec (or sent-at 0)))))

(defn start-google-oauth
  "Generate PKCE material and build the Google OAuth start redirect URL and signed PKCE state cookie."
  [ctx return-to]
  (let [verifier (random-urlsafe-token 32)
        challenge (pkce-challenge verifier)
        callback-url (str (:auth/origin ctx) "/auth/oauth/google/callback")
        redirect-url (auth-provider/google-oauth-start-url
                      (:auth/provider ctx)
                      {:callback-url callback-url
                       :code-challenge challenge})
        state-token (signed-oauth-state-token
                     ctx
                     {:code-verifier verifier
                      :return-to (safe-return-to return-to)})]
    {:redirect-url redirect-url
     :state-token state-token
     :code-challenge challenge}))

(defn deactivated-account?
  "Return true when an account record represents an operator-deactivated (non-deleted) account."
  [account]
  (boolean (and account (not (:deleted account)) (not (:active account)))))

(defn active-account?
  "Return true when an account record is active and not deleted."
  [account]
  (boolean (and account (:active account) (not (:deleted account)))))

(def ^:private oauth-error-codes
  {:invalid-oauth "oauth-invalid"
   :unverified-email "oauth-unverified-email"
   :deactivated "account-deactivated"
   :unavailable "auth-unavailable"
   :oauth-expired "oauth-expired"
   :signup-rate-limited "signup-rate-limited"})

(def ^:private auth-notice-messages
  {"signed-out" "You have been signed out."})

(defn auth-notice-message
  "Resolve a closed-set auth notice query parameter to its fixed user-facing message, or nil."
  [code]
  (when (string? code)
    (get auth-notice-messages code)))

(defn oauth-error-code
  "Map an internal Google OAuth failure keyword to a closed-set URL error code."
  [error-kw]
  (get oauth-error-codes error-kw "oauth-invalid"))

(defn oauth-error-message
  "Resolve a closed-set OAuth error query parameter to its fixed user-facing message, or nil."
  ([code]
   (oauth-error-message code default-support-email))
  ([code support-email]
   (let [support (if (and (string? support-email) (not (str/blank? support-email)))
                   (str/trim support-email)
                   default-support-email)]
     (when (string? code)
       (case code
         "oauth-invalid" "Google sign-in could not be verified. Please try again."
         "oauth-unverified-email" "Google sign-in requires a verified email address."
         "account-deactivated" "This account has been deactivated and cannot sign in."
         "auth-unavailable" "Sign-in is temporarily unavailable. Please try again."
         "oauth-expired" "Google sign-in session expired. Please try again."
         "signup-rate-limited" (str "Too many new accounts have been created from this network recently. Existing accounts can still sign in, or you can wait briefly or email " support " for help.")
         nil)))))

(defn- url-encode [value]
  (URLEncoder/encode (str value) StandardCharsets/UTF_8))

(defn sign-in-redirect-url
  "Build a /auth/sign-in redirect path or canonical URL with an optional closed-set error code and safe return-to."
  [{:keys [origin error-code return-to]}]
  (let [safe-target (safe-return-to return-to)
        params (cond-> []
                 (seq error-code) (conj (str "error=" (url-encode error-code)))
                 (not= safe-target default-return-to) (conj (str "return-to=" (url-encode safe-target))))
        base (str (when (seq origin) (str/replace (str/trim origin) #"/$" ""))
                  "/auth/sign-in")]
    (if (seq params)
      (str base "?" (str/join "&" params))
      base)))

(defn oauth-failure-redirect-url
  "Build the PRG redirect path to /auth/sign-in carrying the closed-set OAuth error code and safe return-to."
  [error-kw return-to]
  (sign-in-redirect-url {:error-code (oauth-error-code error-kw)
                         :return-to return-to}))

(defn- host-without-port [raw-host]
  (when (and (string? raw-host) (not (str/blank? raw-host)))
    (let [trimmed (str/trim raw-host)]
      (if (str/starts-with? trimmed "[")
        (when-let [close-idx (str/index-of trimmed "]")]
          (.toLowerCase (subs trimmed 0 (inc close-idx)) Locale/ROOT))
        (.toLowerCase (first (str/split trimmed #":" 2)) Locale/ROOT)))))

(defn- origin-hostname [canonical-origin]
  (when (and (string? canonical-origin) (not (str/blank? canonical-origin)))
    (try
      (when-let [host (.getHost (URI. (str/trim canonical-origin)))]
        (.toLowerCase host Locale/ROOT))
      (catch Exception _ nil))))

(defn canonical-origin-redirect
  "Return a canonical-origin /auth/sign-in redirect URL when request-host does not match
   canonical-origin's hostname (case-insensitive, port-ignored), preserving safe return-to;
   otherwise return nil."
  [canonical-origin request-host return-to]
  (let [expected-host (origin-hostname canonical-origin)
        actual-host (host-without-port request-host)]
    (when (and expected-host actual-host (not= expected-host actual-host))
      (sign-in-redirect-url {:origin canonical-origin :return-to return-to}))))

(defn- non-blank-trimmed [value]
  (when (string? value)
    (let [trimmed (str/trim value)]
      (when (seq trimmed) trimmed))))

(defn- effective-port [scheme raw-port]
  (cond
    (= -1 raw-port) (case scheme "http" 80 "https" 443 nil)
    (pos? raw-port) raw-port
    :else nil))

(defn- parse-http-origin [raw allow-path?]
  (when-let [trimmed (non-blank-trimmed raw)]
    (try
      (let [uri (URI. trimmed)
            scheme (some-> (.getScheme uri) (.toLowerCase Locale/ROOT))
            host (some-> (.getHost uri) (.toLowerCase Locale/ROOT))
            port (effective-port scheme (.getPort uri))
            raw-path (.getRawPath uri)]
        (when (and (contains? #{"http" "https"} scheme)
                   (seq host)
                   port
                   (nil? (.getRawUserInfo uri))
                   (or allow-path?
                       (and (str/blank? raw-path)
                            (nil? (.getRawQuery uri))
                            (nil? (.getRawFragment uri)))))
          {:scheme scheme
           :host host
           :port port}))
      (catch Exception _ nil))))

(defn- loopback-host? [host]
  (contains? #{"127.0.0.1" "localhost" "[::1]" "::1"} host))

(defn- origins-match? [expected actual dev?]
  (boolean
   (and expected
        actual
        (= (:scheme expected) (:scheme actual))
        (= (:host expected) (:host actual))
        (or (= (:port expected) (:port actual))
            (and (true? dev?)
                 (loopback-host? (:host expected)))))))

(defn valid-auth-post-origin?
  "Validate Origin, Sec-Fetch-Site, and Referer headers for state-changing /auth/* POST requests
   against canonical-origin. Rejects cross-origin requests, Origin: null, same-site subdomains,
   contradictory Sec-Fetch-Site values, mismatched Referers, and requests lacking a same-origin signal."
  [{:keys [canonical-origin dev? origin sec-fetch-site referer]}]
  (boolean
   (when-let [expected (some-> (non-blank-trimmed canonical-origin)
                               (str/replace #"/$" "")
                               (parse-http-origin false))]
     (let [clean-origin (non-blank-trimmed origin)
           clean-sfs (some-> (non-blank-trimmed sec-fetch-site) (.toLowerCase Locale/ROOT))
           clean-referer (non-blank-trimmed referer)
           sfs-contradicts? (and clean-sfs (not= "same-origin" clean-sfs))]
       (cond
         sfs-contradicts?
         false

         clean-origin
         (origins-match? expected (parse-http-origin clean-origin false) (boolean dev?))

         (= "same-origin" clean-sfs)
         (if clean-referer
           (origins-match? expected (parse-http-origin clean-referer true) (boolean dev?))
           true)

         clean-referer
         (origins-match? expected (parse-http-origin clean-referer true) (boolean dev?))

         :else
         false)))))

(def ^:private oauth-logger
  (Logger/getLogger "app.user-service.core.logic"))

(defn log-oauth-warning!
  "Emit a structured, secret-free JUL WARNING for a Google OAuth failure."
  [reason details]
  (let [safe-details (select-keys details [:provider :category :has-state-cookie :has-callback-token])
        fields (str/join " "
                         (concat [(str "reason=" (name reason))]
                                 (map (fn [[k v]]
                                        (str (name k) "=" (if (keyword? v) (name v) v)))
                                      (remove (comp nil? val) safe-details))))]
    (.warning ^Logger oauth-logger (str "google-oauth-failure " fields))))

;; --- Sign-Up & OTP Hardening Contracts ---

(def ^:private disposable-email-domains
  #{"10minmail.com"
    "10minutemail.co.uk"
    "10minutemail.com"
    "10minutemail.net"
    "10minutemail.org"
    "20minutemail.com"
    "33mail.com"
    "anonbox.net"
    "armyspy.com"
    "bccto.me"
    "burnermail.io"
    "chacuo.net"
    "crazymailing.com"
    "cuvox.de"
    "dayrep.com"
    "discard.email"
    "discardmail.com"
    "disposableaddress.com"
    "disposablemail.com"
    "dispostable.com"
    "dropmail.me"
    "einrot.com"
    "emailondeck.com"
    "fakeinbox.com"
    "fakemail.net"
    "fleckens.hu"
    "getairmail.com"
    "getnada.com"
    "grr.la"
    "guerrillamail.biz"
    "guerrillamail.com"
    "guerrillamail.de"
    "guerrillamail.info"
    "guerrillamail.net"
    "guerrillamail.org"
    "guerrillamailblock.com"
    "gustr.com"
    "harakirimail.com"
    "inboxkitten.com"
    "incognitomail.org"
    "jetable.org"
    "jourrapide.com"
    "mailcatch.com"
    "maildrop.cc"
    "mailexpire.com"
    "mailforspam.com"
    "mailinator.com"
    "mailinator.net"
    "mailinator.org"
    "mailinator2.com"
    "mailnesia.com"
    "mailsac.com"
    "mailtemp.info"
    "mailtothis.com"
    "mintemail.com"
    "moakt.cc"
    "moakt.co"
    "moakt.com"
    "mohmal.com"
    "mytemp.email"
    "nada.email"
    "nada.ltd"
    "nowmymail.com"
    "pokemail.net"
    "rhyta.com"
    "sharklasers.com"
    "spam4.me"
    "spambox.us"
    "spamfree24.org"
    "spamgourmet.com"
    "superrito.com"
    "teleworm.us"
    "temp-mail.io"
    "temp-mail.org"
    "temp-mail.ru"
    "tempail.com"
    "tempemail.net"
    "tempinbox.com"
    "tempmail.com"
    "tempmail.de"
    "tempmail.net"
    "tempmailaddress.com"
    "tempmailo.com"
    "throwawaymail.com"
    "tmailor.com"
    "tmpmail.net"
    "tmpmail.org"
    "trashmail.at"
    "trashmail.com"
    "trashmail.de"
    "trashmail.me"
    "trashmail.net"
    "trashmail.org"
    "trashmailer.com"
    "wegwerfmail.de"
    "yopmail.com"
    "yopmail.fr"
    "yopmail.net"})

(defn email-domain
  "Extract the canonical lowercase domain from an email address, or nil if invalid."
  [email]
  (when (string? email)
    (let [trimmed (.toLowerCase (.strip ^String email) Locale/ROOT)
          parts (str/split trimmed #"@" -1)]
      (when (and (= 2 (count parts))
                 (seq (first parts))
                 (seq (second parts))
                 (not (re-find #"\s" (second parts))))
        (let [domain (str/replace (second parts) #"\.+$" "")]
          (when (seq domain) domain))))))

(defn disposable-email-domain?
  "Return true when email belongs to a listed disposable domain or any subdomain thereof."
  [email]
  (boolean
   (when-let [domain (email-domain email)]
     (loop [candidate domain]
       (cond
         (contains? disposable-email-domains candidate)
         true

         :else
         (when-let [dot-idx (str/index-of candidate ".")]
           (let [parent (subs candidate (inc dot-idx))]
             (when (seq parent)
               (recur parent)))))))))

(defn network-signup-limit
  "Return the rolling per-network new-Account creation ceiling for auth-method."
  [auth-method]
  (case auth-method
    :google-oauth signup-network-oauth-limit
    :email-otp signup-network-otp-limit
    signup-network-otp-limit))

(defn evaluate-signup-network-pacing
  "Evaluate per-network new-Account pacing, always allowing existing active Accounts."
  [{:keys [auth-method existing-active-account? recent-new-accounts]}]
  (if existing-active-account?
    :allowed
    (if (< (long (or recent-new-accounts 0)) (network-signup-limit auth-method))
      :allowed
      :rate-limited)))

(defn permits-new-account-creation?
  "Return true when a SignupPacingOutcome permits creating a brand-new Account."
  [outcome]
  (= :allowed outcome))

(defn classify-turnstile-verification
  "Classify a Turnstile verification attempt into a canonical TurnstileOutcome."
  [{:keys [configured? token-present? provider-verified? provider-available?]}]
  (cond
    (not configured?) :bypassed-unconfigured
    (not token-present?) :rejected
    (not provider-available?) :unavailable
    provider-verified? :passed
    :else :rejected))

(defn permits-otp-send?
  "Return true when a TurnstileOutcome permits dispatching an Email 6-digit OTP."
  [outcome]
  (contains? #{:passed :bypassed-unconfigured} outcome))

(def ^:private abuse-signal-labels
  {:turnstile-rejected "turnstile_rejected"
   :turnstile-unavailable "turnstile_unavailable"
   :disposable-email-rejected "disposable_email_rejected"
   :disposable-email-burst "disposable_email_burst"
   :signup-network-limit-hit "signup_network_limit_hit"})

(defn abuse-signal-label
  "Return the canonical structured log label string for a SignupAbuseSignalKind."
  [kind]
  (get abuse-signal-labels kind "unknown"))

;; --- Network Extraction Ephemeral Limiter and Abuse Logs ---

(defn- header-val [headers target]
  (when (map? headers)
    (let [needle (str/lower-case target)]
      (some (fn [[k v]]
              (when (and (some? k) (= needle (str/lower-case (name k))))
                (non-blank-trimmed (if (sequential? v) (first v) (str v)))))
            headers))))

(defn- strip-ip-decorations [raw]
  (when-let [trimmed (non-blank-trimmed raw)]
    (cond
      (str/starts-with? trimmed "[")
      (when-let [close-idx (str/index-of trimmed "]")]
        (let [inner (subs trimmed 1 close-idx)]
          (first (str/split inner #"%" 2))))

      (and (str/includes? trimmed ":")
           (not (str/includes? (subs trimmed (inc (str/index-of trimmed ":"))) ":")))
      (first (str/split trimmed #":" 2))

      :else
      (first (str/split trimmed #"%" 2)))))

(defn- ip-literal? [candidate]
  (boolean
   (and (string? candidate)
        (or (re-matches #"\d{1,3}(?:\.\d{1,3}){3}" candidate)
            (and (str/includes? candidate ":")
                 (re-matches #"[0-9a-fA-F:.]+" candidate))))))

(defn- parse-ip-address [raw]
  (when-let [candidate (strip-ip-decorations raw)]
    (when (ip-literal? candidate)
      (try
        (InetAddress/getByName candidate)
        (catch Exception _ nil)))))

(defn- format-ipv6-prefix [hextets bits]
  (let [trimmed (vec (reverse (drop-while zero? (reverse hextets))))]
    (if (empty? trimmed)
      (str "::/" bits)
      (str (str/join ":" (map #(format "%x" %) trimmed)) "::/" bits))))

(defn- short-fingerprint [salt value]
  (let [input (str (or salt "grain-signup-net") ":" value)
        digest (.digest (MessageDigest/getInstance "SHA-256")
                        (.getBytes input StandardCharsets/UTF_8))]
    (subs (apply str (map #(format "%02x" (bit-and % 0xff)) digest)) 0 12)))

(defn- sanitize-asn [raw]
  (if-let [trimmed (non-blank-trimmed raw)]
    (if (re-matches #"[A-Za-z0-9_-]{1,32}" trimmed)
      trimmed
      "unknown")
    "unknown"))

(defn- extract-raw-client-ip [headers remote-addr]
  (or (header-val headers "cf-connecting-ip")
      (header-val headers "fly-client-ip")
      (when-let [xff (header-val headers "x-forwarded-for")]
        (non-blank-trimmed (first (str/split xff #"," 2))))
      (non-blank-trimmed remote-addr)))

(defn extract-network-context
  "Extract pacing bucket key (IPv4 /32 or IPv6 /64), coarse masked log prefix
   (IPv4 /24 or IPv6 /48), non-reversible correlation fingerprint, ASN, and raw IP
   (strictly for Turnstile siteverify remoteip, never for logs)."
  [ctx headers remote-addr]
  (let [raw-ip (extract-raw-client-ip headers remote-addr)
        asn (sanitize-asn (header-val headers "cf-ipasn"))
        salt (:auth/secret ctx)
        addr (parse-ip-address raw-ip)]
    (cond
      (instance? Inet4Address addr)
      (let [bs (.getAddress ^InetAddress addr)
            b0 (bit-and (aget bs 0) 0xff)
            b1 (bit-and (aget bs 1) 0xff)
            b2 (bit-and (aget bs 2) 0xff)
            b3 (bit-and (aget bs 3) 0xff)
            host-str (str b0 "." b1 "." b2 "." b3)
            bucket (str "v4:" host-str "/32")]
        {:raw-ip host-str
         :bucket-key bucket
         :network-prefix (str b0 "." b1 "." b2 ".0/24")
         :network-fingerprint (short-fingerprint salt bucket)
         :asn asn})

      (instance? Inet6Address addr)
      (let [bs (.getAddress ^InetAddress addr)
            hextets (mapv (fn [idx]
                            (bit-or (bit-shift-left (bit-and (aget bs (* 2 idx)) 0xff) 8)
                                    (bit-and (aget bs (inc (* 2 idx))) 0xff)))
                          (range 8))
            bucket (str "v6:" (str/join ":" (map #(format "%04x" %) (subvec hextets 0 4))) "/64")]
        {:raw-ip (.getHostAddress ^InetAddress addr)
         :bucket-key bucket
         :network-prefix (format-ipv6-prefix (subvec hextets 0 3) 48)
         :network-fingerprint (short-fingerprint salt bucket)
         :asn asn})

      :else
      {:raw-ip raw-ip
       :bucket-key "unknown"
       :network-prefix "unknown"
       :network-fingerprint "none"
       :asn asn})))

(defn new-signup-limiter
  "Create a bounded ephemeral in-memory rolling-window store for per-network
   new-Account pacing and disposable-email burst detection."
  ([] (new-signup-limiter {}))
  ([{:keys [max-buckets]}]
   (atom {:max-buckets (long (or max-buckets 10000))
          :creations {}
          :disposable-rejections {}})))

(defn- prune-timestamps [timestamps cutoff-sec]
  (filterv #(> (long %) cutoff-sec) timestamps))

(defn- prune-bucket-map [bucket-map cutoff-sec]
  (reduce-kv (fn [acc k ts]
               (let [kept (prune-timestamps ts cutoff-sec)]
                 (if (seq kept)
                   (assoc acc k kept)
                   acc)))
             {}
             bucket-map))

(defn- evict-if-full [bucket-map max-buckets cutoff-sec target-key]
  (if (or (contains? bucket-map target-key)
          (< (count bucket-map) max-buckets))
    bucket-map
    (let [pruned (prune-bucket-map bucket-map cutoff-sec)]
      (if (< (count pruned) max-buckets)
        pruned
        (if-let [oldest-key (first (apply min-key (fn [[_ ts]] (long (peek ts))) pruned))]
          (dissoc pruned oldest-key)
          pruned)))))

(defn recent-new-accounts
  "Return the number of brand-new Accounts created by bucket-key within the rolling 24h window."
  [limiter bucket-key now-sec]
  (if (and limiter bucket-key)
    (let [cutoff (- (long now-sec) signup-network-window-seconds)
          timestamps (get-in @limiter [:creations bucket-key] [])]
      (count (prune-timestamps timestamps cutoff)))
    0))

(defn record-new-account!
  "Record a brand-new Account creation for bucket-key in ephemeral rolling-window memory."
  [limiter bucket-key now-sec]
  (if (and limiter bucket-key)
    (let [ts (long now-sec)
          cutoff (- ts signup-network-window-seconds)
          updated (swap! limiter
                         (fn [{:keys [max-buckets creations] :as state}]
                           (let [bounded (evict-if-full creations max-buckets cutoff bucket-key)
                                 kept (conj (prune-timestamps (get bounded bucket-key []) cutoff) ts)]
                             (assoc state :creations (assoc bounded bucket-key kept)))))]
      (count (get-in updated [:creations bucket-key] [])))
    0))

(defn record-disposable-rejection!
  "Record a disposable-email rejection for bucket-key in ephemeral rolling-window memory
   and return the updated rolling count."
  [limiter bucket-key now-sec]
  (if (and limiter bucket-key)
    (let [ts (long now-sec)
          cutoff (- ts signup-network-window-seconds)
          updated (swap! limiter
                         (fn [{:keys [max-buckets disposable-rejections] :as state}]
                           (let [bounded (evict-if-full disposable-rejections max-buckets cutoff bucket-key)
                                 kept (conj (prune-timestamps (get bounded bucket-key []) cutoff) ts)]
                             (assoc state :disposable-rejections (assoc bounded bucket-key kept)))))]
      (count (get-in updated [:disposable-rejections bucket-key] [])))
    1))

(defn log-abuse-signal!
  "Emit a structured, secret-free JUL WARNING Operator abuse signal."
  [kind {:keys [auth-method network-prefix network-fingerprint asn count limit domain]}]
  (let [method-label (case auth-method
                       :google-oauth "google_oauth"
                       :email-otp "email_otp"
                       "unknown")
        include-domain? (and (contains? #{:disposable-email-rejected :disposable-email-burst} kind)
                             (seq domain))
        message (str "signup-abuse-signal"
                     " kind=" (abuse-signal-label kind)
                     " auth_method=" method-label
                     " network=" (or network-prefix "unknown")
                     " fp=" (or network-fingerprint "none")
                     " asn=" (or asn "unknown")
                     (when (some? count) (str " count=" count))
                     (when (some? limit) (str " limit=" limit))
                     (when include-domain? (str " domain=" domain)))]
    (.warning ^Logger oauth-logger message)))

(defn verify-turnstile-for-otp!
  "Verify Cloudflare Turnstile for an Email OTP send when configured.
   Returns {:ok true} when permitted, or an error map when rejected or unavailable."
  [ctx turnstile-token net-ctx email safe-target]
  (let [verifier (:auth/turnstile-verifier ctx)
        configured? (boolean (and verifier (turnstile/configured? verifier)))]
    (if-not configured?
      {:ok true :outcome :bypassed-unconfigured}
      (let [clean-token (non-blank-trimmed turnstile-token)
            token-present? (boolean clean-token)
            raw-outcome (when token-present?
                          (:outcome (turnstile/verify-token!
                                     verifier
                                     (cond-> {:token clean-token}
                                       (:raw-ip net-ctx) (assoc :remote-ip (:raw-ip net-ctx))))))
            outcome (classify-turnstile-verification
                     {:configured? true
                      :token-present? token-present?
                      :provider-verified? (= :passed raw-outcome)
                      :provider-available? (not= :unavailable raw-outcome)})]
        (cond
          (permits-otp-send? outcome)
          {:ok true :outcome outcome}

          (= :unavailable outcome)
          (do
            (log-abuse-signal! :turnstile-unavailable
                               (assoc net-ctx :auth-method :email-otp))
            {:error :turnstile-unavailable
             :email (or (normalize email) email)
             :return-to safe-target
             :message "Verification is temporarily unavailable. Please try again shortly, or continue with Google."})

          :else
          (do
            (log-abuse-signal! :turnstile-rejected
                               (assoc net-ctx :auth-method :email-otp))
            {:error :turnstile-rejected
             :email (or (normalize email) email)
             :return-to safe-target
             :message "Please complete the verification check before requesting a 6-digit code, or continue with Google."}))))))

;; --- Post-Commit External Identity Deletion ---

(defn external-identity-deletion-route
  "Route :user/deleted (strictly for non-blank :provider-user-id) and :user/external-identity-deleted
   events into the keyed :user/external-identity-deletions To-Do Read Model by :user-id."
  [event]
  (case (:event/type event)
    :user/deleted
    (if (and (uuid? (:user-id event))
             (non-blank-trimmed (:provider-user-id event)))
      [[(:user-id event) event]]
      [])

    :user/external-identity-deleted
    (if (uuid? (:user-id event))
      [[(:user-id event) event]]
      [])

    []))

(defn external-identity-deletion-state
  "Pure keyed read-model reducer for :user/external-identity-deletions."
  [state event]
  (case (:event/type event)
    :user/deleted
    (when-let [provider-user-id (non-blank-trimmed (:provider-user-id event))]
      {:user-id (:user-id event)
       :provider-user-id provider-user-id
       :cleaned false
       :requested-at (or (some-> (:event/timestamp event) str)
                         (now-iso-string))
       :revision (:event/id event)})

    :user/external-identity-deleted
    (if state
      (assoc state
             :cleaned true
             :cleaned-at (:cleaned-at event)
             :revision (:event/id event))
      {:user-id (:user-id event)
       :provider-user-id (:provider-user-id event)
       :cleaned true
       :requested-at (:cleaned-at event)
       :cleaned-at (:cleaned-at event)
       :revision (:event/id event)})

    state))

(defn external-identity-deleted-transition
  "Build a CAS-guarded command result confirming external AuthProvider identity deletion for a deleted Account."
  [existing {:keys [provider-user-id cleaned-at]}]
  (let [user-id (:user-id existing)
        expected-rev (:revision existing)
        user-tag [:user user-id]
        ev (es/->event {:type :user/external-identity-deleted
                        :tags #{user-tag}
                        :body {:user-id user-id
                               :provider-user-id provider-user-id
                               :cleaned-at cleaned-at}})]
    {:command-result/events [ev]
     :command-result/cas {:types events/external-identity-deletion-types
                          :tags #{user-tag}
                          :reverse? true
                          :limit 1
                          :predicate-fn (fn [history]
                                          (= expected-rev
                                             (reduce (fn [_ e] (reduced (:event/id e))) nil history)))}
     :command/result {:user-id user-id
                      :provider-user-id provider-user-id
                      :cleaned true
                      :cleaned-at cleaned-at}}))

(defn external-identity-deletion-retry-period-tag
  "Derive a deterministic 5-minute period tag for CAS-guarding external identity deletion retry ticks across nodes."
  [^Instant tick]
  (let [bucket (quot (.getEpochSecond tick) 300)]
    [:external-identity-deletion-retry-period
     (UUID/nameUUIDFromBytes (.getBytes (str "user-external-identity-deletion-retry-5m:" bucket)
                                        StandardCharsets/UTF_8))]))
