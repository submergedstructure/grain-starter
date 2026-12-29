#!/usr/bin/env bb

(ns lint-no-debug-prints
  "Ban executable debug print calls in application src/ across .clj, .cljc, and .cljs.
   Exempts development/, test directories, build scripts, strings, keywords, and quoted data.
   Usage: bb scripts/lint_no_debug_prints.bb [directory-or-file ...]"
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [rewrite-clj.parser :as parser]
            [rewrite-clj.zip :as z]))

(load-file (str (fs/path (fs/parent *file*) "lint_syntax.bb")))

(def default-roots ["bases" "components" "projects"])

(def app-src-pattern
  #"^(?:bases|components|projects)/[^/]+/src/.+\.(?:clj|cljc|cljs)$")

(def banned-core-symbols #{'println 'prn 'tap>})

(def base-banned-references
  #{'println
    'prn
    'tap>
    'clojure.core/println
    'clojure.core/prn
    'clojure.core/tap>
    'cljs.core/println
    'cljs.core/prn
    'cljs.core/tap>
    'js/console.log})

(def trigger-substrings ["println" "prn" "tap>" "console.log"])

(defn- unquoted [form]
  (if (and (seq? form) (contains? #{'quote 'clojure.core/quote} (first form)))
    (second form)
    form))

(defn- options-map [options]
  (when (even? (count options))
    (apply hash-map options)))

(defn- core-references [[provider & options]]
  (when (contains? #{'clojure.core 'cljs.core} provider)
    (let [{:keys [as as-alias rename]} (options-map options)
          alias-name (or as as-alias)
          rename-map (unquoted rename)]
      (concat
       (when alias-name
         (map #(symbol (str alias-name) (name %)) banned-core-symbols))
       (when (map? rename-map)
         (keep #(get rename-map %) banned-core-symbols))))))

(defn- libspec-references [form prefix]
  (cond
    (and (sequential? form) (symbol? (first form)))
    (let [[provider & options] form
          provider (if prefix (symbol (str prefix "." provider)) provider)]
      (if (sequential? (first options))
        (mapcat #(libspec-references % provider) options)
        (core-references (cons provider options))))
    :else []))

(defn- references [tree]
  (into base-banned-references
        (mapcat
         (fn [loc]
           (cond
             (and (= :vector (z/tag loc))
                  (some #(and (= :list (z/tag %))
                              (contains? #{:require :require-macros :use
                                           'require 'clojure.core/require 'cljs.core/require
                                           'use 'clojure.core/use}
                                         (lint-syntax/value (z/down %))))
                        (take-while some? (iterate z/up (z/up loc)))))
             (libspec-references (lint-syntax/value loc) nil)

             (= :list (z/tag loc))
             (let [[head & options] (lint-syntax/value loc)]
               (cond
                 (and (lint-syntax/in-ns? loc) (contains? #{:require :require-macros :use} head))
                 (mapcat #(libspec-references % nil) options)

                 (and (lint-syntax/in-ns? loc) (= :refer-clojure head))
                 (let [rename-map (:rename (options-map options))]
                   (when (map? rename-map)
                     (keep #(get rename-map %) banned-core-symbols)))

                 (contains? #{'require 'clojure.core/require 'cljs.core/require
                              'use 'clojure.core/use} head)
                 (mapcat #(libspec-references (unquoted %) nil) options)

                 (contains? #{'refer 'clojure.core/refer 'cljs.core/refer} head)
                 (core-references (cons (unquoted (first options)) (rest options)))

                 (and (contains? #{'alias 'clojure.core/alias 'cljs.core/alias} head)
                      (contains? #{'clojure.core 'cljs.core} (unquoted (second options))))
                 (map #(symbol (str (unquoted (first options))) (name %))
                      banned-core-symbols)))))
         (remove lint-syntax/data? (lint-syntax/import-locations tree)))))

(defn lint-source
  "Return findings for executable debug-print references in source text."
  [file source]
  (try
    (binding [*read-eval* false]
      (if (some #(str/includes? source %) trigger-substrings)
        (let [tree (parser/parse-string-all source)
              banned (references tree)]
          (vec
           (for [loc (lint-syntax/nodes (z/of-node* tree))
                 :when (= :token (z/tag loc))
                 :let [sym (lint-syntax/value loc)]
                 :when (and (contains? banned sym)
                            (not (lint-syntax/data? loc))
                            (not (lint-syntax/in-ns? loc)))]
             (assoc (select-keys (meta (z/node loc)) [:row :col])
                    :file file
                    :message (format "Debug print %s is banned in application src/; use the REPL (clj-nrepl) or java.util.logging instead"
                                     sym)))))
        []))
    (catch Exception error
      [{:file file :row 1 :col 1 :message (str "Cannot lint source: " (ex-message error))}])))

(defn- relative-path [file]
  (-> (fs/relativize (fs/cwd) (fs/normalize (fs/absolutize file)))
      str
      (str/replace "\\" "/")
      (str/replace #"^\./" "")))

(defn source-files
  "Return sorted workspace-relative application src/ files under roots."
  [roots]
  (->> roots
       (mapcat (fn [root]
                 (when-not (fs/exists? root)
                   (throw (ex-info "Lint input does not exist" {:path root})))
                 (if (fs/directory? root)
                   (fs/glob root "**.{clj,cljc,cljs}")
                   [(fs/path root)])))
       (map relative-path)
       (remove #(re-find #"(?:^|/)(?:target|node_modules|\.git)/" %))
       (filter #(re-matches app-src-pattern %))
       distinct
       sort))

(defn -main [& args]
  (try
    (let [files (source-files (if (seq args) args (filter fs/exists? default-roots)))
          findings (mapcat #(lint-source % (slurp %)) files)]
      (doseq [{:keys [file row col message]} findings]
        (println (format "%s:%s:%s: error: %s" file row col message)))
      (if (seq findings)
        (do (println (format "FAIL: %d debug print reference(s)." (count findings))) 1)
        (do (println (format "OK: no debug prints in application src/ (%d source files checked)."
                             (count files))) 0)))
    (catch Exception error
      (println "FAIL:" (ex-message error) (ex-data error)) 1)))

(when (= *file* (System/getProperty "babashka.file"))
  (System/exit (apply -main *command-line-args*)))
