#!/usr/bin/env bb
(ns lint-no-any-schemas
  "Check application schema declarations against the Malli 0.17.0 registry policy."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [edamame.core :as reader]))

(load-file (str (fs/path (fs/parent *file*) "lint_logic_files.bb")))
(require '[lint-logic-files :as source])

(def catch-alls #{:any :some})
(def generic-predicates
  '#{any? some? associative? coll? empty? indexed? list? map? seq? seqable? sequential? set? vector?})
(def required-children {:map-of 2 :vector 1 :set 1 :sequential 1 :seqable 1 :every 1})

(defn unquote-form [form]
  (if (and (seq? form) (#{'quote 'var} (first form))) (second form) form))

(defn generic-predicate? [form]
  (let [sym (unquote-form form)]
    (and (symbol? sym) (contains? #{nil "clojure.core" "cljs.core"} (namespace sym))
         (contains? generic-predicates (symbol (name sym))))))

(defn read-source [file platform]
  (let [forms (reader/parse-string-all (slurp file)
                {:all true :auto-resolve-ns true :read-cond :allow :features #{platform}
                 :readers (fn [tag] (fn [val] (tagged-literal tag val)))})]
    {:file file :forms forms :info (source/ns-info forms)}))

(defn definitions [sources]
  (into {}
        (for [{:keys [forms info] :as source} sources
              form forms
              :when (and (seq? form) (#{'def 'defonce} (first form)) (symbol? (second form)))]
          [(symbol (str (:namespace info)) (name (second form)))
           (assoc (select-keys source [:file :info]) :form (last form))])))

(defn definition [ctx sym]
  (some #(when-let [entry (get (:defs ctx) %)]
           (when-not (contains? (:seen ctx) %)
             (merge ctx entry {:seen (conj (:seen ctx) %)})))
        (source/resolve-symbols (:info ctx) sym)))

(defn entry-schema [entry]
  (if (vector? entry)
    (let [[k & more] entry]
      (if (or (empty? more) (and (= 1 (count more)) (map? (first more)))) k (last more)))
    entry))

(def entry-types #{:map :multi :orn :catn :altn})
(def literal-types #{:enum := :not= :> :>= :< :<= :re :ref})

(defn resolve-form [ctx form]
  (loop [ctx ctx form (unquote-form form)]
    (cond
      (and (seq? form)
           (contains? (source/resolve-symbols (:info ctx) (first form)) 'malli.core/schema))
      (recur ctx (unquote-form (second form)))

      (symbol? form)
      (if-let [target (definition ctx form)]
        (recur target (unquote-form (:form target)))
        [ctx form])

      :else [ctx form])))

(defn schema-hits [ctx form]
  (let [[ctx schema] (resolve-form ctx form)
        [t & tail] (if (vector? schema) schema [schema])
        props (when (map? (first tail)) (first tail))
        xs (if (or props (nil? (first tail))) (rest tail) tail)
        missing? (or (and (= t :map) (empty? xs) (not (true? (:closed props))))
                     (< (count xs) (get required-children t 0)))
        predicate (if (= t :fn) (second (resolve-form ctx (first xs))) t)
        hit (cond (generic-predicate? predicate) (unquote-form predicate)
                  (or (catch-alls t) missing?) t)
        children (cond
                   (or (literal-types t) (= t :fn)) []
                   (entry-types t) (map entry-schema xs)
                   (= t :select-keys) (take 1 xs)
                   :else xs)]
    (concat
     (when hit [[(:file ctx) (:label ctx) hit]])
     (mapcat #(schema-hits ctx %) (concat (vals (:registry props)) children)))))

(defn options-hits [ctx form]
  (let [[ctx options] (resolve-form ctx form)]
    (for [k [:schema :state-schema :result-schema]
          :when (and (map? options) (contains? options k))
          hit (schema-hits ctx (get options k))]
      hit)))

(defn declaration-hits [ctx form]
  (when (and (seq? form) (symbol? (first form)))
    (let [[op owner arg] form
          ctx (assoc ctx :label owner)]
      (case (name op)
        "defschemas"
        (let [[ctx registry] (resolve-form ctx arg)]
          (when (map? registry)
            (mapcat (fn [[k schema]] (schema-hits (assoc ctx :label k) schema)) registry)))
        ("defevent" "defreadmodel") (options-hits ctx (nth form 3 nil))
        "defeventmodel"
        (let [[ctx model] (resolve-form ctx arg)]
          (for [group [:commands :events :queries :read-models :todo-processors :periodic-tasks :screens]
                [id block] (get model group)
                hit (options-hits (assoc ctx :label id) block)]
            hit))
        []))))

(defn inspect [files platform]
  (let [sources (mapv #(read-source % platform) files)
        defs (definitions sources)]
    (for [{:keys [info forms] :as source} sources
          form forms
          node (source/code-forms info form)
          hit (declaration-hits (assoc source :defs defs) node)]
      hit)))

(defn source-files [roots]
  (->> roots
       (mapcat #(if (fs/directory? %) (fs/glob % "**.{clj,cljs,cljc}") [%]))
       (remove #(re-find #"(?:^|/)(?:target|node_modules|\.git)/" (str %)))
       (map str) distinct sort))

(let [files (source-files (or (seq *command-line-args*)
                              (filter fs/exists? ["components" "bases" "projects" "development"])))
      hits (distinct (concat (inspect (remove #(str/ends-with? % ".cljs") files) :clj)
                             (when (some #(re-find #"\.clj[cs]$" %) files)
                               (inspect (remove #(str/ends-with? % ".clj") files) :cljs))))]
  (doseq [[file owner schema] hits]
    (println (str file ": " owner " uses generic Malli schema " (pr-str schema))))
  (if (seq hits) (System/exit 1) (println "OK: concrete Malli schema shapes.")))
