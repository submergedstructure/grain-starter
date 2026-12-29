(ns app.ui-agent-sdk.client.webmcp-dialogs
  "Register WebMCP snapshot, query, and act tools for opted-in Starbase dialogs using the vendored UI SDK."
  (:require [goog.object :as gobj]
            [shadow.esm :refer [dynamic-import]]))

(def ^:private tag-name "app-agent-dialog")
(def ^:private component-name "app-dialog")
(def ^:private dialog-actions ["open" "close"])
(def ^:private ui-sdk-filename "./ui-sdk-0.1.0-beta.23.js")

(defn- ui-sdk-url []
  (if-let [script (.querySelector js/document "script[src*=\"webmcp.js\"]")]
    (.-href (js/URL. ui-sdk-filename (.-src script)))
    ui-sdk-filename))

(defn- owner-of [button]
  (.closest button tag-name))

(defn- modal-of [owner]
  (.querySelector owner ":scope > sb-modal"))

(defn- define-dialog-primitive [define-primitive]
  (define-primitive
   #js {"name" component-name
        "state" (fn [] #js {"open" false "controlId" ""})
        "controlled" #js ["open" "controlId"]
        "agent" #js {"actions" #js ["setOpen"]}
        "api" (fn [ctx]
                #js {"setOpen"
                     (fn [open? control-id]
                       (let [button (js-invoke ctx "element" "root")
                             owner (owner-of button)
                             modal (modal-of owner)
                             action (if open? "open" "close")
                             prompt-text (.getAttribute owner (str "data-app-" action))]
                         (when (or (not= (.-id owner) control-id)
                                   (not (boolean? open?))
                                   (nil? prompt-text)
                                   (nil? modal)
                                   (.-disabled button))
                           (throw (js/Error. "Action unavailable")))
                         (when-not (= (gobj/get modal "isOpen") open?)
                           (when (and (seq prompt-text) (not (.confirm js/window prompt-text)))
                             (throw (js/Error. "Confirmation declined")))
                           (if open?
                             (.click button)
                             (js-invoke modal "close")))))})
        "slots" (fn [slot]
                  #js {"root"
                       (slot
                        #js {"bind"
                             (fn [button opts]
                               (let [store (gobj/get opts "store")
                                     owner (owner-of button)
                                     sync! (fn []
                                             (js-invoke store "set"
                                                        #js {"controlId" (.-id owner)
                                                             "open" (boolean (some-> (modal-of owner)
                                                                                     (gobj/get "isOpen")))}))]
                                 (sync!)
                                 (.addEventListener owner "sb-open" sync!)
                                 (.addEventListener owner "sb-close" sync!)
                                 (fn []
                                   (.removeEventListener owner "sb-open" sync!)
                                   (.removeEventListener owner "sb-close" sync!))))})})}))

(defn- visible-controls [agent]
  (filterv (fn [row]
             (let [control-id (gobj/get row "controlId")]
               (and (= component-name (gobj/get row "component"))
                    (not (gobj/get row "offPage"))
                    (seq control-id)
                    (= tag-name (some-> (.getElementById js/document control-id) .-localName)))))
           (array-seq (js-invoke agent "snapshot"))))

(defn- describe-control [row]
  (let [control-id (gobj/get row "controlId")
        owner (.getElementById js/document control-id)
        actions (if (gobj/get row "disabled")
                  #js []
                  (into-array (filter #(.hasAttribute owner (str "data-app-" %)) dialog-actions)))]
    #js {"id" control-id
         "label" (gobj/get row "label")
         "open" (gobj/get row "open")
         "actions" actions}))

(defn- find-control [agent id]
  (let [rows (filterv #(= id (gobj/get % "controlId")) (visible-controls agent))]
    (when-not (= 1 (count rows))
      (throw (js/Error. "Control unavailable")))
    (first rows)))

(defn- json-schema [properties required]
  #js {"type" "object"
       "properties" properties
       "required" required
       "additionalProperties" false})

(defn- execute-act [agent input]
  (-> (js/Promise.resolve)
      (.then (fn [_]
               (let [id (gobj/get input "id")
                     action (gobj/get input "action")
                     row (find-control agent id)
                     allowed (array-seq (gobj/get (describe-control row) "actions"))]
                 (when-not (some #(= action %) allowed)
                   (throw (js/Error. "Action unavailable")))
                 (-> (js-invoke agent "act"
                                #js {"steps" #js [#js {"ref" (gobj/get row "ref")
                                                       "action" "setOpen"
                                                       "args" #js [(= "open" action) id]}]})
                     (.then (fn [result]
                              (when-not (gobj/get result "ok")
                                (throw (js/Error. "The dialog action did not complete")))
                              (if-let [current (first (filter #(= id (gobj/get % "controlId"))
                                                              (visible-controls agent)))]
                                (describe-control current)
                                #js {"id" id "available" false})))))))))

(defn- register-with-sdk! [context sdk]
  (let [create-agent (gobj/get sdk "createAgent")
        create-parts (gobj/get sdk "createParts")
        define-primitive (gobj/get sdk "definePrimitive")
        dialog (define-dialog-primitive define-primitive)
        agent (create-agent
               #js {"allow" (fn [step]
                              (and (= component-name (gobj/get step "component"))
                                   (= "setOpen" (gobj/get step "action"))
                                   (not (gobj/get step "confirm"))))})
        id-schema #js {"type" "string"
                       "description" "Stable control ID returned by snapshot"}
        read-hints #js {"readOnlyHint" true
                        "untrustedContentHint" true}
        tools [#js {"name" "snapshot"
                    "description" "List the visible dialogs enabled for browser agents."
                    "inputSchema" (json-schema #js {} #js [])
                    "annotations" read-hints
                    "execute" (fn []
                                (into-array (map describe-control (visible-controls agent))))}
               #js {"name" "query"
                    "description" "Read a dialog and its declared actions."
                    "inputSchema" (json-schema #js {"id" id-schema} #js ["id"])
                    "annotations" read-hints
                    "execute" (fn [input]
                                (describe-control (find-control agent (gobj/get input "id"))))}
               #js {"name" "act"
                    "description" "Perform one declared action on a dialog."
                    "inputSchema" (json-schema
                                   #js {"id" id-schema
                                        "action" #js {"type" "string"
                                                      "enum" (into-array dialog-actions)}}
                                   #js ["id" "action"])
                    "annotations" #js {"consequentialHint" true
                                       "untrustedContentHint" true}
                    "execute" (fn [input]
                                (execute-act agent input))}]
        controller (js/AbortController.)
        signal (.-signal controller)]
    (create-parts dialog
                  #js {"root" #js {"tag" tag-name
                                   "display" "contents"
                                   "target" (fn [owner] (.querySelector owner ":scope > button"))}})
    (-> (js/Promise.all
         (into-array (map #(js-invoke context "registerTool" % #js {"signal" signal}) tools)))
        (.catch (fn [error]
                  (.abort controller)
                  (throw error))))))

(defn register!
  "Dynamically load the vendored UI SDK and register dialog tools with the WebMCP modelContext."
  [context]
  (-> (dynamic-import (ui-sdk-url))
      (.then #(register-with-sdk! context %))))
