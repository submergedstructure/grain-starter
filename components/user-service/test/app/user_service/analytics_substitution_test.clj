(ns app.user-service.analytics-substitution-test
  "Brick tests verifying provider-neutral AnalyticsProvider substitution across
   participating user-service HTML views while keeping local-google-oauth-page
   untracked."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [app.analytics.interface :as analytics]
            [app.analytics.interface.protocol :as protocol]
            [app.user-service.interface :as users]))

(defn- render-participating-pages [analytics-provider asset-root]
  [["home-page" (users/home-page {:email nil
                                  :ui-asset-root asset-root
                                  :analytics-provider analytics-provider})]
   ["sign-in-page" (users/sign-in-page {:return-to "/"
                                        :ui-asset-root asset-root
                                        :analytics-provider analytics-provider})]
   ["verify-otp-page" (users/verify-otp-page {:email "user@example.org"
                                              :return-to "/"
                                              :ui-asset-root asset-root
                                              :analytics-provider analytics-provider})]
   ["account-page" (users/account-page {:email "user@example.org"
                                        :ui-asset-root asset-root
                                        :analytics-provider analytics-provider})]
   ["account-deleted-page" (users/account-deleted-page {:ui-asset-root asset-root
                                                        :analytics-provider analytics-provider})]])

(deftest user-service-views-substitute-analytics-providers-without-consumer-changes
  (testing "nil and noop-provider emit zero analytics tags across all pages"
    (doseq [provider [nil (analytics/noop-provider)]
            [label html] (render-participating-pages provider "/assets")]
      (is (not (str/includes? html "data-analytics-stub")) label)
      (is (not (str/includes? html "umami")) label)
      (is (not (str/includes? html "data-website-id")) label)))

  (testing "stub-provider injects deterministic head HTML across all participating pages"
    (let [stub (analytics/stub-provider {:script-url "https://stub.metrics.test/tracker.js"})]
      (doseq [[label html] (render-participating-pages stub "/static")]
        (is (str/includes? html "src=\"https://stub.metrics.test/tracker.js\"") label)
        (is (str/includes? html "data-analytics-stub=\"true\"") label)
        (is (str/includes? html "data-asset-root=\"/static\"") label)
        (when (= "account-page" label)
          (let [body (or (second (re-find #"(?is)<body\b[^>]*>(.*?)</body>" html)) html)]
            (is (not (re-find #"(?i)analytics|umami|opt[- ]?out|cookie consent" body))
                "/account body must render zero cookie banners or analytics opt-out controls"))))))

  (testing "custom AnalyticsProvider reify substitutes cleanly"
    (let [custom (reify protocol/AnalyticsProvider
                   (provider-kind [_] :custom)
                   (configured? [_] true)
                   (csp-script-origins [_] ["https://custom.metrics.test"])
                   (csp-connect-origins [_] ["https://custom.metrics.test"])
                   (head-elements [_ _] ())
                   (head-html [_ root]
                     (str "<script defer src=\"" root "/custom-analytics.js\"></script>")))]
      (doseq [[label html] (render-participating-pages custom "/assets")]
        (is (str/includes? html "<script defer src=\"/assets/custom-analytics.js\"></script>") label))))

  (testing "local-google-oauth-page never injects analytics tags"
    (let [html (users/local-google-oauth-page {:code-challenge "pkce-123"})]
      (is (not (str/includes? html "umami")))
      (is (not (str/includes? html "data-website-id")))
      (is (not (str/includes? html "data-analytics-stub"))))))
