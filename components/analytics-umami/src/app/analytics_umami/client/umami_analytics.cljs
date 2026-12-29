(ns app.analytics-umami.client.umami-analytics
  "First-party Umami before-send hygiene wrapper enforcing UTM-only query retention,
   same-origin referrer sanitization, same-pathname deduplication, and localStorage opt-out."
  (:require [clojure.string :as str]
            [goog.object :as gobj]))

(def ^:private allowed-utm-params
  #{"utm_source" "utm_medium" "utm_campaign" "utm_term" "utm_content"})

(defonce ^:private last-tracked-pathname (atom nil))

(defn- disabled-in-storage? []
  (try
    (boolean (when-let [storage (.-localStorage js/window)]
               (.getItem storage "umami.disabled")))
    (catch :default _
      false)))

(defn- allowed-domains-from-script []
  (try
    (when-let [script (or (.querySelector js/document
                                          "script[data-website-id][data-before-send=\"grainUmamiBeforeSend\"]")
                          (.querySelector js/document "script[data-website-id]"))]
      (let [raw (or (.getAttribute script "data-domains") "")
            domains (->> (str/split raw #",")
                         (map #(str/lower-case (str/trim %)))
                         (remove str/blank?)
                         set)]
        (when (seq domains)
          domains)))
    (catch :default _
      nil)))

(defn- sanitize-pathname
  "Normalize a URL pathname so it always starts with a leading slash.
   Adopters can extend this function to redact private parameterized routes."
  [raw-path]
  (let [path (if (some? raw-path) (str raw-path) "/")]
    (if (str/starts-with? path "/")
      path
      (str "/" path))))

(defn- current-origin []
  (or (some-> (.-location js/window) .-origin)
      "https://example.invalid"))

(defn- sanitize-relative-url [raw-url]
  (try
    (let [parsed (js/URL. (if (some? raw-url) (str raw-url) "/") (current-origin))
          clean-path (sanitize-pathname (.-pathname parsed))
          kept (js/URLSearchParams.)]
      (.forEach (.-searchParams parsed)
                (fn [value key]
                  (let [lower-key (str/lower-case (or key ""))]
                    (when (and (contains? allowed-utm-params lower-key)
                               (string? value)
                               (not (str/blank? value)))
                      (.append kept lower-key value)))))
      (let [qs (.toString kept)]
        {:pathname clean-path
         :url (if (seq qs) (str clean-path "?" qs) clean-path)}))
    (catch :default _
      {:pathname "/" :url "/"})))

(defn- sanitize-referrer [raw-referrer]
  (if-not (string? raw-referrer)
    raw-referrer
    (let [trimmed (str/trim raw-referrer)]
      (if (str/blank? trimmed)
        ""
        (try
          (let [loc-origin (some-> (.-location js/window) .-origin)
                ref-url (js/URL. trimmed loc-origin)]
            (if (and loc-origin
                     (= (str/lower-case (.-origin ref-url))
                        (str/lower-case loc-origin)))
              (let [{:keys [url]} (sanitize-relative-url (str (.-pathname ref-url)
                                                              (.-search ref-url)))]
                (str (.-origin ref-url) url))
              trimmed))
          (catch :default _
            trimmed))))))

(defn- grain-umami-before-send [event-type payload]
  (try
    (if (or (nil? payload) (not (object? payload)) (disabled-in-storage?))
      false
      (let [allowed-domains (allowed-domains-from-script)
            current-host (-> (or (gobj/get payload "hostname")
                                 (some-> (.-location js/window) .-hostname)
                                 "")
                             str
                             str/trim
                             str/lower-case)]
        (if (and allowed-domains
                 (or (str/blank? current-host)
                     (not (contains? allowed-domains current-host))))
          false
          (let [raw-url (or (gobj/get payload "url")
                            (if-let [loc (.-location js/window)]
                              (str (.-pathname loc) (.-search loc) (.-hash loc))
                              "/"))
                {:keys [pathname url]} (sanitize-relative-url raw-url)
                custom-name (gobj/get payload "name")
                has-custom-name? (and (string? custom-name) (not (str/blank? custom-name)))]
            (if (and (= "event" event-type)
                     (not has-custom-name?)
                     (some? @last-tracked-pathname)
                     (= @last-tracked-pathname pathname))
              false
              (do
                (when (and (= "event" event-type) (not has-custom-name?))
                  (reset! last-tracked-pathname pathname))
                (js/Object.assign #js {}
                                  payload
                                  #js {"url" url
                                       "referrer" (sanitize-referrer (gobj/get payload "referrer"))})))))))
    (catch :default _
      false)))

(defn init!
  "Register the global window.grainUmamiBeforeSend callback for Umami's data-before-send hook."
  []
  (gobj/set js/window "grainUmamiBeforeSend" grain-umami-before-send))
