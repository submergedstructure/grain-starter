(ns app.analytics.interface-test
  "Unit tests for the provider-neutral AnalyticsProvider protocol, built-in
   noop/stub providers, and zero-PII URL, referrer, and pageview hygiene."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [app.analytics.interface :as analytics]
            [app.analytics.interface.protocol :as protocol]))

;; --- Provider Protocol & Built-In Implementations ---

(deftest noop-provider-and-nil-emit-zero-tags-and-zero-csp-origins
  (let [noop (analytics/noop-provider)]
    (is (analytics/provider? noop))
    (is (false? (analytics/provider? nil)))
    (is (false? (analytics/provider? {:provider :umami})))
    (doseq [target [noop nil]]
      (is (= :noop (analytics/provider-kind target)))
      (is (false? (analytics/configured? target)))
      (is (= [] (analytics/csp-script-origins target)))
      (is (= [] (analytics/csp-connect-origins target)))
      (is (empty? (analytics/head-elements target "/assets")))
      (is (nil? (analytics/head-html target "/assets"))))))

(deftest stub-provider-supports-deterministic-substitution
  (testing "default stub-provider exposes deterministic script tag and CSP origins"
    (let [stub (analytics/stub-provider)]
      (is (analytics/provider? stub))
      (is (= :stub (analytics/provider-kind stub)))
      (is (true? (analytics/configured? stub)))
      (is (= ["https://analytics.stub.test"] (analytics/csp-script-origins stub)))
      (is (= ["https://analytics.stub.test"] (analytics/csp-connect-origins stub)))
      (let [elements (analytics/head-elements stub "/custom-assets")
            html (analytics/head-html stub "/custom-assets")]
        (is (= 1 (count elements)))
        (is (= :script (ffirst elements)))
        (is (= "https://analytics.stub.test/script.js" (:src (second (first elements)))))
        (is (= "/custom-assets" (:data-asset-root (second (first elements)))))
        (is (str/includes? html "https://analytics.stub.test/script.js"))
        (is (str/includes? html "data-analytics-stub=\"true\""))
        (is (str/includes? html "data-asset-root=\"/custom-assets\"")))))

  (testing "custom stub-provider overrides origins and head markup"
    (let [stub (analytics/stub-provider
                {:script-origins ["https://metrics.example.test"]
                 :connect-origins ["https://metrics.example.test" "https://ingest.example.test"]
                 :head-elements (fn [root] [[:script {:defer true :src (str root "/custom-metrics.js")}]])
                 :head-html (fn [root] (str "<script defer src=\"" root "/custom-metrics.js\"></script>"))})]
      (is (= ["https://metrics.example.test"] (analytics/csp-script-origins stub)))
      (is (= ["https://metrics.example.test" "https://ingest.example.test"]
             (analytics/csp-connect-origins stub)))
      (is (= [[:script {:defer true :src "/assets/custom-metrics.js"}]]
             (vec (analytics/head-elements stub nil))))
      (is (= "<script defer src=\"/assets/custom-metrics.js\"></script>"
             (analytics/head-html stub nil)))))

  (testing "custom AnalyticsProvider reify substitutes cleanly through interface functions"
    (let [custom (reify protocol/AnalyticsProvider
                   (provider-kind [_] :custom)
                   (configured? [_] true)
                   (csp-script-origins [_] ["https://custom.example.org"])
                   (csp-connect-origins [_] ["https://collect.example.org"])
                   (head-elements [_ root] [[:meta {:name "custom-analytics" :content root}]])
                   (head-html [_ root] (str "<meta name=\"custom-analytics\" content=\"" root "\">")))]
      (is (analytics/provider? custom))
      (is (= :custom (analytics/provider-kind custom)))
      (is (true? (analytics/configured? custom)))
      (is (= ["https://custom.example.org"] (analytics/csp-script-origins custom)))
      (is (= ["https://collect.example.org"] (analytics/csp-connect-origins custom)))
      (is (= [[:meta {:name "custom-analytics" :content "/assets"}]]
             (vec (analytics/head-elements custom "/assets"))))
      (is (= "<meta name=\"custom-analytics\" content=\"/assets\">"
             (analytics/head-html custom "/assets"))))))

;; --- Zero-PII URL Referrer & Pageview Hygiene ---

(deftest zero-pii-url-and-referrer-sanitization
  (testing "sanitize-pathname normalizes paths and strips origin, query, and fragment"
    (is (= "/" (analytics/sanitize-pathname nil)))
    (is (= "/" (analytics/sanitize-pathname "")))
    (is (= "/" (analytics/sanitize-pathname "https://app.example.com")))
    (is (= "/dashboard" (analytics/sanitize-pathname "dashboard?q=secret#top")))
    (is (= "/items/42" (analytics/sanitize-pathname "https://app.example.com/items/42?token=abc#details"))))

  (testing "sanitize-url keeps only non-blank UTM campaign parameters and strips fragments and other query params"
    (is (= "/search?utm_source=newsletter&utm_medium=email&utm_campaign=launch&utm_term=grain&utm_content=hero"
           (analytics/sanitize-url
            "/search?q=private+query&token=secret&utm_source=newsletter&UTM_MEDIUM=email&utm_campaign=launch&utm_term=grain&utm_content=hero&page=2#results")))
    (is (= "/auth/sign-in"
           (analytics/sanitize-url
            "/auth/sign-in?return-to=%2Faccount&error=oauth-invalid&utm_source=&utm_medium=   #form")))
    (is (= "/docs"
           (analytics/sanitize-url "https://app.example.com/docs?email=user@example.org#intro"))))

  (testing "sanitize-referrer strips non-UTM query params and fragments on same-origin referrers while preserving external referrers"
    (is (nil? (analytics/sanitize-referrer nil "https://app.example.com")))
    (is (nil? (analytics/sanitize-referrer "   " "https://app.example.com")))
    (is (= "https://app.example.com/search?utm_source=digest"
           (analytics/sanitize-referrer
            "https://APP.EXAMPLE.COM:443/search?q=confidential&utm_source=digest#top"
            "https://app.example.com")))
    (is (= "https://app.example.com/account"
           (analytics/sanitize-referrer
            "https://app.example.com/account?token=secret#delete"
            "https://app.example.com")))
    (is (= "https://search.example.net/?q=clojure+grain"
           (analytics/sanitize-referrer
            "https://search.example.net/?q=clojure+grain"
            "https://app.example.com"))))

  (testing "sanitize-payload combines URL, pathname, referrer, and title"
    (is (= {:url "/docs?utm_source=github"
            :pathname "/docs"
            :referrer "https://app.example.com/"
            :title "Docs"}
           (analytics/sanitize-payload
            {:raw-url "/docs?secret=1&utm_source=github#sec"
             :raw-referrer "https://app.example.com/?token=xyz#top"
             :raw-title "Docs"
             :current-origin "https://app.example.com"})))))

(deftest pageview-evaluation-enforces-exclusion-domains-and-deduplication
  (let [base-payload {:url "/dashboard" :pathname "/dashboard"}]
    (testing "localStorage umami.disabled drops all events"
      (let [decision (analytics/evaluate-pageview
                      {:payload base-payload
                       :last-tracked-pathname nil
                       :current-hostname "app.example.com"
                       :allowed-domains ["app.example.com"]
                       :disabled-flag true})]
        (is (= :drop-excluded decision))
        (is (false? (analytics/should-send-pageview? decision)))))

    (testing "hostnames outside allowed-domains are dropped"
      (doseq [host [nil "" "staging.example.com" "localhost"]]
        (is (= :drop-excluded
               (analytics/evaluate-pageview
                {:payload base-payload
                 :last-tracked-pathname nil
                 :current-hostname host
                 :allowed-domains ["app.example.com"]
                 :disabled-flag false}))
            (pr-str host))))

    (testing "initial pageview sends, consecutive identical pathname suppresses duplicate, and pathname change sends"
      (is (= :send
             (analytics/evaluate-pageview
              {:payload base-payload
               :last-tracked-pathname nil
               :current-hostname "APP.EXAMPLE.COM"
               :allowed-domains ["app.example.com"]
               :disabled-flag false})))
      (is (= :suppress-duplicate
             (analytics/evaluate-pageview
              {:payload {:url "/dashboard?utm_source=x" :pathname "/dashboard"}
               :last-tracked-pathname "/dashboard"
               :current-hostname "app.example.com"
               :allowed-domains ["app.example.com"]
               :disabled-flag false})))
      (is (= :send
             (analytics/evaluate-pageview
              {:payload {:url "/account" :pathname "/account"}
               :last-tracked-pathname "/dashboard"
               :current-hostname "app.example.com"
               :allowed-domains ["app.example.com"]
               :disabled-flag false}))))

    (testing "named custom events bypass pageview deduplication on the same pathname"
      (is (= :send
             (analytics/evaluate-pageview
              {:payload base-payload
               :last-tracked-pathname "/dashboard"
               :current-hostname "app.example.com"
               :allowed-domains ["app.example.com"]
               :disabled-flag false
               :event-name "dialog_submitted"}))))))
