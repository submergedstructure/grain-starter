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
            [clojure.string :as str]
            [config.core :as config]
            [integrant.core :as ig]
            [io.pedestal.http :as http]
            [io.pedestal.http.route :as route]
            [io.pedestal.interceptor :as interceptor]
            [nrepl.server :as nrepl]
            [app.analytics.interface :as analytics]
            [app.analytics-umami.interface :as analytics-umami]
            [app.status-service.interface]
            [app.ui-agent.interface :as agent]
            [app.ui-agent-sdk.interface :as sdk]
            [app.user-service.interface :as users]
            [app.web-api.auth-config :as auth-config]
            [app.web-api.auth-http :as auth-http])
  (:import [java.net ServerSocket]
           [java.nio.file Files]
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

(def ^:private immutable-asset-cache-control
  "public, max-age=31536000, immutable")

(def ^:private unversioned-asset-cache-control
  "public, max-age=300, s-maxage=86400, stale-while-revalidate=86400")

(def ^:private sse-cache-control
  "no-cache, no-store, no-transform")

(defn- header-value [headers target-name]
  (let [needle (str/lower-case target-name)]
    (some (fn [[k v]]
            (when (= needle (str/lower-case (name k)))
              v))
          headers)))

(defn- versioned-asset-path? [uri]
  (boolean
   (and (string? uri)
        (or (re-find #"-[0-9a-f]{12}\.js\z" uri)
            (re-find #"-\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?\.js\z" uri)))))

(defn- static-asset-request? [ui-asset-root {:keys [request-method uri]}]
  (and (contains? #{:get :head} request-method)
       (string? uri)
       (or (= "/favicon.ico" uri)
           (and (string? ui-asset-root)
                (str/starts-with? uri (str ui-asset-root "/"))))))

(defn- sse-response? [headers]
  (when-let [content-type (header-value headers "content-type")]
    (str/starts-with? (str/lower-case (str content-type)) "text/event-stream")))

(defn- apply-edge-headers [ui-asset-root request {:keys [status headers] :as response}]
  (cond
    (sse-response? headers)
    (update response :headers assoc
            "Cache-Control" sse-cache-control
            "X-Accel-Buffering" "no")

    (and (= 200 status) (static-asset-request? ui-asset-root request))
    (update response :headers assoc
            "Cache-Control" (if (versioned-asset-path? (:uri request))
                              immutable-asset-cache-control
                              unversioned-asset-cache-control))

    (nil? (header-value headers "cache-control"))
    (update response :headers assoc "Cache-Control" "no-store")

    :else response))

(defn- edge-cache-headers [ui-asset-root]
  (interceptor/interceptor
   {:name ::edge-cache-headers
    :leave (fn [{:keys [request response] :as request-context}]
             (if response
               (assoc request-context :response (apply-edge-headers ui-asset-root request response))
               request-context))}))

(defmethod ig/init-key ::http [_ {:keys [context host port ui-asset-root agent-adapter]}]
  (let [analytics-provider (:analytics/provider context)
        analytics-script-origins (when (analytics/configured? analytics-provider)
                                   (analytics/csp-script-origins analytics-provider))
        analytics-connect-origins (when (analytics/configured? analytics-provider)
                                    (analytics/csp-connect-origins analytics-provider))
        analytics-head (when (analytics/configured? analytics-provider)
                         (analytics/head-elements analytics-provider ui-asset-root))
        csp-settings (cond-> {:default-src "'self'"
                              :object-src "'none'"
                              :base-uri "'self'"
                              :script-src (str/join " " (concat ["'self'" "'unsafe-eval'" "https://challenges.cloudflare.com"]
                                                                analytics-script-origins))
                              :frame-src "'self' https://challenges.cloudflare.com"
                              :style-src "'self' 'unsafe-inline'"}
                       (seq analytics-connect-origins)
                       (assoc :connect-src (str/join " " (cons "'self'" analytics-connect-origins))))
        routes (set/union
                (auth-http/with-session
                 context
                 (set/union (auth-http/routes context)
                            (commands/routes context)
                            (queries/routes context)
                            (datastar/routes context {}
                              {:datastar/shim-opts
                               {:datastar-url (str ui-asset-root "/datastar-rocket-1.0.5.js")
                                :head (concat (list [:script {:type "module"
                                                              :src (str ui-asset-root "/starbase-modal-95880e351cf3.js")}]
                                                    [:script {:type "module"
                                                              :src (str ui-asset-root "/starbase-details-944a4431231b.js")}]
                                                    [:script {:type "module"
                                                              :src (str ui-asset-root "/starbase-toggle-3ac44fbb4e28.js")}]
                                                    (agent/page-head (or agent-adapter sdk/adapter) ui-asset-root))
                                              analytics-head)}})
                            #{["/actions" :post [(datastar/action-handler context {})] :route-name ::actions]}))
                #{["/healthcheck" :get
                   (fn [_]
                     {:status 200
                      :headers {"Content-Type" "text/plain; charset=utf-8"
                                "Cache-Control" "no-store"}
                      :body "OK"})
                   :route-name ::health]
                  ["/healthcheck" :head
                   (fn [_]
                     {:status 200
                      :headers {"Content-Type" "text/plain; charset=utf-8"
                                "Cache-Control" "no-store"}
                      :body ""})
                   :route-name ::health-head]})
        service-map (-> {::http/host host
                         ::http/port port
                         ::http/join? false
                         ::http/resource-path "web-api/public"
                         ::http/secure-headers {:content-security-policy-settings csp-settings}
                         ::http/routes (route/expand-routes routes)}
                        http/default-interceptors
                        (update ::http/interceptors #(into [(edge-cache-headers ui-asset-root)] %)))]
    (web/start service-map)))
(defmethod ig/halt-key! ::http [_ server] (web/stop server))

(defn- nrepl-bound-port [server]
  (or (:port server)
      (when-let [^ServerSocket socket (:server-socket server)]
        (.getLocalPort socket))))

(defmethod ig/init-key ::nrepl [_ {:keys [port]}]
  (let [server (nrepl/start-server :bind "127.0.0.1" :port port)
        bound-port (nrepl-bound-port server)
        port-file (.getCanonicalFile (io/file ".nrepl-port"))]
    (try
      (when-not (and (integer? bound-port) (<= 1 bound-port 65535))
        (throw (ex-info "Unable to determine bound nREPL port" {:port bound-port})))
      (spit port-file (str bound-port "\n"))
      {:server server :port bound-port :port-file port-file}
      (catch Throwable cause
        (io/delete-file port-file true)
        (try
          (nrepl/stop-server server)
          (catch Throwable _
            nil))
        (throw cause)))))

(defmethod ig/halt-key! ::nrepl [_ {:keys [server port-file]}]
  (try
    (when server
      (nrepl/stop-server server))
    (finally
      (when port-file
        (io/delete-file port-file true)))))

(defn- connection [settings]
  (case (keyword (:event-store-conn/type settings))
    :sqlite {:type :sqlite :database-file (:event-store-conn/database-file settings)}
    :postgres {:type :postgres
               :server-name (:event-store-conn/server-name settings)
               :port-number (:event-store-conn/port-number settings)
               :database-name (:event-store-conn/database-name settings)
               :username (:event-store-conn/username settings)
               :password (:event-store-conn/password settings)}))

(defn- configured-analytics-provider [settings]
  (let [raw (:analytics/provider settings)]
    (if (analytics/provider? raw)
      raw
      (analytics-umami/provider settings))))

(defn- configuration [{:keys [nrepl-port] :as settings}]
  (let [tenant-id (java.util.UUID/fromString (str (:tenant-id settings)))
        analytics-provider (configured-analytics-provider settings)]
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
                               :analytics/provider analytics-provider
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
