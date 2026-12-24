(ns app.web-api.core
  (:require [ai.obney.grain.code-agent-tools.interface :as tools]
            [ai.obney.grain.command-request-handler-v2.interface :as commands]
            [ai.obney.grain.control-plane.interface :as control]
            [ai.obney.grain.datastar.interface :as datastar]
            [ai.obney.grain.event-model-validator.interface :as model]
            [ai.obney.grain.event-store-postgres-v3.interface]
            [ai.obney.grain.event-store-sqlite-v3.interface]
            [ai.obney.grain.event-store-v3.interface :as events]
            [ai.obney.grain.event-tailer.interface :as tailer]
            [ai.obney.grain.kv-store.interface :as kv]
            [ai.obney.grain.kv-store-lmdb.interface :as lmdb]
            [ai.obney.grain.periodic-task.interface :as periodic]
            [ai.obney.grain.pubsub.interface :as pubsub]
            [ai.obney.grain.query-request-handler.interface :as queries]
            [ai.obney.grain.read-model-processor-v2.interface :as read-models]
            [ai.obney.grain.webserver.interface :as web]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [config.core :as config]
            [integrant.core :as ig]
            [io.pedestal.http :as http]
            [nrepl.server :as nrepl]
            [app.status-service.interface]
            [app.ui-agent.interface :as agent]
            [app.ui-agent-sdk.interface :as sdk]
            [app.user-service.interface :as users]
            [app.web-api.auth-config :as auth-config]
            [app.web-api.auth-http :as auth-http])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defmethod ig/init-key ::pubsub [_ config] (pubsub/start config))
(defmethod ig/halt-key! ::pubsub [_ bus] (pubsub/stop bus))

(defmethod ig/init-key ::event-store [_ config]
  (when-let [file (get-in config [:conn :database-file])]
    (io/make-parents file))
  (events/start config))
(defmethod ig/halt-key! ::event-store [_ store] (events/stop store))

(defmethod ig/init-key ::tailer [_ config] (tailer/start config))
(defmethod ig/halt-key! ::tailer [_ worker] (tailer/stop worker))

(defn- remove-cache-dir! [dir]
  (doseq [file (reverse (file-seq (io/file dir)))]
    (io/delete-file file)))

(defmethod ig/init-key ::cache [_ {:keys [map-size]}]
  (read-models/l1-clear!)
  (let [dir (str (Files/createTempDirectory "app-cache-" (make-array FileAttribute 0)))]
    (try
      (kv/start (lmdb/->KV-Store-LMDB {:storage-dir dir :db-name "read-models" :map-size map-size}))
      (catch Throwable cause
        (remove-cache-dir! dir)
        (throw cause)))))

(defmethod ig/halt-key! ::cache [_ cache]
  (kv/stop cache)
  (remove-cache-dir! (get-in cache [:config :storage-dir])))

(defmethod ig/init-key ::context [_ context]
  (model/verify-or-throw! {:event-store (:event-store context)})
  context)

(defmethod ig/init-key ::control-plane [_ {:keys [context]}]
  (control/start (assoc (select-keys context [:event-store :cache]) :context context)))
(defmethod ig/halt-key! ::control-plane [_ node] (control/stop node))

(defmethod ig/init-key ::periodic [_ {:keys [context]}]
  (periodic/start-periodic-triggers!
   {:append-fn (partial events/append (:event-store context))
    :tenant-ids-fn (constantly #{(:tenant-id context)})}))
(defmethod ig/halt-key! ::periodic [_ triggers] (periodic/stop-periodic-triggers! triggers))

(defmethod ig/init-key ::http [_ {:keys [context host port ui-asset-root agent-adapter]}]
  (web/start
   {::http/host host
    :http/port port
    :http/join? false
    ::http/resource-path "web-api/public"
    ::http/secure-headers {:content-security-policy-settings
                           {:default-src "'self'" :object-src "'none'" :base-uri "'self'"
                            :script-src "'self' 'unsafe-eval' https://challenges.cloudflare.com"
                            :frame-src "'self' https://challenges.cloudflare.com"
                            :style-src "'self' 'unsafe-inline'"}}
    :http/routes
    (auth-http/with-session
     context
     (set/union (auth-http/routes context)
               (commands/routes context)
               (queries/routes context)
               (datastar/routes context {}
                 {:datastar/shim-opts
                  {:datastar-url (str ui-asset-root "/datastar-rocket-1.0.5.js")
                   :head (list [:script {:type "module"
                                         :src (str ui-asset-root "/starbase-modal-95880e351cf3.js")}]
                               [:script {:type "module"
                                         :src (str ui-asset-root "/starbase-details-944a4431231b.js")}]
                               [:script {:type "module"
                                         :src (str ui-asset-root "/starbase-toggle-3ac44fbb4e28.js")}]
                               (agent/page-head (or agent-adapter sdk/adapter) ui-asset-root))}})
               #{["/actions" :post [(datastar/action-handler context {})] :route-name ::actions]
                 ["/healthcheck" :get (fn [_] {:status 200 :body "OK"}) :route-name ::health]}))}))
(defmethod ig/halt-key! ::http [_ server] (web/stop server))

(defmethod ig/init-key ::nrepl [_ {:keys [port]}]
  (nrepl/start-server :bind "127.0.0.1" :port port))
(defmethod ig/halt-key! ::nrepl [_ server] (nrepl/stop-server server))

(defn- connection [settings]
  (case (keyword (:event-store-conn/type settings))
    :sqlite {:type :sqlite :database-file (:event-store-conn/database-file settings)}
    :postgres {:type :postgres
               :server-name (:event-store-conn/server-name settings)
               :port-number (:event-store-conn/port-number settings)
               :database-name (:event-store-conn/database-name settings)
               :username (:event-store-conn/username settings)
               :password (:event-store-conn/password settings)}))

(defn- configuration [{:keys [nrepl-port] :as settings}]
  (let [tenant-id (java.util.UUID/fromString (str (:tenant-id settings)))]
    (when (= control/control-plane-tenant-id tenant-id)
      (throw (ex-info "Application tenant ID is reserved by the Grain control plane" {})))
    (cond-> {::pubsub {:type :core-async :topic-fn :event/type}
             ::event-store {:conn (connection settings)
                            :event-pubsub (ig/ref ::pubsub)}
             ::cache {:map-size (* 1024 1024 (:cache-map-size-mb settings))}
             ::tailer {:event-store (ig/ref ::event-store) :event-pubsub (ig/ref ::pubsub)}
             ::context (merge (auth-config/settings settings)
                              {:tenant-id tenant-id :event-store (ig/ref ::event-store)
                               :cache (ig/ref ::cache) :event-pubsub (ig/ref ::pubsub)
                               :event-tailer (ig/ref ::tailer)
                               :auth/signup-limiter (users/new-signup-limiter)})
             ::control-plane {:context (ig/ref ::context)}
             ::periodic {:context (ig/ref ::context)}
             ::http {:port (:webserver/http-port settings)
                     :host (:webserver/http-host settings)
                     :ui-asset-root (:ui/asset-root settings)
                     :agent-adapter (:ui/agent-adapter settings)
                     :context (ig/ref ::context)
                     :control-plane (ig/ref ::control-plane)
                     :periodic (ig/ref ::periodic)}}
      nrepl-port (assoc ::nrepl {:port nrepl-port :http (ig/ref ::http)}))))

(defn start
  ([] (start config/env))
  ([settings]
   (let [app (try
               (ig/init (configuration settings))
               (catch Throwable cause
                 (when-let [partial-system (:system (ex-data cause))]
                   (ig/halt! partial-system))
                 (throw cause)))]
     (try
       (when (= "dev" (name (:env settings)))
         (tools/install! {:mode :dev :system app :context (::context app)}))
       app
       (catch Throwable cause
         (ig/halt! app)
         (throw cause))))))

(defn stop [app] (ig/halt! app))

(defn -main [& _]
  (let [app (start)]
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(stop app)))))
