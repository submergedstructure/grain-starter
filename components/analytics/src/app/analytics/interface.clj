(ns app.analytics.interface
  (:require [clojure.string :as str]
            [app.analytics.interface.protocol :as protocol])
  (:import [java.net URI URLDecoder URLEncoder]
           [java.nio.charset StandardCharsets]))

;; --- Protocol Dispatch ---

(def allowed-utm-params
  "Standard UTM campaign query parameters preserved by zero-PII URL and referrer hygiene."
  #{"utm_source" "utm_medium" "utm_campaign" "utm_term" "utm_content"})

(def default-stub-script-url
  "Default script URL used by stub-provider when none is supplied."
  "https://analytics.stub.test/script.js")

(defn- non-blank [value]
  (when (string? value)
    (let [trimmed (str/trim value)]
      (when (seq trimmed) trimmed))))

(defn escape-html
  "Escape HTML special characters for safe attribute and text rendering."
  [value]
  (-> (str value)
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;")
      (str/replace "'" "&#39;")))

(defn provider?
  "Return true when value satisfies the AnalyticsProvider protocol."
  [value]
  (satisfies? protocol/AnalyticsProvider value))

(defn provider-kind
  "Return the keyword identifying the configured AnalyticsProvider, or :noop when nil."
  [provider]
  (if provider
    (protocol/provider-kind provider)
    :noop))

(defn configured?
  "Return true when the AnalyticsProvider is actively configured."
  [provider]
  (boolean (and provider (protocol/configured? provider))))

(defn csp-script-origins
  "Return the ordered vector of CSP script-src origins required by provider."
  [provider]
  (if (configured? provider)
    (vec (or (protocol/csp-script-origins provider) []))
    []))

(defn csp-connect-origins
  "Return the ordered vector of CSP connect-src origins required by provider."
  [provider]
  (if (configured? provider)
    (vec (or (protocol/csp-connect-origins provider) []))
    []))

(defn head-elements
  "Return Hiccup head elements to inject on Datastar pages for provider."
  [provider asset-root]
  (if (configured? provider)
    (or (seq (protocol/head-elements provider (or (non-blank asset-root) "/assets")))
        ())
    ()))

(defn head-html
  "Return HTML head markup to inject on server-rendered pages for provider, or nil when unconfigured."
  [provider asset-root]
  (when (configured? provider)
    (protocol/head-html provider (or (non-blank asset-root) "/assets"))))

;; --- Zero-PII Hygiene & Pageview Evaluation ---

(defn- uri->origin [^URI uri]
  (let [scheme (str/lower-case (.getScheme uri))
        host (str/lower-case (.getHost uri))
        port (.getPort uri)
        default-port? (or (neg? port)
                          (and (= "https" scheme) (= 443 port))
                          (and (= "http" scheme) (= 80 port)))]
    (str scheme "://" host (when-not default-port? (str ":" port)))))

(defn- normalize-origin [raw-origin]
  (when-let [trimmed (non-blank raw-origin)]
    (try
      (let [uri (URI. trimmed)]
        (when (and (.getScheme uri) (.getHost uri))
          (uri->origin uri)))
      (catch Exception _
        nil))))

(defn- strip-url-origin [raw-url]
  (let [s (str (or raw-url ""))]
    (if-let [[_ _ rest-part] (re-matches #"^([A-Za-z][A-Za-z0-9+.-]*://[^/?#]+)(.*)$" s)]
      (if (str/blank? rest-part) "/" rest-part)
      s)))

(defn sanitize-pathname
  "Extract and normalize a relative pathname from a URL or path, stripping origin, query string, and hash fragment."
  [raw-path]
  (let [relative (strip-url-origin raw-path)
        no-hash (first (str/split relative #"#" 2))
        no-query (first (str/split (or no-hash "") #"\?" 2))]
    (if (str/blank? no-query)
      "/"
      (if (str/starts-with? no-query "/")
        no-query
        (str "/" no-query)))))

(defn- decode-query-component [value]
  (try
    (URLDecoder/decode (str value) StandardCharsets/UTF_8)
    (catch Exception _
      (str value))))

(defn- encode-query-component [value]
  (URLEncoder/encode (str value) StandardCharsets/UTF_8))

(defn sanitize-url
  "Strip hash fragments and every query parameter except non-blank standard UTM campaign parameters."
  [raw-url]
  (let [relative (strip-url-origin raw-url)
        no-hash (first (str/split relative #"#" 2))
        [raw-path raw-query] (str/split (or no-hash "") #"\?" 2)
        clean-path (sanitize-pathname raw-path)
        kept-pairs (when (and (string? raw-query) (not (str/blank? raw-query)))
                     (keep (fn [pair]
                             (when-not (str/blank? pair)
                               (let [[raw-k raw-v] (str/split pair #"=" 2)
                                     k (str/lower-case (str/trim (decode-query-component raw-k)))
                                     v (when (some? raw-v) (decode-query-component raw-v))]
                                 (when (and (contains? allowed-utm-params k)
                                            (string? v)
                                            (not (str/blank? v)))
                                   (str (encode-query-component k) "=" (encode-query-component v))))))
                           (str/split raw-query #"&")))]
    (if (seq kept-pairs)
      (str clean-path "?" (str/join "&" kept-pairs))
      clean-path)))

(defn sanitize-referrer
  "Apply UTM-only query and hash stripping to same-origin referrers while preserving external referrers cleanly."
  [raw-referrer current-origin]
  (when-let [trimmed (non-blank raw-referrer)]
    (let [norm-current (normalize-origin current-origin)]
      (if-let [[_ ref-origin-raw rest-part] (re-matches #"^([A-Za-z][A-Za-z0-9+.-]*://[^/?#]+)(.*)$" trimmed)]
        (let [norm-ref (normalize-origin ref-origin-raw)]
          (if (and norm-current norm-ref (= norm-current norm-ref))
            (str norm-current (sanitize-url (if (str/blank? rest-part) "/" rest-part)))
            trimmed))
        trimmed))))

(defn sanitize-payload
  "Combine zero-PII URL, pathname, and same-origin referrer sanitization into a SanitizedAnalyticsPayload."
  [{:keys [raw-url raw-referrer raw-title current-origin]}]
  {:url (sanitize-url raw-url)
   :pathname (sanitize-pathname raw-url)
   :referrer (sanitize-referrer raw-referrer current-origin)
   :title raw-title})

(defn evaluate-pageview
  "Evaluate whether an analytics event should be :send, :suppress-duplicate, or :drop-excluded."
  [{:keys [payload last-tracked-pathname current-hostname allowed-domains disabled-flag event-name]}]
  (let [host (some-> current-hostname non-blank str/lower-case)
        allowed-set (into #{}
                          (keep #(some-> % non-blank str/lower-case))
                          allowed-domains)
        named-event? (some? (non-blank event-name))
        current-pathname (sanitize-pathname (or (:pathname payload) (:url payload)))]
    (cond
      (boolean disabled-flag)
      :drop-excluded

      (or (nil? host) (not (contains? allowed-set host)))
      :drop-excluded

      named-event?
      :send

      (and (some? last-tracked-pathname)
           (= current-pathname (sanitize-pathname last-tracked-pathname)))
      :suppress-duplicate

      :else
      :send)))

(defn should-send-pageview?
  "Return true strictly when an AnalyticsPageviewDecision permits transmission (:send)."
  [decision]
  (= :send decision))

;; --- Built-in Providers ---

(defn noop-provider
  "Build an unconfigured no-op AnalyticsProvider that emits zero tags, zero CSP origins, and zero external requests."
  []
  (reify protocol/AnalyticsProvider
    (provider-kind [_] :noop)
    (configured? [_] false)
    (csp-script-origins [_] [])
    (csp-connect-origins [_] [])
    (head-elements [_ _] ())
    (head-html [_ _] nil)))

(defn stub-provider
  "Build a deterministic AnalyticsProvider for automated substitution tests."
  ([] (stub-provider {}))
  ([{:keys [script-url script-origins connect-origins head-elements head-html]}]
   (let [resolved-url (or (non-blank script-url) default-stub-script-url)
         derived-origin (or (normalize-origin resolved-url) "https://analytics.stub.test")
         resolved-script-origins (vec (if (some? script-origins) script-origins [derived-origin]))
         resolved-connect-origins (vec (if (some? connect-origins) connect-origins [derived-origin]))]
     (reify protocol/AnalyticsProvider
       (provider-kind [_] :stub)
       (configured? [_] true)
       (csp-script-origins [_] resolved-script-origins)
       (csp-connect-origins [_] resolved-connect-origins)
       (head-elements [_ asset-root]
         (cond
           (fn? head-elements) (head-elements asset-root)
           (some? head-elements) head-elements
           :else (list [:script {:defer true
                                 :src resolved-url
                                 :data-analytics-stub "true"
                                 :data-asset-root asset-root}])))
       (head-html [_ asset-root]
         (cond
           (fn? head-html) (head-html asset-root)
           (some? head-html) head-html
           :else (str "<script defer src=\"" (escape-html resolved-url) "\""
                      " data-analytics-stub=\"true\""
                      " data-asset-root=\"" (escape-html asset-root) "\""
                      "></script>")))))))
