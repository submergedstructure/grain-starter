#!/usr/bin/env bb

(ns lint-clojure-libraries
  "Enforce Clojure/CLJS library preferences over commonly reinvented Java imports
   and ban Babashka scripting libraries in JVM deps.edn files.
   Usage: bb scripts/lint_clojure_libraries.bb [directory-or-file ...]"
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [rewrite-clj.parser :as parser]
            [rewrite-clj.zip :as z]))

(load-file (str (fs/path (fs/parent *file*) "lint_syntax.bb")))

(def default-roots ["deps.edn" "bases" "components" "projects"])

(def clj-file-pattern
  #"^(?:bases|components|projects)/[^/]+/(?:src|test)/.+\.(?:clj|cljc)$")

(def deps-edn-pattern
  #"^(?:deps\.edn|(?:bases|components|projects)/[^/]+/deps\.edn)$")

(def replaceable-java-classes
  {"java.net.URLEncoder" "ring/ring-codec (ring.util.codec)"
   "java.net.URLDecoder" "ring/ring-codec (ring.util.codec)"
   "java.security.MessageDigest" "buddy/buddy-core"
   "java.security.SecureRandom" "buddy/buddy-core"
   "javax.crypto.Mac" "buddy/buddy-core"
   "javax.crypto.spec.SecretKeySpec" "buddy/buddy-core"
   "java.util.Base64" "buddy/buddy-core"})

(def replaceable-java-prefixes
  [["java.net.http." "hato/hato, clj-http/clj-http, or http-kit/http-kit"]
   ["com.sun.net.httpserver." "http-kit/http-kit (org.httpkit.server) or Ring/Jetty"]])

(def banned-jvm-dep-groups
  #{"babashka" "org.babashka" "io.github.babashka"})

(def legacy-import-allowlist
  "Shrinking grandfather allowlist for starter files authored before this lint.
   Never add new entries; remove entries as files migrate to Clojure libraries."
  {"bases/web-api/src/app/web_api/auth_config.clj"
   #{"java.security.SecureRandom" "java.util.Base64"}
   "bases/web-api/src/app/web_api/auth_http.clj"
   #{"java.net.URLEncoder"}
   "bases/web-api/test/app/web_api/authentication_test.clj"
   #{"com.sun.net.httpserver.HttpHandler"
     "com.sun.net.httpserver.HttpServer"
     "java.net.URLDecoder"
     "java.net.URLEncoder"
     "java.net.http.HttpClient"
     "java.net.http.HttpClient$Redirect"
     "java.net.http.HttpRequest"
     "java.net.http.HttpRequest$BodyPublishers"
     "java.net.http.HttpResponse$BodyHandlers"
     "java.security.MessageDigest"
     "java.util.Base64"}
   "bases/web-api/test/app/web_api/core_test.clj"
   #{"java.net.http.HttpClient"
     "java.net.http.HttpClient$Redirect"
     "java.net.http.HttpRequest"
     "java.net.http.HttpRequest$BodyPublishers"
     "java.net.http.HttpResponse$BodyHandlers"}
   "components/analytics-umami/src/app/analytics_umami/interface.clj"
   #{"java.security.MessageDigest"}
   "components/analytics-umami/test/app/analytics_umami/interface_test.clj"
   #{"java.security.MessageDigest"}
   "components/analytics/src/app/analytics/interface.clj"
   #{"java.net.URLDecoder" "java.net.URLEncoder"}
   "components/auth-provider-local/src/app/auth_provider_local/interface.clj"
   #{"java.net.URLEncoder"
     "java.security.MessageDigest"
     "java.security.SecureRandom"
     "java.util.Base64"}
   "components/auth-provider-local/test/app/auth_provider_local/interface_test.clj"
   #{"java.security.MessageDigest" "java.util.Base64"}
   "components/auth-provider-stytch/src/app/auth_provider_stytch/interface.clj"
   #{"java.net.URLEncoder"
     "java.net.http.HttpClient"
     "java.net.http.HttpRequest"
     "java.net.http.HttpRequest$BodyPublishers"
     "java.net.http.HttpResponse$BodyHandlers"
     "java.security.MessageDigest"
     "java.security.SecureRandom"
     "java.util.Base64"}
   "components/auth-provider-stytch/test/app/auth_provider_stytch/interface_test.clj"
   #{"com.sun.net.httpserver.HttpHandler"
     "com.sun.net.httpserver.HttpServer"
     "java.util.Base64"}
   "components/email-mailpit/src/app/email_mailpit/interface.clj"
   #{"java.net.http.HttpClient"
     "java.net.http.HttpRequest"
     "java.net.http.HttpRequest$BodyPublishers"
     "java.net.http.HttpResponse$BodyHandlers"}
   "components/email-mailpit/test/app/email_mailpit/interface_test.clj"
   #{"com.sun.net.httpserver.HttpHandler" "com.sun.net.httpserver.HttpServer"}
   "components/email-resend/src/app/email_resend/interface.clj"
   #{"java.net.http.HttpClient"
     "java.net.http.HttpRequest"
     "java.net.http.HttpRequest$BodyPublishers"
     "java.net.http.HttpResponse$BodyHandlers"}
   "components/email-resend/test/app/email_resend/interface_test.clj"
   #{"com.sun.net.httpserver.HttpHandler" "com.sun.net.httpserver.HttpServer"}
   "components/turnstile-cloudflare/src/app/turnstile_cloudflare/interface.clj"
   #{"java.net.URLEncoder"
     "java.net.http.HttpClient"
     "java.net.http.HttpRequest"
     "java.net.http.HttpRequest$BodyPublishers"
     "java.net.http.HttpResponse$BodyHandlers"}
   "components/turnstile-cloudflare/test/app/turnstile_cloudflare/interface_test.clj"
   #{"com.sun.net.httpserver.HttpHandler"
     "com.sun.net.httpserver.HttpServer"
     "java.net.URLDecoder"}
   "components/user-service/src/app/user_service/core/logic.clj"
   #{"java.net.URLEncoder"
     "java.security.MessageDigest"
     "java.security.SecureRandom"
     "java.util.Base64"}
   "components/user-service/src/app/user_service/views.clj"
   #{"java.net.URLEncoder" "java.security.MessageDigest"}
   "components/user-service/test/app/user_service/email_test.clj"
   #{"java.net.URLDecoder" "java.security.MessageDigest"}
   "projects/app/test/app/cookieless_analytics_browser_test.clj"
   #{"com.sun.net.httpserver.HttpExchange"
     "com.sun.net.httpserver.HttpHandler"
     "com.sun.net.httpserver.HttpServer"}
   "projects/app/test/app/cookieless_analytics_delivery_test.clj"
   #{"java.net.http.HttpClient"
     "java.net.http.HttpClient$Redirect"
     "java.net.http.HttpRequest"
     "java.net.http.HttpRequest$BodyPublishers"
     "java.net.http.HttpResponse$BodyHandlers"
     "java.security.MessageDigest"}
   "projects/app/test/app/external_identity_deletion_delivery_test.clj"
   #{"com.sun.net.httpserver.HttpHandler"
     "com.sun.net.httpserver.HttpServer"
     "java.net.URLEncoder"
     "java.net.http.HttpClient"
     "java.net.http.HttpClient$Redirect"
     "java.net.http.HttpRequest"
     "java.net.http.HttpRequest$BodyPublishers"
     "java.net.http.HttpResponse$BodyHandlers"}
   "projects/app/test/app/full_app_nrepl_discovery_test.clj"
   #{"java.net.URLDecoder"}
   "projects/app/test/app/signup_hardening_delivery_test.clj"
   #{"com.sun.net.httpserver.HttpHandler"
     "com.sun.net.httpserver.HttpServer"
     "java.net.URLDecoder"
     "java.net.URLEncoder"
     "java.net.http.HttpClient"
     "java.net.http.HttpClient$Redirect"
     "java.net.http.HttpRequest"
     "java.net.http.HttpRequest$BodyPublishers"
     "java.net.http.HttpResponse$BodyHandlers"}})

;; --- Java Import & Qualified Reference Linting ---

(defn- recommendation-for-class [class-name]
  (or (get replaceable-java-classes class-name)
      (some (fn [[prefix rec]]
              (when (str/starts-with? class-name prefix) rec))
            replaceable-java-prefixes)))

(defn- unquoted [form]
  (if (and (seq? form) (contains? #{'quote 'clojure.core/quote} (first form)))
    (second form)
    form))

(defn- expand-import-spec [spec]
  (let [spec (unquoted spec)]
    (cond
      (symbol? spec) [(str spec)]
      (sequential? spec) (let [[pkg & classes] spec]
                           (when (symbol? pkg)
                             (for [c classes :when (symbol? c)]
                               (str pkg "." c))))
      :else [])))

(defn- qualified-class-from-token [sym]
  (when (symbol? sym)
    (let [ns-part (namespace sym)
          name-part (name sym)]
      (cond
        (and ns-part (str/includes? ns-part "."))
        ns-part

        (and (nil? ns-part) (str/includes? name-part "."))
        (str/replace name-part #"\.$" "")

        :else nil))))

(defn- import-form-findings [file tree allowed]
  (for [loc (lint-syntax/nodes (z/of-node* tree))
        :when (and (= :list (z/tag loc))
                   (not (lint-syntax/data? loc)))
        :let [head (lint-syntax/value (z/down loc))]
        :when (or (and (lint-syntax/in-ns? loc) (= :import head))
                  (contains? #{'import 'clojure.core/import} head))
        :let [specs (rest (lint-syntax/value loc))
              pos (select-keys (meta (z/node loc)) [:row :col])]
        cls (mapcat expand-import-spec specs)
        :let [rec (recommendation-for-class cls)]
        :when (and rec (not (contains? allowed cls)))]
    (assoc pos
           :file file
           :class cls
           :message (format "Java import %s has a well-used JVM Clojure replacement (%s). Consult .agents/skills/clojure-libraries/SKILL.md instead of adding new raw Java interop."
                            cls rec))))

(defn- qualified-ref-findings [file tree allowed]
  (for [loc (lint-syntax/nodes (z/of-node* tree))
        :when (and (= :token (z/tag loc))
                   (not (lint-syntax/data? loc))
                   (not (lint-syntax/in-ns? loc)))
        :let [cls (qualified-class-from-token (lint-syntax/value loc))
              rec (when cls (recommendation-for-class cls))]
        :when (and rec (not (contains? allowed cls)))]
    (assoc (select-keys (meta (z/node loc)) [:row :col])
           :file file
           :class cls
           :message (format "Qualified Java reference %s has a well-used JVM Clojure replacement (%s). Consult .agents/skills/clojure-libraries/SKILL.md instead of adding new raw Java interop."
                            cls rec))))

(defn lint-clj-source
  "Return findings for new replaceable Java imports or qualified references in source."
  [file source]
  (try
    (binding [*read-eval* false]
      (let [tree (parser/parse-string-all source)
            allowed (get legacy-import-allowlist file #{})]
        (vec (concat (import-form-findings file tree allowed)
                     (qualified-ref-findings file tree allowed)))))
    (catch Exception error
      [{:file file :row 1 :col 1 :message (str "Cannot lint source: " (ex-message error))}])))

;; --- JVM Dependency File Linting ---

(defn- dep-map-locations [tree]
  (for [loc (lint-syntax/nodes (z/of-node* tree))
        :when (= :map (z/tag loc))
        :let [parent-left (z/left loc)]
        :when (and parent-left
                   (contains? #{:deps :extra-deps :override-deps :default-deps}
                              (lint-syntax/value parent-left)))]
    loc))

(defn lint-deps-source
  "Return findings for Babashka library coordinates in a JVM deps.edn file."
  [file source]
  (try
    (binding [*read-eval* false]
      (let [tree (parser/parse-string-all source)]
        (vec
         (for [map-loc (dep-map-locations tree)
               :let [first-child (z/down map-loc)]
               :when first-child
               key-loc (->> (iterate (comp z/right z/right) first-child)
                            (take-while some?))
               :let [coord (lint-syntax/value key-loc)]
               :when (and (symbol? coord)
                          (contains? banned-jvm-dep-groups (namespace coord)))]
           (assoc (select-keys (meta (z/node key-loc)) [:row :col])
                  :file file
                  :coord coord
                  :message (format "Babashka library %s is not permitted in JVM deps.edn; choose a JVM-native Clojure library per .agents/skills/clojure-libraries/SKILL.md (reserve Babashka libraries for scripts/*.bb)."
                                   coord))))))
    (catch Exception error
      [{:file file :row 1 :col 1 :message (str "Cannot lint deps.edn: " (ex-message error))}])))

;; --- File Discovery & CLI Entry ---

(defn- relative-path [file]
  (-> (fs/relativize (fs/cwd) (fs/normalize (fs/absolutize file)))
      str
      (str/replace "\\" "/")
      (str/replace #"^\./" "")))

(defn- collect-paths [roots]
  (->> roots
       (mapcat (fn [root]
                 (when-not (fs/exists? root)
                   (throw (ex-info "Lint input does not exist" {:path root})))
                 (if (fs/directory? root)
                   (concat (fs/glob root "**.{clj,cljc}")
                           (fs/glob root "**/deps.edn")
                           (when (fs/exists? (fs/path root "deps.edn"))
                             [(fs/path root "deps.edn")]))
                   [(fs/path root)])))
       (map relative-path)
       (remove #(re-find #"(?:^|/)(?:target|node_modules|\.git)/" %))
       distinct
       sort))

(defn -main [& args]
  (try
    (let [roots (if (seq args) args (filter fs/exists? default-roots))
          all-paths (collect-paths roots)
          clj-files (filter #(re-matches clj-file-pattern %) all-paths)
          deps-files (filter #(re-matches deps-edn-pattern %) all-paths)
          findings (concat (mapcat #(lint-clj-source % (slurp %)) clj-files)
                           (mapcat #(lint-deps-source % (slurp %)) deps-files))]
      (doseq [{:keys [file row col message]} findings]
        (println (format "%s:%s:%s: error: %s" file row col message)))
      (if (seq findings)
        (do (println (format "FAIL: %d Clojure library policy violation(s)." (count findings))) 1)
        (do (println (format "OK: Clojure library policy satisfied (%d source/test files, %d deps.edn files checked)."
                             (count clj-files) (count deps-files))) 0)))
    (catch Exception error
      (println "FAIL:" (ex-message error) (ex-data error)) 1)))

(when (= *file* (System/getProperty "babashka.file"))
  (System/exit (apply -main *command-line-args*)))
