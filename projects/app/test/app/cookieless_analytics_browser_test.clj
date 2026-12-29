(ns app.cookieless-analytics-browser-test
  "Playwright Chromium end-to-end tests for optional cookieless Umami pageview
   tracking, zero-PII query/fragment/referrer hygiene, operator self-exclusion
   via localStorage umami.disabled, Datastar/history same-pathname
   deduplication, zero cookies, and blocker/offline resilient degradation."
  (:require [ai.obney.grain.datastar.ui :as ui]
            [ai.obney.grain.schema-util.interface :refer [defschemas]]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [config.core :as config]
            [integrant.core :as ig]
            [app.analytics-umami.interface :as analytics-umami]
            [app.web-api.core :as app])
  (:import [com.microsoft.playwright Browser$NewContextOptions Playwright Route]
           [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.net InetSocketAddress]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.util.function Consumer]))

;; --- Mock Umami Collector & Fixtures ---

(defschemas schemas
  {::probe [:map [:heading {:optional true} :string]]})

(def ^:private mock-umami-tracker-js
  "(function() {
     var script = document.currentScript || document.querySelector('script[data-website-id]');
     if (!script) return;
     var websiteId = script.getAttribute('data-website-id') || '';
     var hostUrl = (script.getAttribute('data-host-url') || new URL(script.src).origin).replace(/\\/+$/, '');
     var beforeSendName = script.getAttribute('data-before-send');
     var domainsAttr = script.getAttribute('data-domains') || '';
     var allowed = domainsAttr.split(',').map(function(s) { return s.trim().toLowerCase(); }).filter(Boolean);

     function sendEvent(customName, customData) {
       try {
         if (localStorage.getItem('umami.disabled')) return;
       } catch (_) {}
       if (allowed.length && allowed.indexOf(window.location.hostname.toLowerCase()) === -1) return;
       var payload = {
         website: websiteId,
         hostname: window.location.hostname,
         language: navigator.language || 'en',
         referrer: document.referrer || '',
         screen: window.screen.width + 'x' + window.screen.height,
         title: document.title || '',
         url: window.location.pathname + window.location.search + window.location.hash
       };
       if (customName) payload.name = customName;
       if (customData) payload.data = customData;
       if (beforeSendName && typeof window[beforeSendName] === 'function') {
         var next = window[beforeSendName]('event', payload);
         if (!next) return;
         payload = next;
       }
       fetch(hostUrl + '/api/send', {
         method: 'POST',
         headers: { 'Content-Type': 'application/json' },
         body: JSON.stringify({ type: 'event', payload: payload })
       }).catch(function() {});
     }

     window.umami = {
       track: function(arg1, arg2) {
         if (typeof arg1 === 'string') {
           sendEvent(arg1, arg2);
         } else {
           sendEvent(null, null);
         }
       }
     };

     var origPush = history.pushState;
     var origReplace = history.replaceState;
     history.pushState = function() {
       var r = origPush.apply(this, arguments);
       sendEvent(null, null);
       return r;
     };
     history.replaceState = function() {
       var r = origReplace.apply(this, arguments);
       sendEvent(null, null);
       return r;
     };
     window.addEventListener('popstate', function() { sendEvent(null, null); });

     sendEvent(null, null);
   })();")

(defn- start-mock-umami-server! []
  (let [events (atom [])
        server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        send-resp (fn [^HttpExchange ex status content-type body]
                    (let [bytes (.getBytes (str body) StandardCharsets/UTF_8)
                          hdrs (.getResponseHeaders ex)]
                      (.set hdrs "Content-Type" content-type)
                      (.set hdrs "Access-Control-Allow-Origin" "*")
                      (.set hdrs "Access-Control-Allow-Headers" "Content-Type")
                      (.set hdrs "Access-Control-Allow-Methods" "GET, POST, OPTIONS")
                      (if (= 204 status)
                        (.sendResponseHeaders ex status -1)
                        (do
                          (.sendResponseHeaders ex status (alength bytes))
                          (with-open [out (.getResponseBody ex)]
                            (.write out bytes))))))]
    (.createContext server "/script.js"
                    (reify HttpHandler
                      (handle [_ ex]
                        (send-resp ex 200 "application/javascript; charset=utf-8" mock-umami-tracker-js))))
    (.createContext server "/api/send"
                    (reify HttpHandler
                      (handle [_ ex]
                        (let [method (.getRequestMethod ex)]
                          (if (= "OPTIONS" method)
                            (send-resp ex 204 "text/plain" "")
                            (let [raw-body (slurp (.getRequestBody ex) :encoding "UTF-8")
                                  parsed (try (json/read-str raw-body :key-fn keyword)
                                              (catch Exception _ {:raw raw-body}))
                                  cookie-hdr (.getFirst (.getRequestHeaders ex) "Cookie")]
                              (swap! events conj {:cookie cookie-hdr
                                                  :type (:type parsed)
                                                  :payload (:payload parsed)})
                              (send-resp ex 200 "application/json" "{\"ok\":true}")))))))
    (.start server)
    (let [port (.getPort (.getAddress server))]
      {:origin (str "http://127.0.0.1:" port)
       :script-url (str "http://127.0.0.1:" port "/script.js")
       :events events
       :stop! #(.stop server 0)})))

(defn- delete-tree! [dir]
  (when (and dir (.exists (io/file dir)))
    (doseq [file (reverse (file-seq (io/file dir)))]
      (io/delete-file file))))

(defn- wait-for-events-count! [events-atom expected-count timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (if (>= (count @events-atom) expected-count)
        @events-atom
        (if (< (System/currentTimeMillis) deadline)
          (do (Thread/sleep 40) (recur))
          @events-atom)))))

(defn- with-running-app-and-mock-umami [f]
  (let [dir (.toFile (Files/createTempDirectory "grain-analytics-browser-" (make-array FileAttribute 0)))
        mock (start-mock-umami-server!)
        opts (config/load-env {:webserver/http-port 0
                               :webserver/http-host "127.0.0.1"
                               :env "dev"
                               :nrepl-port nil
                               :auth/signing-secret "test-signing-secret-at-least-32-characters-long"
                               :event-store-conn/type :sqlite
                               :event-store-conn/database-file (str (io/file dir "events.sqlite"))
                               :analytics/provider "umami"
                               :analytics/umami-website-id "33333333-4444-4555-8666-777777777777"
                               :analytics/umami-script-url (:script-url mock)
                               :analytics/umami-host-url (:origin mock)
                               :analytics/umami-domains "127.0.0.1"})
        system (app/start opts)]
    (try
      (let [jetty (get-in system [::app/http :ai.obney.grain.webserver.core/server :io.pedestal.http/server])
            port (.getLocalPort (first (.getConnectors jetty)))
            origin (str "http://127.0.0.1:" port)]
        (f {:origin origin :mock mock}))
      (finally
        (app/stop system)
        ((:stop! mock))
        (delete-tree! dir)))))

;; --- Browser Hygiene Deduplication Exclusion & Resilience ---

(deftest browser-pageview-hygiene-dedupe-referrer-exclusion-and-resilience
  (with-running-app-and-mock-umami
    (fn [{:keys [origin mock]}]
      (let [events (:events mock)]
        (with-open [playwright (Playwright/create)]
          (let [browser (.launch (.chromium playwright))]
            (try
              (testing "public page strips non-UTM params and fragment, keeps UTM params, emits zero cookies, deduplicates same-pathname updates, and sanitizes same-origin referrer"
                (reset! events [])
                (let [bctx (.newContext browser (Browser$NewContextOptions.))
                      page (.newPage bctx)
                      page-errors (atom [])]
                  (try
                    (.onPageError page (reify Consumer
                                         (accept [_ err] (swap! page-errors conj (str err)))))
                    (.navigate page (str origin "/?q=secret+query&token=abc&utm_source=newsletter&utm_medium=email&page=2#results"))
                    (.waitForLoadState page)
                    (let [received (wait-for-events-count! events 1 4000)]
                      (is (= 1 (count received)) (pr-str received))
                      (when-let [ev (first received)]
                        (is (nil? (:cookie ev)) "Umami collection request must carry zero Cookie header")
                        (is (= "/?utm_source=newsletter&utm_medium=email" (get-in ev [:payload :url])))
                        (is (not (str/includes? (str (get-in ev [:payload :url])) "secret")))
                        (is (not (str/includes? (str (get-in ev [:payload :url])) "token")))
                        (is (not (str/includes? (str (get-in ev [:payload :url])) "#results")))))
                    (is (empty? (.cookies bctx))
                        "Anonymous public pageview must store zero browser cookies")

                    (.evaluate page "() => {
                       history.pushState({}, '', '/?tab=details');
                       history.replaceState({}, '', '/?q=another+secret&filter=1');
                       history.pushState({}, '', '/');
                     }")
                    (Thread/sleep 250)
                    (is (= 1 (count @events))
                        (str "In-place same-pathname pushState/replaceState must suppress duplicate pageviews, got: " (pr-str @events)))

                    (.evaluate page "() => { window.umami.track('starter_demo_event', { step: 1 }); }")
                    (let [after-custom (wait-for-events-count! events 2 3000)]
                      (is (= 2 (count after-custom))
                          "Named custom event on the same pathname must bypass pageview deduplication")
                      (is (= "starter_demo_event" (get-in (second after-custom) [:payload :name])))
                      (is (= "/" (get-in (second after-custom) [:payload :url]))))

                    (reset! events [])
                    (.evaluate page (str "() => {
                       history.replaceState({}, '', '/?q=private+ref&utm_source=nav');
                       window.location.assign('" origin "/auth/sign-in?return-to=%2Faccount&utm_campaign=launch#form');
                     }"))
                    (.waitForURL page "**/auth/sign-in**")
                    (.waitForLoadState page)
                    (let [after-nav (wait-for-events-count! events 1 4000)]
                      (is (= 1 (count after-nav)) (pr-str after-nav))
                      (when-let [ev (first after-nav)]
                        (is (= "/auth/sign-in?utm_campaign=launch" (get-in ev [:payload :url])))
                        (is (= (str origin "/?utm_source=nav") (get-in ev [:payload :referrer])))
                        (is (not (str/includes? (str (get-in ev [:payload :referrer])) "private")))))

                    (is (empty? @page-errors) (pr-str @page-errors))
                    (finally
                      (.close bctx)))))

              (testing "operator self-exclusion via localStorage umami.disabled drops all pageviews"
                (reset! events [])
                (let [bctx (.newContext browser (Browser$NewContextOptions.))
                      page (.newPage bctx)]
                  (try
                    (.addInitScript bctx "window.localStorage.setItem('umami.disabled', '1');")
                    (.navigate page (str origin "/"))
                    (.waitForLoadState page)
                    (Thread/sleep 300)
                    (is (empty? @events)
                        (str "localStorage umami.disabled=1 must drop all pageviews, got: " (pr-str @events)))
                    (finally
                      (.close bctx)))))

              (testing "blocked/offline Umami degrades silently with zero uncaught errors"
                (reset! events [])
                (let [bctx (.newContext browser (Browser$NewContextOptions.))
                      page (.newPage bctx)
                      page-errors (atom [])]
                  (try
                    (.onPageError page (reify Consumer
                                         (accept [_ err] (swap! page-errors conj (str err)))))
                    (.route bctx (str (:origin mock) "/**")
                            (reify Consumer
                              (accept [_ route] (.abort ^Route route "blockedbyclient"))))
                    (.navigate page (str origin "/"))
                    (.waitFor (.locator page "#home-page"))
                    (is (.isVisible (.locator page "#home-page"))
                        "Home page must render cleanly even when Umami is blocked")
                    (is (empty? @events))
                    (is (empty? @page-errors)
                        (str "Blocked Umami must produce zero uncaught page errors, got: " (pr-str @page-errors)))
                    (finally
                      (.close bctx)))))

              (finally
                (.close browser)))))))))

(deftest datastar-page-deduplicates-same-pathname-updates-and-sets-zero-cookies
  (let [mock (start-mock-umami-server!)
        events (:events mock)
        umami-provider (analytics-umami/provider {:env "dev"
                                                  :analytics/provider "umami"
                                                  :analytics/umami-website-id "datastar-browser-1"
                                                  :analytics/umami-script-url (:script-url mock)
                                                  :analytics/umami-host-url (:origin mock)
                                                  :analytics/umami-domains "127.0.0.1"})
        probe-handler (fn [{:keys [query query-registry]}]
                        {:datastar/hiccup
                         (ui/hiccup
                          [:main#app
                           [:h1#ds-heading (or (:heading query) "Initial")]
                           [:button#ds-refresh {:on/click {:effect (ui/refresh ::probe {:heading "Refreshed"})}}
                            "Refresh"]]
                          {:query-registry query-registry})})
        server (ig/init-key ::app/http {:context {:analytics/provider umami-provider
                                                  :query-registry {::probe {:datastar/path "/test/ds-analytics"
                                                                            :authorized? (constantly true)
                                                                            :handler-fn probe-handler}}}
                                        :host "127.0.0.1"
                                        :port 0
                                        :ui-asset-root "/assets"})]
    (try
      (let [jetty (get-in server [:ai.obney.grain.webserver.core/server :io.pedestal.http/server])
            port (.getLocalPort (first (.getConnectors jetty)))
            url (str "http://127.0.0.1:" port "/test/ds-analytics?q=hidden&utm_source=ds#panel")]
        (with-open [playwright (Playwright/create)
                    browser (.launch (.chromium playwright))
                    bctx (.newContext browser (Browser$NewContextOptions.))
                    page (.newPage bctx)]
          (let [page-errors (atom [])]
            (.onPageError page (reify Consumer
                                 (accept [_ err] (swap! page-errors conj (str err)))))
            (.navigate page url)
            (.waitFor (.locator page "#ds-refresh"))
            (let [initial (wait-for-events-count! events 1 4000)]
              (is (= 1 (count initial)))
              (is (= "/test/ds-analytics?utm_source=ds" (get-in (first initial) [:payload :url]))))
            (.click (.locator page "#ds-refresh"))
            (.waitForFunction page "() => document.querySelector('#ds-heading').textContent === 'Refreshed'")
            (.evaluate page "() => { history.replaceState({}, '', '/test/ds-analytics?step=2'); }")
            (Thread/sleep 250)
            (is (= 1 (count @events))
                (str "Datastar refresh and same-pathname URL sync must emit zero duplicate pageviews, got: " (pr-str @events)))
            (is (empty? (.cookies bctx)))
            (is (empty? @page-errors) (pr-str @page-errors)))))
      (finally
        (ig/halt-key! ::app/http server)
        ((:stop! mock))))))
