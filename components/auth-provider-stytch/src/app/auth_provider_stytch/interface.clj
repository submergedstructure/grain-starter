(ns app.auth-provider-stytch.interface
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [app.auth-provider.interface.protocol :as protocol]
            [app.email.interface :as email])
  (:import [java.net URI URLEncoder]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.security MessageDigest SecureRandom]
           [java.time Duration Instant]
           [java.util Base64 Locale]
           [java.util.logging Logger]))

(def ^:private stytch-logger
  (Logger/getLogger "app.auth-provider-stytch.interface"))

(def ^:private default-otp-max-attempts 5)
(def ^:private default-otp-resend-cooldown-seconds 60)
(def ^:private default-otp-max-sends-per-hour 10)

(defn- log-http-warning! [event-name status body]
  (.warning ^Logger stytch-logger
            (str event-name
                 " status=" status
                 " error_type=" (or (:error_type body) "unknown")
                 " error_message=" (or (:error_message body) "none")
                 " request_id=" (or (:request_id body) "none"))))

(defn- incomplete-auth-reason [body]
  (let [provider-user-id (or (:user_id body) (get-in body [:user :user_id]))]
    (if (and (string? provider-user-id) (not (str/blank? provider-user-id)))
      "unverified-email"
      "missing-user-id")))

(defn- log-incomplete-warning! [event-name status reason body]
  (.warning ^Logger stytch-logger
            (str event-name
                 " status=" status
                 " reason=" reason
                 " request_id=" (or (:request_id body) "none"))))

(defn- log-transport-warning! [operation cause]
  (.warning ^Logger stytch-logger
            (str operation "-transport-failed"
                 " exception=" (.getSimpleName (class cause)))))

(defn- url-encode [value]
  (URLEncoder/encode (str value) StandardCharsets/UTF_8))

(defn- basic-auth-header [project-id secret]
  (let [raw (str project-id ":" secret)
        encoded (.encodeToString (Base64/getEncoder) (.getBytes raw StandardCharsets/UTF_8))]
    (str "Basic " encoded)))

(defn- parse-json-body [body]
  (when (and (string? body) (not (str/blank? body)))
    (try
      (json/read-str body :key-fn keyword)
      (catch Exception _ nil))))

(defn- request-json! [client base-url auth-header operation method path payload]
  (try
    (let [endpoint (URI/create (str base-url path))
          builder (-> (HttpRequest/newBuilder endpoint)
                      (.timeout (Duration/ofSeconds 10))
                      (.header "Authorization" auth-header)
                      (.header "Accept" "application/json"))]
      (case method
        :post (-> builder
                  (.header "Content-Type" "application/json")
                  (.POST (HttpRequest$BodyPublishers/ofString (json/write-str payload))))
        :delete (.DELETE builder))
      (let [response (.send client (.build builder) (HttpResponse$BodyHandlers/ofString))
            status (.statusCode response)
            body (parse-json-body (.body response))]
        {:status status :body body}))
    (catch Exception cause
      (log-transport-warning! operation cause)
      (throw (ex-info "Stytch authentication request failed"
                      {:auth-provider/category :unavailable}
                      cause)))))

(defn- verified-email-from-user [user preferred-method-id]
  (let [emails (or (:emails user) [])
        preferred (when (seq preferred-method-id)
                    (some (fn [entry]
                            (when (and (= preferred-method-id (:email_id entry))
                                       (true? (:verified entry))
                                       (string? (:email entry))
                                       (not (str/blank? (:email entry))))
                              (:email entry)))
                          emails))
        any-verified (some (fn [entry]
                             (when (and (true? (:verified entry))
                                        (string? (:email entry))
                                        (not (str/blank? (:email entry))))
                               (:email entry)))
                           emails)]
    (or preferred any-verified)))

(defn- auth-result-from-body [body preferred-method-id]
  (let [provider-user-id (or (:user_id body) (get-in body [:user :user_id]))
        addr (verified-email-from-user (:user body) preferred-method-id)]
    (when (and (string? provider-user-id) (not (str/blank? provider-user-id))
               (string? addr) (not (str/blank? addr)))
      {:email addr
       :email-verified? true
       :provider-user-id provider-user-id})))

;; --- Custom EmailSender OTP Challenge Store ---

(defn- now-seconds [clock]
  (long (if clock (clock) (.getEpochSecond (Instant/now)))))

(defn- normalize-email [address]
  (.toLowerCase (.strip ^String (str address)) Locale/ROOT))

(defn- random-six-digit-code [^SecureRandom rng]
  (format "%06d" (.nextInt rng 1000000)))

(defn- otp-code-hash [method-id code]
  (let [digest (MessageDigest/getInstance "SHA-256")
        input (str method-id ":" code)]
    (.digest digest (.getBytes input StandardCharsets/UTF_8))))

(defn- prune-otp-state [state now]
  (let [hour-cutoff (- now 3600)
        challenges (into {}
                         (filter (fn [[_ ch]]
                                   (and (not (:used ch))
                                        (< now (:expires-at ch)))))
                         (:challenges state))
        sends (into {}
                    (keep (fn [[addr timestamps]]
                            (let [recent (filterv #(>= % hour-cutoff) timestamps)]
                              (when (seq recent)
                                [addr recent]))))
                    (:sends-by-email state))]
    {:challenges challenges
     :sends-by-email sends}))

(defn- remove-one-timestamp [timestamps target]
  (loop [remaining timestamps
         acc []
         removed? false]
    (if (empty? remaining)
      acc
      (let [head (first remaining)]
        (if (and (not removed?) (= head target))
          (recur (rest remaining) acc true)
          (recur (rest remaining) (conj acc head) removed?))))))

(defn- send-custom-email-otp!
  [{:keys [email-sender otp-from otp-reply-to otp-state otp-rng otp-clock
           otp-resend-cooldown-seconds otp-max-sends-per-hour]}
   {:keys [email expiration-minutes]}]
  (let [canonical (normalize-email email)
        exp-mins (max 1 (min 10 (int (or expiration-minutes 10))))
        now (now-seconds otp-clock)
        expires-at (+ now (* 60 exp-mins))
        code (random-six-digit-code otp-rng)
        method-id (str "email-otp-" (random-uuid))
        code-hash (otp-code-hash method-id code)
        reserved (volatile! nil)]
    (swap! otp-state
           (fn [s]
             (let [pruned (prune-otp-state s now)
                   recent (get-in pruned [:sends-by-email canonical] [])
                   last-sent (peek recent)]
               (cond
                 (and last-sent (pos? otp-resend-cooldown-seconds)
                      (< (- now last-sent) otp-resend-cooldown-seconds))
                 (do
                   (vreset! reserved :rate-limited)
                   pruned)

                 (and (pos? otp-max-sends-per-hour)
                      (>= (count recent) otp-max-sends-per-hour))
                 (do
                   (vreset! reserved :rate-limited)
                   pruned)

                 :else
                 (let [without-prior (into {}
                                           (remove (fn [[_ ch]] (= canonical (:email ch))))
                                           (:challenges pruned))]
                   (vreset! reserved :ok)
                   {:challenges (assoc without-prior method-id
                                       {:method-id method-id
                                        :email canonical
                                        :code-hash code-hash
                                        :expires-at expires-at
                                        :attempts 0
                                        :used false})
                    :sends-by-email (assoc (:sends-by-email pruned)
                                           canonical
                                           (conj recent now))})))))
    (when (= :rate-limited @reserved)
      (throw (ex-info "Please wait before requesting another code."
                      {:auth-provider/category :rate-limited})))
    (try
      (email/send-email! email-sender
                         (email/otp-email-message {:from otp-from
                                                   :reply-to otp-reply-to
                                                   :to canonical
                                                   :code code
                                                   :expiration-minutes exp-mins}))
      {:method-id method-id}
      (catch clojure.lang.ExceptionInfo ex
        (swap! otp-state
               (fn [s]
                 (let [updated-sends (remove-one-timestamp (get-in s [:sends-by-email canonical] []) now)]
                   (-> s
                       (update :challenges dissoc method-id)
                       (update :sends-by-email
                               (fn [m]
                                 (if (seq updated-sends)
                                   (assoc m canonical updated-sends)
                                   (dissoc m canonical))))))))
        (let [cat (case (:email/category (ex-data ex))
                    :invalid :invalid
                    :rate-limited :rate-limited
                    :unavailable)]
          (throw (ex-info (case cat
                            :rate-limited "Please wait before requesting another code."
                            :invalid "Could not send a verification code to that address."
                            "Email OTP delivery is temporarily unavailable.")
                          {:auth-provider/category cat}
                          ex)))))))

(defn- authenticate-custom-email-otp!
  [{:keys [otp-state otp-clock otp-max-attempts]}
   {:keys [method-id code]}]
  (let [now (now-seconds otp-clock)
        clean-code (str/trim (str code))
        candidate-hash (when (and (string? method-id) (not (str/blank? method-id)))
                         (otp-code-hash method-id clean-code))
        outcome (volatile! :invalid)]
    (when candidate-hash
      (swap! otp-state
             (fn [s]
               (let [pruned (prune-otp-state s now)
                     record (get-in pruned [:challenges method-id])]
                 (cond
                   (nil? record)
                   (do
                     (vreset! outcome :invalid)
                     pruned)

                   (MessageDigest/isEqual ^bytes (:code-hash record) ^bytes candidate-hash)
                   (do
                     (vreset! outcome {:ok {:email (:email record)
                                            :email-verified? true}})
                     (update pruned :challenges dissoc method-id))

                   :else
                   (let [next-attempts (inc (:attempts record))]
                     (if (>= next-attempts otp-max-attempts)
                       (do
                         (vreset! outcome :rate-limited)
                         (update pruned :challenges dissoc method-id))
                       (do
                         (vreset! outcome :invalid)
                         (assoc-in pruned [:challenges method-id :attempts] next-attempts)))))))))
    (let [res @outcome]
      (cond
        (map? res) (:ok res)
        (= :rate-limited res)
        (throw (ex-info "Too many verification attempts. Please request a new code."
                        {:auth-provider/category :rate-limited}))
        :else nil))))

(defn provider
  "Build a Stytch Consumer Auth provider supporting Google OAuth, Email 6-digit OTP, and user deletion.
   When :email-sender is supplied, 6-digit Email OTPs are generated and verified in-app and delivered
   through that EmailSender (e.g. Resend, SES, or Mailpit) while Google OAuth and Stytch user deletion
   remain on Stytch Consumer Auth."
  [{:keys [project-id secret public-token base-url
           email-sender otp-from otp-reply-to otp-clock
           otp-max-attempts otp-resend-cooldown-seconds otp-max-sends-per-hour]}]
  (let [clean-base (str/replace (or base-url "https://api.stytch.com") #"/$" "")
        _ (when-not (and (string? project-id) (not (str/blank? project-id))
                         (string? secret) (not (str/blank? secret))
                         (string? public-token) (not (str/blank? public-token))
                         (string? clean-base) (not (str/blank? clean-base)))
            (throw (ex-info "Configure Stytch project-id, secret, public-token, and base-url" {})))
        _ (when (and (some? email-sender) (not (email/sender? email-sender)))
            (throw (ex-info "Configured email-sender must satisfy EmailSender" {})))
        auth-header (basic-auth-header project-id secret)
        client (-> (HttpClient/newBuilder)
                   (.connectTimeout (Duration/ofSeconds 5))
                   .build)
        custom-otp (when email-sender
                     {:email-sender email-sender
                      :otp-from (or otp-from email/default-otp-from)
                      :otp-reply-to (or otp-reply-to email/default-support-email)
                      :otp-state (atom {:challenges {} :sends-by-email {}})
                      :otp-rng (SecureRandom.)
                      :otp-clock otp-clock
                      :otp-max-attempts (max 1 (int (or otp-max-attempts default-otp-max-attempts)))
                      :otp-resend-cooldown-seconds (max 0 (int (if (some? otp-resend-cooldown-seconds)
                                                                 otp-resend-cooldown-seconds
                                                                 default-otp-resend-cooldown-seconds)))
                      :otp-max-sends-per-hour (max 0 (int (if (some? otp-max-sends-per-hour)
                                                             otp-max-sends-per-hour
                                                             default-otp-max-sends-per-hour)))})]
    (reify protocol/AuthProvider
      (provider-kind [_] :stytch)

      (send-email-otp! [_ {:keys [email expiration-minutes] :as opts}]
        (if custom-otp
          (send-custom-email-otp! custom-otp opts)
          (let [exp (max 1 (min 10 (int (or expiration-minutes 10))))
                {:keys [status body]} (request-json! client clean-base auth-header
                                                     "stytch-otp-send"
                                                     :post "/v1/otps/email/login_or_create"
                                                     {:email email :expiration_minutes exp})]
            (cond
              (<= 200 status 299)
              (let [method-id (:email_id body)
                    provider-user-id (:user_id body)]
                (when-not (and (string? method-id) (not (str/blank? method-id)))
                  (log-incomplete-warning! "stytch-otp-send-incomplete" status "missing-email-id" body)
                  (throw (ex-info "Stytch OTP response did not include an email_id"
                                  {:auth-provider/category :unavailable})))
                (cond-> {:method-id method-id}
                  (and (string? provider-user-id) (not (str/blank? provider-user-id)))
                  (assoc :provider-user-id provider-user-id)))

              (= 429 status)
              (do
                (log-http-warning! "stytch-otp-send-failed" status body)
                (throw (ex-info "Please wait before requesting another code."
                                {:auth-provider/category :rate-limited :status status})))

              (<= 400 status 499)
              (do
                (log-http-warning! "stytch-otp-send-failed" status body)
                (throw (ex-info (or (:error_message body) "Could not send a verification code to that address.")
                                {:auth-provider/category :invalid :status status})))

              :else
              (do
                (log-http-warning! "stytch-otp-send-failed" status body)
                (throw (ex-info "Stytch OTP delivery is temporarily unavailable."
                                {:auth-provider/category :unavailable :status status})))))))

      (authenticate-email-otp! [_ {:keys [method-id code] :as opts}]
        (if custom-otp
          (authenticate-custom-email-otp! custom-otp opts)
          (let [{:keys [status body]} (request-json! client clean-base auth-header
                                                     "stytch-otp-authenticate"
                                                     :post "/v1/otps/authenticate"
                                                     {:method_id method-id :code code})]
            (cond
              (<= 200 status 299)
              (or (auth-result-from-body body method-id)
                  (do
                    (log-incomplete-warning! "stytch-otp-authenticate-incomplete"
                                             status
                                             (incomplete-auth-reason body)
                                             body)
                    nil))

              (contains? #{400 401 404} status)
              (do
                (log-http-warning! "stytch-otp-authenticate-failed" status body)
                nil)

              (= 429 status)
              (do
                (log-http-warning! "stytch-otp-authenticate-failed" status body)
                (throw (ex-info "Too many verification attempts. Please request a new code."
                                {:auth-provider/category :rate-limited :status status})))

              :else
              (do
                (log-http-warning! "stytch-otp-authenticate-failed" status body)
                (throw (ex-info "Stytch OTP verification is temporarily unavailable."
                                {:auth-provider/category :unavailable :status status})))))))

      (google-oauth-start-url [_ {:keys [callback-url code-challenge]}]
        (str clean-base "/v1/public/oauth/google/start"
             "?public_token=" (url-encode public-token)
             "&login_redirect_url=" (url-encode callback-url)
             "&signup_redirect_url=" (url-encode callback-url)
             "&provider_prompt=select_account"
             (when (seq code-challenge)
               (str "&code_challenge=" (url-encode code-challenge)))))

      (authenticate-oauth! [_ {:keys [token code-verifier]}]
        (let [payload (cond-> {:token token}
                        (seq code-verifier) (assoc :code_verifier code-verifier))
              {:keys [status body]} (request-json! client clean-base auth-header
                                                   "stytch-oauth-authenticate"
                                                   :post "/v1/oauth/authenticate"
                                                   payload)]
          (cond
            (<= 200 status 299)
            (or (auth-result-from-body body nil)
                (do
                  (log-incomplete-warning! "stytch-oauth-authenticate-incomplete"
                                           status
                                           (incomplete-auth-reason body)
                                           body)
                  nil))

            (contains? #{400 401 404} status)
            (do
              (log-http-warning! "stytch-oauth-authenticate-failed" status body)
              nil)

            :else
            (do
              (log-http-warning! "stytch-oauth-authenticate-failed" status body)
              (throw (ex-info "Stytch Google OAuth authentication is temporarily unavailable."
                              {:auth-provider/category :unavailable :status status}))))))

      (delete-user! [_ provider-user-id]
        (if (or (nil? provider-user-id) (str/blank? (str provider-user-id)))
          {:deleted true}
          (let [{:keys [status body]} (request-json! client clean-base auth-header
                                                     "stytch-user-delete"
                                                     :delete (str "/v1/users/" (url-encode provider-user-id))
                                                     nil)]
            (cond
              (or (<= 200 status 299) (= 404 status))
              {:deleted true}

              :else
              (do
                (log-http-warning! "stytch-user-delete-failed" status body)
                (throw (ex-info "Stytch user deletion is temporarily unavailable."
                                {:auth-provider/category :unavailable :status status}))))))))))
