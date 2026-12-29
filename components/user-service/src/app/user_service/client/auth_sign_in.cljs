(ns app.user-service.client.auth-sign-in
  "Client-side Google OAuth double-submit guard and bfcache button reset."
  (:require [goog.object :as gobj]))

(defonce ^:private google-submit-in-flight? (atom false))

(defn- reset-google-sign-in-button! []
  (reset! google-submit-in-flight? false)
  (when-let [button (.getElementById js/document "google-sign-in-btn")]
    (set! (.-disabled button) false)
    (.removeAttribute button "aria-disabled")))

(defn- handle-google-oauth-submit! [event]
  (let [button (.getElementById js/document "google-sign-in-btn")]
    (if (or @google-submit-in-flight? (and button (.-disabled button)))
      (.preventDefault event)
      (do
        (reset! google-submit-in-flight? true)
        (when button
          (set! (.-disabled button) true)
          (.setAttribute button "aria-disabled" "true"))))))

(defn- attach-sign-in-guards! []
  (when-let [form (.getElementById js/document "google-oauth-form")]
    (when-not (= "true" (.getAttribute form "data-submit-guard-bound"))
      (.setAttribute form "data-submit-guard-bound" "true")
      (.addEventListener form "submit" handle-google-oauth-submit!))))

(defn init!
  "Initialize the sign-in form double-submit guard and pageshow bfcache reset once per window."
  []
  (when-not (gobj/get js/window "__grainAuthSignInInitialized")
    (gobj/set js/window "__grainAuthSignInInitialized" true)
    (.addEventListener js/window "pageshow"
                       (fn [_]
                         (reset-google-sign-in-button!)
                         (attach-sign-in-guards!)))
    (if (= "loading" (.-readyState js/document))
      (.addEventListener js/document "DOMContentLoaded" attach-sign-in-guards! #js {"once" true})
      (attach-sign-in-guards!))))
