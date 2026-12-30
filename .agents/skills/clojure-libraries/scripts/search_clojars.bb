#!/usr/bin/env bb

(ns clojure-libraries.search-clojars
  "Search Clojars and Maven Central for Clojure and ClojureScript libraries,
   enriching Clojars hits with download counts, latest stable release,
   license, homepage, and cljdoc links."
  (:require [babashka.cli :as cli]
            [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.string :as str]))

;; --- HTTP Helpers ---

(defn- fetch-json [url opts]
  (let [resp (http/get url (merge {:throw false :timeout 15000} opts))]
    (if (= 200 (:status resp))
      {:ok true :data (json/parse-string (:body resp) true)}
      {:ok false :status (:status resp)})))

(defn- coord-str [group artifact]
  (str group "/" artifact))

(defn- cljdoc-url [group artifact]
  (str "https://cljdoc.org/d/" group "/" artifact "/CURRENT"))

(defn- format-downloads [n]
  (cond
    (nil? n) "?"
    (>= n 1000000) (format "%.1fM" (/ (double n) 1000000.0))
    (>= n 1000) (format "%.1fk" (/ (double n) 1000.0))
    :else (str n)))

;; --- Clojars Search & Info ---

(defn- fetch-clojars-artifact [group artifact]
  (let [res (fetch-json (str "https://clojars.org/api/artifacts/" group "/" artifact) {})]
    (when (:ok res) (:data res))))

(defn- enrich-result [{:keys [group_name jar_name version description]}]
  (let [info (fetch-clojars-artifact group_name jar_name)
        stable (or (:latest_release info) (:latest_version info) version)]
    {:coord (coord-str group_name jar_name)
     :version stable
     :downloads (or (:downloads info) 0)
     :description (or (:description info) description "")
     :homepage (:homepage info)
     :licenses (mapv :name (:licenses info))
     :cljdoc (cljdoc-url group_name jar_name)}))

(defn- run-search [raw-args]
  (let [{:keys [args opts]} (cli/parse-args raw-args {:coerce {:limit :long :sort :string}})
        query (str/join " " args)
        limit (max 1 (min 25 (long (or (:limit opts) 10))))
        sort-mode (keyword (or (:sort opts) "downloads"))]
    (when (str/blank? query)
      (throw (ex-info "Usage: search_clojars.bb search <query> [--limit N] [--sort downloads|relevance]"
                      {:babashka/exit 2})))
    (let [{:keys [ok data status]} (fetch-json "https://clojars.org/search"
                                               {:query-params {:q query :format "json"}})
          raw-results (take limit (:results data))]
      (when-not ok
        (throw (ex-info (str "Clojars search request failed (HTTP " status ")") {:babashka/exit 1})))
      (let [enriched (->> raw-results
                          (pmap enrich-result)
                          doall)
            ordered (if (= :downloads sort-mode)
                      (sort-by (comp - :downloads) enriched)
                      enriched)]
        (println (format "Clojars results for %s (showing %d of %d, sorted by %s):"
                         (pr-str query) (count ordered) (or (:total-hits data) 0) (name sort-mode)))
        (println)
        (doseq [{:keys [coord version downloads description homepage cljdoc]} ordered]
          (println (format "%-38s {:mvn/version %s}  [%s dl]"
                           coord (pr-str version) (format-downloads downloads)))
          (when-not (str/blank? description)
            (println (str "  " (first (str/split-lines (str/trim description))))))
          (when-not (str/blank? homepage)
            (println (str "  homepage: " homepage)))
          (println (str "  cljdoc:   " cljdoc))
          (println))))))

(defn- parse-coord [raw]
  (when (and (string? raw) (str/includes? raw "/"))
    (let [[g a] (str/split raw #"/" 2)]
      (when (and (not (str/blank? g)) (not (str/blank? a)))
        [g a]))))

(defn- run-info [raw-args]
  (let [{:keys [args]} (cli/parse-args raw-args {})
        [group artifact] (parse-coord (first args))]
    (when-not (and group artifact)
      (throw (ex-info "Usage: search_clojars.bb info <group/artifact>" {:babashka/exit 2})))
    (let [info (fetch-clojars-artifact group artifact)]
      (when-not info
        (throw (ex-info (str "Artifact not found on Clojars: " group "/" artifact
                             " (try `maven " group "/" artifact "` for Maven Central)")
                        {:babashka/exit 1})))
      (let [stable (or (:latest_release info) (:latest_version info))]
        (println (format "%s/%s {:mvn/version %s}" group artifact (pr-str stable)))
        (println (format "downloads:       %s (%s)" (format-downloads (:downloads info)) (:downloads info)))
        (println (format "latest_release:  %s" (or (:latest_release info) "none")))
        (println (format "latest_version:  %s" (or (:latest_version info) "none")))
        (when-not (str/blank? (:description info))
          (println (format "description:     %s" (str/trim (:description info)))))
        (when-not (str/blank? (:homepage info))
          (println (format "homepage:        %s" (:homepage info))))
        (when-not (str/blank? (get-in info [:scm :url]))
          (println (format "scm:             %s" (get-in info [:scm :url]))))
        (when (seq (:licenses info))
          (println (format "licenses:        %s" (str/join ", " (keep :name (:licenses info))))))
        (println (format "cljdoc:          %s" (cljdoc-url group artifact)))
        (when (seq (:dependencies info))
          (println "dependencies:")
          (doseq [{:keys [group_name jar_name version scope]} (:dependencies info)]
            (println (str "  - " group_name "/" jar_name " " version
                          (when (and scope (not= "compile" scope))
                            (str " [" scope "]"))))))))))

;; --- Maven Central Search ---

(defn- run-maven [raw-args]
  (let [{:keys [args opts]} (cli/parse-args raw-args {:coerce {:limit :long}})
        raw (str/join " " args)
        limit (max 1 (min 20 (long (or (:limit opts) 8))))]
    (when (str/blank? raw)
      (throw (ex-info "Usage: search_clojars.bb maven <group/artifact | query> [--limit N]"
                      {:babashka/exit 2})))
    (let [q (if-let [[g a] (parse-coord raw)]
              (str "g:" g " AND a:" a)
              raw)
          {:keys [ok data status]} (fetch-json "https://search.maven.org/solrsearch/select"
                                               {:query-params {:q q :rows (str limit) :wt "json"}})
          docs (get-in data [:response :docs])]
      (when-not ok
        (throw (ex-info (str "Maven Central search request failed (HTTP " status ")") {:babashka/exit 1})))
      (println (format "Maven Central results for %s (%d shown):" (pr-str raw) (count docs)))
      (println)
      (doseq [{:keys [g a latestVersion versionCount]} docs]
        (println (format "%-42s {:mvn/version %s}  (%d versions)"
                         (str g "/" a) (pr-str latestVersion) (or versionCount 0)))
        (println (str "  cljdoc: " (cljdoc-url g a)))))))

;; --- CLI Dispatch ---

(defn- print-help [_]
  (println "Usage: bb search_clojars.bb <command> [args] [options]")
  (println)
  (println "Commands:")
  (println "  search <query> [--limit 10] [--sort downloads|relevance]  Search Clojars")
  (println "  info <group/artifact>                                     Show Clojars artifact metadata & deps")
  (println "  maven <group/artifact | query> [--limit 8]                Search Maven Central (e.g. org.clojure/*)"))

(let [[cmd & more] *command-line-args*]
  (case cmd
    "search" (run-search more)
    "info"   (run-info more)
    "maven"  (run-maven more)
    (print-help nil)))
