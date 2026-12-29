(ns app.ui-agent-sdk.client.webmcp
  "Bootstrap WebMCP browser-agent tool registration when document.modelContext is available."
  (:require [goog.object :as gobj]
            [app.ui-agent-sdk.client.webmcp-dialogs :as dialogs]))

(defn- wrap-get-tools! [context ready]
  (let [orig-get-tools (.bind (gobj/get context "getTools") context)]
    (try
      (js/Object.defineProperty
       context "getTools"
       #js {"configurable" true
            "writable" true
            "value" (fn []
                      (.then ready (fn [_] (orig-get-tools))))})
      (catch :default _
        nil))))

(defn init!
  "Register dialog tools against document.modelContext when the host browser exposes WebMCP."
  []
  (when-let [context (gobj/get js/document "modelContext")]
    (when (fn? (gobj/get context "registerTool"))
      (let [ready (dialogs/register! context)]
        (cond
          (fn? (gobj/get context "waitForToolsUntil"))
          (js-invoke context "waitForToolsUntil" ready)

          (fn? (gobj/get context "getTools"))
          (wrap-get-tools! context ready))))))
