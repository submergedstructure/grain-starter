(ns app.user-service.seo-noindex-test
  "Polylith brick tests ensuring every /auth/* and /account HTML view rendered by
   user-service emits an explicit <meta name=\"robots\" content=\"noindex, nofollow\">
   head tag so authentication and account pages stay out of search indexes."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [app.user-service.interface :as users]))

(defn- extract-meta-robots [html]
  (or (second (re-find #"(?is)<meta\b[^>]*\bname=[\"']robots[\"'][^>]*\bcontent=[\"']([^\"']+)[\"']" html))
      (second (re-find #"(?is)<meta\b[^>]*\bcontent=[\"']([^\"']+)[\"'][^>]*\bname=[\"']robots[\"']" html))))

(deftest auth-and-account-html-views-emit-explicit-noindex-meta-tag
  (doseq [[label html]
          [["sign-in-page" (users/sign-in-page {:return-to "/"})]
           ["verify-otp-page" (users/verify-otp-page {:email "user@example.org" :return-to "/"})]
           ["local-google-oauth-page" (users/local-google-oauth-page {:code-challenge "pkce-challenge"})]
           ["account-page" (users/account-page {:email "user@example.org"})]
           ["account-deleted-page" (users/account-deleted-page)]]]
    (testing (str label " emits <meta name=\"robots\"> containing noindex")
      (let [robots-content (extract-meta-robots html)]
        (is (string? robots-content) (str label " missing <meta name=\"robots\"> tag"))
        (is (str/includes? (str/lower-case (str robots-content)) "noindex")
            (str label " robots meta must include noindex, got: " (pr-str robots-content)))))))
