(ns app.analytics-umami.interface
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [app.analytics.interface :as analytics]
            [app.analytics.interface.protocol :as protocol])
  (:import [java.net URI]
           [java.security MessageDigest]))

;; --- Defaults & Constants ---

(def default-script-url
  "Default Umami Cloud tracker script URL."
  "https://cloud.umami.is/script.js")

(def cloud-script-origin
  "Origin of the default Umami Cloud script host."
  "https://cloud.umami.is")

(def cloud-gateway-origins
  "Umami Cloud collection gateway origins permitted in CSP connect-src when using Umami Cloud."
  ["https://api-gateway.umami.dev"
   "https://gateway.umami.is"])

(def before-send-callback-name
  "Global window callback name registered by umami-analytics.js for Umami's data-before-send hook."
  "grainUmamiBeforeSend")

(def helper-asset-filename
  "First-party hygiene wrapper script filename served under <ui-asset-root>/."
  "umami-analytics.js")

(def ^:private static-asset-resource-prefix
  "web-api/public/assets/")

(def ^:private disabled-config
  {:status :disabled
   :provider :none
   :website-id nil
   :script-url nil
   :script-origin nil
   :collect-origins []
   :allowed-domains []
   :host-url nil
   :error-message nil})

;; --- Asset Revision Hashing ---

(defn- compute-asset-revision [filename]
  (when-let [res (io/resource (str static-asset-resource-prefix filename))]
    (with-open [in (.openStream res)]
      (let [digest (.digest (MessageDigest/getInstance "SHA-256") (.readAllBytes in))]
        (subs (apply str (map #(format "%02x" (bit-and % 0xff)) digest)) 0 12)))))

(def ^:private asset-revision
  (memoize compute-asset-revision))

(defn versioned-helper-path
  "Build the cache-busted path to umami-analytics.js with a 12-hex SHA-256 query revision."
  [asset-root]
  (let [root (if (and (string? asset-root) (not (str/blank? asset-root)))
               (str/replace (str/trim asset-root) #"/+\z" "")
               "/assets")
        base (str root "/" helper-asset-filename)]
    (if-let [revision (asset-revision helper-asset-filename)]
      (str base "?v=" revision)
      base)))

;; --- Configuration Resolution & Validation ---

(defn- invalid-config [message]
  (assoc disabled-config
         :status :invalid
         :error-message message))

(defn- trimmed-str [value]
  (when (string? value)
    (let [trimmed (str/trim value)]
      (when-not (str/blank? trimmed)
        trimmed))))

(defn- parse-provider-token [raw]
  (cond
    (nil? raw) {:ok true :value nil}
    (keyword? raw) (let [s (str/lower-case (str/trim (name raw)))]
                     {:ok true :value (when-not (str/blank? s) s)})
    (string? raw) (let [s (str/lower-case (str/trim raw))]
                    {:ok true :value (when-not (str/blank? s) s)})
    :else {:ok false :error "Invalid analytics/provider; expected :none, :umami, or an AnalyticsProvider instance."}))

(defn- valid-website-id? [value]
  (boolean
   (and (string? value)
        (not (str/blank? value))
        (re-matches #"\A[^\s\"'<>&`\p{Cntrl}]+\z" value))))

(defn- valid-domain? [domain]
  (boolean
   (and (string? domain)
        (re-matches #"\A[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*\z"
                    domain))))

(defn- parse-allowed-domains [raw]
  (cond
    (nil? raw)
    {:ok true :domains nil}

    (string? raw)
    (let [trimmed (str/trim raw)]
      (if (str/blank? trimmed)
        {:ok true :domains nil}
        (let [segments (str/split trimmed #"," -1)
              cleaned (mapv #(str/lower-case (str/trim %)) segments)]
          (if (every? valid-domain? cleaned)
            {:ok true :domains (vec (distinct cleaned))}
            {:ok false
             :error "Invalid analytics/umami-domains: provide comma-separated bare hostnames without schemes, paths, ports, wildcards, or blank segments."}))))

    (sequential? raw)
    (if (empty? raw)
      {:ok true :domains nil}
      (if (every? string? raw)
        (let [cleaned (mapv #(str/lower-case (str/trim %)) raw)]
          (if (every? valid-domain? cleaned)
            {:ok true :domains (vec (distinct cleaned))}
            {:ok false
             :error "Invalid analytics/umami-domains: provide bare hostnames without schemes, paths, ports, wildcards, or blank entries."}))
        {:ok false
         :error "Invalid analytics/umami-domains: expected comma-separated hostname string."}))

    :else
    {:ok false
     :error "Invalid analytics/umami-domains: expected comma-separated hostname string."}))

(defn- uri->origin [^URI uri]
  (let [scheme (str/lower-case (.getScheme uri))
        host (str/lower-case (.getHost uri))
        port (.getPort uri)
        default-port? (or (neg? port)
                          (and (= "https" scheme) (= 443 port))
                          (and (= "http" scheme) (= 80 port)))]
    (str scheme "://" host (when-not default-port? (str ":" port)))))

(defn- validate-url [raw-url dev-mode? require-path? field-label]
  (let [trimmed (trimmed-str raw-url)]
    (cond
      (nil? trimmed)
      {:ok false :error (str "Invalid " field-label ": URL must be a non-blank string.")}

      (re-find #"[\s\"'<>&`\p{Cntrl}]" trimmed)
      {:ok false :error (str "Invalid " field-label ": URL contains whitespace or unsafe characters.")}

      :else
      (try
        (let [uri (URI. trimmed)
              scheme (some-> (.getScheme uri) str/lower-case)
              host (some-> (.getHost uri) str/lower-case)
              path (.getRawPath uri)
              allowed-scheme? (or (= "https" scheme)
                                  (and dev-mode?
                                       (= "http" scheme)
                                       (contains? #{"127.0.0.1" "localhost" "[::1]"} host)))]
          (cond
            (or (nil? scheme) (str/blank? host))
            {:ok false :error (str "Invalid " field-label ": URL must include scheme and host.")}

            (not allowed-scheme?)
            {:ok false
             :error (str "Invalid " field-label ": must use HTTPS (HTTP loopback is allowed only in dev mode).")}

            (some? (.getRawUserInfo uri))
            {:ok false :error (str "Invalid " field-label ": userinfo is not permitted.")}

            (some? (.getRawQuery uri))
            {:ok false :error (str "Invalid " field-label ": query strings are not permitted.")}

            (some? (.getRawFragment uri))
            {:ok false :error (str "Invalid " field-label ": URL fragments are not permitted.")}

            (and require-path? (or (nil? path) (str/blank? path) (= "/" path)))
            {:ok false :error (str "Invalid " field-label ": must include a script path.")}

            :else
            {:ok true
             :url (if require-path? trimmed (str/replace trimmed #"/+\z" ""))
             :origin (uri->origin uri)}))
        (catch Exception _
          {:ok false :error (str "Invalid " field-label ": malformed URI.")})))))

(defn resolve-config
  "Resolve and validate optional cookieless Umami analytics configuration from :analytics/* or unnamespaced keys."
  [opts]
  (let [cfg (or opts {})
        raw-provider (if (contains? cfg :provider) (:provider cfg) (:analytics/provider cfg))
        raw-website-id (if (contains? cfg :website-id) (:website-id cfg) (:analytics/umami-website-id cfg))
        raw-script-url (if (contains? cfg :script-url) (:script-url cfg) (:analytics/umami-script-url cfg))
        raw-domains (if (contains? cfg :allowed-domains) (:allowed-domains cfg) (:analytics/umami-domains cfg))
        raw-host-url (if (contains? cfg :host-url) (:host-url cfg) (:analytics/umami-host-url cfg))
        dev-mode? (if (contains? cfg :dev-mode)
                    (boolean (:dev-mode cfg))
                    (let [env-val (:env cfg)]
                      (= "dev" (when env-val (str/lower-case (str/trim (name env-val)))))))
        provider-res (parse-provider-token raw-provider)]
    (cond
      (not (:ok provider-res))
      (invalid-config (:error provider-res))

      (= "none" (:value provider-res))
      disabled-config

      (and (some? (:value provider-res)) (not= "umami" (:value provider-res)))
      (invalid-config
       (str "Unknown analytics provider " (pr-str (:value provider-res)) "; expected :none or :umami."))

      :else
      (let [provider-str (:value provider-res)
            website-id (trimmed-str raw-website-id)
            domains-res (parse-allowed-domains raw-domains)
            domains-blank? (and (:ok domains-res) (nil? (:domains domains-res)))]
        (cond
          (and (nil? provider-str) (nil? website-id) domains-blank?)
          disabled-config

          (and (some? raw-website-id) (not (string? raw-website-id)))
          (invalid-config "Invalid analytics/umami-website-id: expected a non-blank string.")

          (nil? website-id)
          (invalid-config
           "Incomplete Umami analytics configuration: configure both analytics/umami-website-id and analytics/umami-domains, or set analytics/provider to :none.")

          (not (valid-website-id? website-id))
          (invalid-config
           "Invalid analytics/umami-website-id: must not contain whitespace or HTML-unsafe characters.")

          (not (:ok domains-res))
          (invalid-config (:error domains-res))

          (empty? (:domains domains-res))
          (invalid-config
           "Incomplete Umami analytics configuration: configure both analytics/umami-website-id and analytics/umami-domains, or set analytics/provider to :none.")

          :else
          (let [effective-script-url (or (trimmed-str raw-script-url)
                                         default-script-url)
                script-res (validate-url effective-script-url dev-mode? true "analytics/umami-script-url")
                host-str (trimmed-str raw-host-url)
                host-res (when (or (some? host-str)
                                   (and (some? raw-host-url) (not (string? raw-host-url))))
                           (validate-url raw-host-url dev-mode? false "analytics/umami-host-url"))]
            (cond
              (not (:ok script-res))
              (invalid-config (:error script-res))

              (and host-res (not (:ok host-res)))
              (invalid-config (:error host-res))

              :else
              (let [script-origin (:origin script-res)
                    host-origin (:origin host-res)
                    collect-origins (->> (concat [script-origin]
                                                 (when (= cloud-script-origin script-origin)
                                                   cloud-gateway-origins)
                                                 (when host-origin
                                                   [host-origin]))
                                         distinct
                                         vec)]
                {:status :enabled
                 :provider :umami
                 :website-id website-id
                 :script-url (:url script-res)
                 :script-origin script-origin
                 :collect-origins collect-origins
                 :allowed-domains (:domains domains-res)
                 :host-url (:url host-res)
                 :error-message nil}))))))))

(defn enabled?
  "Return true strictly when an AnalyticsConfigResolution is valid and enabled for Umami."
  [resolution]
  (boolean (and (map? resolution)
                (= :enabled (:status resolution))
                (= :umami (:provider resolution)))))

;; --- Umami AnalyticsProvider Implementation ---

(defn- umami-head-elements [resolution asset-root]
  (let [domains (str/join "," (:allowed-domains resolution))
        host-url (:host-url resolution)
        umami-attrs (cond-> {:defer true
                             :src (:script-url resolution)
                             :data-website-id (:website-id resolution)
                             :data-domains domains
                             :data-before-send before-send-callback-name
                             :data-exclude-hash "true"}
                      (some? host-url)
                      (assoc :data-host-url host-url))]
    (list
     [:script {:defer true
               :src (versioned-helper-path asset-root)}]
     [:script umami-attrs])))

(defn- umami-head-html [resolution asset-root]
  (let [domains (str/join "," (:allowed-domains resolution))
        host-url (:host-url resolution)]
    (str "<script defer src=\"" (analytics/escape-html (versioned-helper-path asset-root)) "\"></script>"
         "<script defer src=\"" (analytics/escape-html (:script-url resolution)) "\""
         " data-website-id=\"" (analytics/escape-html (:website-id resolution)) "\""
         " data-domains=\"" (analytics/escape-html domains) "\""
         " data-before-send=\"" before-send-callback-name "\""
         " data-exclude-hash=\"true\""
         (when (some? host-url)
           (str " data-host-url=\"" (analytics/escape-html host-url) "\""))
         "></script>")))

(defn provider
  "Validate analytics settings and build a cookieless Umami AnalyticsProvider, or a noop-provider when disabled.
   Throws ex-info on partial or invalid configuration."
  [opts]
  (let [resolution (resolve-config opts)]
    (case (:status resolution)
      :disabled
      (analytics/noop-provider)

      :invalid
      (throw (ex-info (str "Invalid analytics configuration: " (:error-message resolution))
                      {:analytics/config resolution}))

      :enabled
      (let [script-origins [(:script-origin resolution)]
            connect-origins (vec (:collect-origins resolution))]
        (reify protocol/AnalyticsProvider
          (provider-kind [_] :umami)
          (configured? [_] true)
          (csp-script-origins [_] script-origins)
          (csp-connect-origins [_] connect-origins)
          (head-elements [_ asset-root]
            (umami-head-elements resolution asset-root))
          (head-html [_ asset-root]
            (umami-head-html resolution asset-root)))))))
