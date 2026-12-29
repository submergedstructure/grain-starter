(ns app.analytics-umami.interface-test
  "Unit tests for cookieless Umami analytics configuration validation, Umami
   Cloud and self-hosted CSP origin resolution, cache-busted asset hashing, and
   AnalyticsProvider head markup generation."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [app.analytics.interface :as analytics]
            [app.analytics-umami.interface :as umami])
  (:import [java.security MessageDigest]))

(defn- expected-helper-path [asset-root]
  (let [res (io/resource "web-api/public/assets/umami-analytics.js")]
    (with-open [in (.openStream res)]
      (let [digest (.digest (MessageDigest/getInstance "SHA-256") (.readAllBytes in))
            rev (subs (apply str (map #(format "%02x" (bit-and % 0xff)) digest)) 0 12)]
        (str asset-root "/umami-analytics.js?v=" rev)))))

;; --- Configuration Resolution & Validation ---

(deftest disabled-by-default-and-explicit-none
  (testing "unconfigured settings resolve to :disabled and build a noop provider"
    (let [res (umami/resolve-config {:env "dev"
                                     :analytics/provider nil
                                     :analytics/umami-website-id nil
                                     :analytics/umami-script-url umami/default-script-url
                                     :analytics/umami-domains nil
                                     :analytics/umami-host-url nil})
          prov (umami/provider {:env "dev"})]
      (is (= :disabled (:status res)))
      (is (= :none (:provider res)))
      (is (false? (umami/enabled? res)))
      (is (analytics/provider? prov))
      (is (= :noop (analytics/provider-kind prov)))
      (is (false? (analytics/configured? prov)))
      (is (= [] (analytics/csp-script-origins prov)))
      (is (= [] (analytics/csp-connect-origins prov)))
      (is (empty? (analytics/head-elements prov "/assets")))
      (is (nil? (analytics/head-html prov "/assets")))))

  (testing "explicit provider :none or \"none\" disables analytics even when website-id and domains remain set"
    (doseq [raw-provider [:none "none" " NONE "]]
      (let [opts {:analytics/provider raw-provider
                  :analytics/umami-website-id "11111111-2222-4333-8444-555555555555"
                  :analytics/umami-domains "app.example.com"}
            res (umami/resolve-config opts)
            prov (umami/provider opts)]
        (is (= :disabled (:status res)) (pr-str raw-provider))
        (is (false? (analytics/configured? prov)) (pr-str raw-provider))))))

(deftest umami-cloud-and-self-hosted-resolution-and-head-rendering
  (let [helper-res (io/resource "web-api/public/assets/umami-analytics.js")]
    (is (some? helper-res) "umami-analytics.js must exist on the classpath")
    (when helper-res
      (let [js (slurp helper-res)]
        (is (str/includes? js "window.grainUmamiBeforeSend"))
        (is (not (str/includes? js "/library/personal"))
            "Starter umami-analytics.js must not hardcode downstream private routes")))

    (testing "Umami Cloud default config resolves Cloud gateway connect origins and renders cache-busted scripts"
      (let [website-id "11111111-2222-4333-8444-555555555555"
            opts {:env "production"
                  :analytics/umami-website-id website-id
                  :analytics/umami-domains "App.Example.com, www.example.com, app.example.com"}
            res (umami/resolve-config opts)
            prov (umami/provider opts)
            expected-helper (expected-helper-path "/assets")
            elements (vec (analytics/head-elements prov "/assets"))
            html (analytics/head-html prov "/assets")]
        (is (= :enabled (:status res)))
        (is (= :umami (:provider res)))
        (is (true? (umami/enabled? res)))
        (is (= umami/default-script-url (:script-url res)))
        (is (= ["app.example.com" "www.example.com"] (:allowed-domains res)))
        (is (= :umami (analytics/provider-kind prov)))
        (is (true? (analytics/configured? prov)))
        (is (= ["https://cloud.umami.is"] (analytics/csp-script-origins prov)))
        (is (= ["https://cloud.umami.is"
                "https://api-gateway.umami.dev"
                "https://gateway.umami.is"]
               (analytics/csp-connect-origins prov)))
        (is (= [[:script {:defer true :src expected-helper}]
                [:script {:defer true
                          :src "https://cloud.umami.is/script.js"
                          :data-website-id website-id
                          :data-domains "app.example.com,www.example.com"
                          :data-before-send "grainUmamiBeforeSend"
                          :data-exclude-hash "true"}]]
               elements))
        (is (str/includes? html (str "src=\"" expected-helper "\"")))
        (is (str/includes? html "src=\"https://cloud.umami.is/script.js\""))
        (is (str/includes? html (str "data-website-id=\"" website-id "\"")))
        (is (str/includes? html "data-domains=\"app.example.com,www.example.com\""))
        (is (str/includes? html "data-before-send=\"grainUmamiBeforeSend\""))
        (is (str/includes? html "data-exclude-hash=\"true\""))
        (is (not (str/includes? html "data-host-url")))))

    (testing "self-hosted script-url and custom host-url scope CSP strictly to self-hosted origins"
      (let [opts {:env "production"
                  :analytics/provider :umami
                  :analytics/umami-website-id "site-self-hosted-01"
                  :analytics/umami-script-url "https://analytics.example.org/script.js"
                  :analytics/umami-host-url "https://collect.example.org/"
                  :analytics/umami-domains ["app.example.org"]}
            res (umami/resolve-config opts)
            prov (umami/provider opts)
            elements (vec (analytics/head-elements prov "/static"))
            html (analytics/head-html prov "/static")]
        (is (= :enabled (:status res)))
        (is (= "https://collect.example.org" (:host-url res)))
        (is (= ["https://analytics.example.org"] (analytics/csp-script-origins prov)))
        (is (= ["https://analytics.example.org" "https://collect.example.org"]
               (analytics/csp-connect-origins prov)))
        (is (= "https://collect.example.org"
               (get-in elements [1 1 :data-host-url])))
        (is (str/includes? html "src=\"/static/umami-analytics.js?v="))
        (is (str/includes? html "data-host-url=\"https://collect.example.org\""))))

    (testing "HTTP loopback URLs are allowed strictly in dev mode"
      (let [dev-res (umami/resolve-config {:env "dev"
                                           :analytics/provider "umami"
                                           :analytics/umami-website-id "dev-site-1"
                                           :analytics/umami-domains "127.0.0.1"
                                           :analytics/umami-script-url "http://127.0.0.1:9191/script.js"
                                           :analytics/umami-host-url "http://127.0.0.1:9191"})
            prod-res (umami/resolve-config {:env "production"
                                            :analytics/provider "umami"
                                            :analytics/umami-website-id "dev-site-1"
                                            :analytics/umami-domains "app.example.com"
                                            :analytics/umami-script-url "http://127.0.0.1:9191/script.js"})]
        (is (= :enabled (:status dev-res)))
        (is (= ["http://127.0.0.1:9191"] (:collect-origins dev-res)))
        (is (= :invalid (:status prod-res)))))))

(deftest invalid-and-partial-configurations-fail-fast
  (doseq [[label opts]
          [["website-id without domains"
            {:analytics/umami-website-id "11111111-2222-4333-8444-555555555555"}]
           ["domains without website-id"
            {:analytics/umami-domains "app.example.com"}]
           ["provider umami without website-id or domains"
            {:analytics/provider :umami}]
           ["unknown provider"
            {:analytics/provider "plausible"
             :analytics/umami-website-id "11111111-2222-4333-8444-555555555555"
             :analytics/umami-domains "app.example.com"}]
           ["invalid provider type"
            {:analytics/provider 42}]
           ["malformed website-id with whitespace"
            {:analytics/provider "umami"
             :analytics/umami-website-id "bad id"
             :analytics/umami-domains "app.example.com"}]
           ["malformed website-id with HTML quotes"
            {:analytics/provider "umami"
             :analytics/umami-website-id "bad\"id"
             :analytics/umami-domains "app.example.com"}]
           ["malformed domain with scheme"
            {:analytics/provider "umami"
             :analytics/umami-website-id "site-1"
             :analytics/umami-domains "https://app.example.com"}]
           ["malformed domain with wildcard"
            {:analytics/provider "umami"
             :analytics/umami-website-id "site-1"
             :analytics/umami-domains "*.example.com"}]
           ["malformed domain with empty segment"
            {:analytics/provider "umami"
             :analytics/umami-website-id "site-1"
             :analytics/umami-domains "app.example.com,"}]
           ["script-url without path"
            {:analytics/provider "umami"
             :analytics/umami-website-id "site-1"
             :analytics/umami-domains "app.example.com"
             :analytics/umami-script-url "https://analytics.example.com/"}]
           ["script-url with query string"
            {:analytics/provider "umami"
             :analytics/umami-website-id "site-1"
             :analytics/umami-domains "app.example.com"
             :analytics/umami-script-url "https://cloud.umami.is/script.js?debug=1"}]
           ["script-url with fragment"
            {:analytics/provider "umami"
             :analytics/umami-website-id "site-1"
             :analytics/umami-domains "app.example.com"
             :analytics/umami-script-url "https://cloud.umami.is/script.js#v1"}]
           ["script-url with userinfo"
            {:analytics/provider "umami"
             :analytics/umami-website-id "site-1"
             :analytics/umami-domains "app.example.com"
             :analytics/umami-script-url "https://user:pass@cloud.umami.is/script.js"}]
           ["non-HTTPS remote script-url in dev"
            {:env "dev"
             :analytics/provider "umami"
             :analytics/umami-website-id "site-1"
             :analytics/umami-domains "app.example.com"
             :analytics/umami-script-url "http://analytics.example.com/script.js"}]
           ["non-HTTPS host-url in production"
            {:env "production"
             :analytics/provider "umami"
             :analytics/umami-website-id "site-1"
             :analytics/umami-domains "app.example.com"
             :analytics/umami-host-url "http://127.0.0.1:9000"}]]]
    (testing label
      (let [res (umami/resolve-config opts)]
        (is (= :invalid (:status res)) (str label " => " (pr-str res)))
        (is (string? (:error-message res)) label)
        (is (thrown? clojure.lang.ExceptionInfo (umami/provider opts)) label)))))
