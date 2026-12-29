#!/usr/bin/env bb

(ns lint-event-modeling
  "Enforce Event Modeling static architecture rules across Grain service components
   with a strict shrinking ratchet allowlist for pre-existing tracked violations.

   Usage:
     bb scripts/lint_event_modeling.bb [--allowlist-file <edn-path>] [--dump-allowlist] [path ...]"
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.string :as str]
            [rewrite-clj.node :as n]
            [rewrite-clj.parser :as parser]
            [rewrite-clj.zip :as z]))

;; --- Configuration And Allowlist ---

(def default-roots ["components"])

(def skill-reference ".agents/skills/event-modeling-patterns/SKILL.md")

(def default-allowlist
  [])

;; --- Path And File Classification ---

(defn relative-path
  "Normalize a filesystem path to a forward-slash path relative to the current directory."
  [file]
  (str/replace (str (fs/relativize (fs/cwd) (fs/normalize (fs/absolutize file)))) "\\" "/"))

(defn service-source-file?
  "Return true when path is a production Clojure source file inside a *-service component."
  [path]
  (boolean (re-find #"^components/[^/]+-service(?:-v[0-9]+)?/src/.*\.(?:clj|cljc|cljs)$" path)))

(defn service-dir-prefix
  "Return the components/<service>/ prefix for a service path, or nil."
  [path]
  (when-let [[_ prefix] (re-find #"^(components/[^/]+-service(?:-v[0-9]+)?/)" path)]
    prefix))

(defn queries-file?
  "Return true when path is a service core/queries file."
  [path]
  (boolean (re-find #"/core/queries\.(?:clj|cljc|cljs)$" path)))

(defn commands-file?
  "Return true when path is a service core/commands file."
  [path]
  (boolean (re-find #"/core/commands\.(?:clj|cljc|cljs)$" path)))

(defn processors-file?
  "Return true when path is a service core/processors file."
  [path]
  (boolean (re-find #"/core/processors\.(?:clj|cljc|cljs)$" path)))

(defn event-model-file?
  "Return true when path is a service core/event_model file."
  [path]
  (boolean (re-find #"/core/event_model\.(?:clj|cljc|cljs)$" path)))

(defn periodic-tasks-file?
  "Return true when path is a service core/periodic_tasks file."
  [path]
  (boolean (re-find #"/core/periodic_tasks\.(?:clj|cljc|cljs)$" path)))

(defn sibling-core-file
  "Return normalized relative path of an existing sibling file in the same core/ directory, or nil."
  [path base-name]
  (when-let [parent (fs/parent path)]
    (some (fn [ext]
            (let [candidate (fs/path parent (str base-name "." ext))]
              (when (fs/exists? candidate)
                (relative-path candidate))))
          ["clj" "cljc" "cljs"])))

;; --- Zipper And Syntax Helpers ---

(defn- siblings
  "Return loc and all non-whitespace right siblings."
  [loc]
  (take-while some? (iterate z/right loc)))

(defn- children
  "Return all non-whitespace child locs of loc."
  [loc]
  (siblings (z/down loc)))

(defn- subtree-locs
  "Return loc and every non-whitespace descendant within its subtree."
  [loc]
  (when loc
    (tree-seq (comp some? z/down) children loc)))

(defn- top-level-forms
  "Return all top-level form locs from a parsed zipper root."
  [root]
  (if (or (nil? root) (= :forms (z/tag root)))
    []
    (vec (siblings root))))

(defn- all-nodes
  "Return every non-whitespace node across all top-level forms."
  [root]
  (mapcat subtree-locs (top-level-forms root)))

(defn- value
  "Safely convert a zipper loc to a Clojure value without evaluating code."
  [loc]
  (when loc
    (try
      (z/sexpr loc)
      (catch Exception _ nil))))

(defn- loc-pos
  "Return [row col] from parser node metadata for a zipper loc, defaulting to [1 1]."
  [loc]
  (let [{:keys [row col]} (some-> loc z/node meta)]
    [(or row 1) (or col 1)]))

(defn- map-entries
  "Return key-value loc pairs for a map zipper loc."
  [loc]
  (when (and loc (= :map (z/tag loc)))
    (partition 2 (children loc))))

(defn- data?
  "Return true when loc is inside a quoted, syntax-quoted, uneval, or comment form."
  [loc]
  (loop [ancestor loc unquotes 0]
    (when ancestor
      (let [tag (z/tag ancestor)]
        (cond
          (or (contains? #{:quote :uneval} tag)
              (and (= :list tag)
                   (contains? #{'quote 'clojure.core/quote 'comment 'clojure.core/comment}
                              (value (z/down ancestor)))))
          true

          (contains? #{:unquote :unquote-splicing} tag)
          (recur (z/up ancestor) (inc unquotes))

          (= :syntax-quote tag)
          (if (pos? unquotes) (recur (z/up ancestor) (dec unquotes)) true)

          :else
          (recur (z/up ancestor) unquotes))))))

(defn- in-ns?
  "Return true when loc is inside an ns declaration."
  [loc]
  (some #(and (= :list (z/tag %)) (= 'ns (value (z/down %))))
        (take-while some? (iterate z/up loc))))

(defn- parse-file
  "Parse Clojure source into a rewrite-clj zipper preserving metadata positions without evaluation."
  [source]
  (binding [*read-eval* false]
    (let [tree (parser/parse-string-all source)
          root (z/of-node tree)]
      (when (and (str/includes? source "#=")
                 (some #(= :eval (n/tag %)) (tree-seq n/inner? n/children tree))
                 (some #(and (= :eval (z/tag %)) (not (data? %))) (all-nodes root)))
        (throw (ex-info "Reader evaluation is not supported" {})))
      root)))

(defn- safe-parse-file
  "Parse Clojure source on disk, returning nil if unreadable or syntactically invalid."
  [path]
  (try
    (parse-file (slurp path))
    (catch Exception _ nil)))

(defn- libspecs
  "Expand nested require prefix lists into flat [namespace & options] vectors."
  [form prefix]
  (cond
    (symbol? form) [[(symbol (str prefix form))]]
    (and (sequential? form) (symbol? (first form)))
    (if (and (next form) (every? sequential? (rest form)))
      (mapcat #(libspecs % (str prefix (first form) ".")) (rest form))
      [(into [(symbol (str prefix (first form)))] (rest form))])
    :else []))

(defn- safe-options-map
  "Convert a require libspec option tail into a map, ignoring malformed tails."
  [options]
  (if (even? (count options))
    (try
      (apply hash-map options)
      (catch Exception _ {}))
    {}))

(defn namespace-info
  "Extract namespace aliases, refers, and local definitions from a parsed file."
  [root]
  (let [top-lists (filter #(= :list (z/tag %)) (top-level-forms root))
        namespaces (filter #(and (= 'ns (value (z/down %))) (not (data? %))) top-lists)
        ns-nodes (mapcat subtree-locs namespaces)
        specs (mapcat #(libspecs (value %) "")
                      (filter #(and (not (data? %))
                                    (or (= :vector (z/tag %))
                                        (and (= :list (z/tag %))
                                             (symbol? (first (value %)))
                                             (not= 'ns (first (value %))))))
                              ns-nodes))
        own (set (keep #(when (and (contains? #{'defn 'defn- 'def 'defonce 'defmulti}
                                              (value (z/down %)))
                                   (not (data? %)))
                          (let [sym (value (z/right (z/down %)))]
                            (when (symbol? sym) sym)))
                       top-lists))]
    (reduce (fn [info [provider & options]]
              (let [{:keys [as as-alias refer rename]} (safe-options-map options)]
                (-> info
                    (update :aliases #(cond-> %
                                        (or as as-alias)
                                        (update (or as as-alias) (fnil conj #{}) provider)))
                    (update :refers #(merge-with
                                      into
                                      %
                                      (into {}
                                            (for [s (if (sequential? refer) refer [])
                                                  :when (symbol? s)]
                                              [(get rename s s) #{(symbol (str provider) (str s))}])))))))
            {:aliases {} :refers {} :own own}
            specs)))

(defn- binding-names
  "Extract bound local symbol names from a Clojure destructuring pattern."
  [form]
  (cond
    (symbol? form) (if (= '& form) #{} #{(symbol (name form))})
    (vector? form) (into #{} (mapcat binding-names) form)
    (map? form) (into #{}
                      (mapcat (fn [[k v]]
                                (cond
                                  (and (keyword? k)
                                       (contains? #{"keys" "syms" "strs"} (name k))
                                       (sequential? v))
                                  (keep #(when (or (symbol? %) (keyword? %))
                                           (symbol (name %)))
                                        v)

                                  (= :as k) (binding-names v)
                                  (keyword? k) []
                                  :else (binding-names k))))
                      form)
    :else #{}))

(defn- before?
  "Return true when zipper position of a precedes b."
  [a b]
  (neg? (compare (loc-pos a) (loc-pos b))))

(defn- vector-bindings
  "Collect names bound before loc inside a let-style binding vector."
  [bindings loc]
  (loop [pairs (partition-all 2 (children bindings)) out #{}]
    (if-let [[binding init] (first pairs)]
      (if (some #(= (loc-pos binding) (loc-pos %)) (take-while some? (iterate z/up loc)))
        (into out (binding-names (value binding)))
        (if (before? binding loc)
          (cond
            (= :let (value binding))
            (recur (rest pairs) (into out (vector-bindings init loc)))

            (keyword? (value binding))
            (recur (rest pairs) out)

            (and init
                 (or (not (before? init loc))
                     (some #(= (loc-pos init) (loc-pos %))
                           (take-while some? (iterate z/up loc)))))
            out

            :else
            (recur (rest pairs) (into out (binding-names (value binding)))))
          out))
      out)))

(defn- shadowed?
  "Return true when unqualified sym at loc is shadowed by an enclosing local binding."
  [loc sym]
  (when (and (symbol? sym) (nil? (namespace sym)))
    (some
     (fn [ancestor]
       (when (= :list (z/tag ancestor))
         (let [parts (vec (children ancestor))
               head (value (first parts))
               op (when (symbol? head) (name head))
               binding (second parts)
               argvec (first (filter #(= :vector (z/tag %)) parts))
               parent-head (value (some-> ancestor z/up z/down))
               letfn-method? (and (= :vector (some-> ancestor z/up z/tag))
                                  (contains? #{'letfn 'clojure.core/letfn}
                                             (value (some-> ancestor z/up z/up z/down))))]
           (cond
             (contains? #{"if-let" "if-some"} op)
             (and (not (some #(= (some-> (nth parts 3 nil) loc-pos) (loc-pos %))
                             (take-while some? (iterate z/up loc))))
                  (contains? (vector-bindings binding loc) sym))

             (contains? #{"let" "let*" "loop" "loop*" "binding" "with-open"
                          "with-local-vars" "for" "doseq" "dotimes"
                          "when-let" "when-some" "when-first"}
                        op)
             (contains? (vector-bindings binding loc) sym)

             (= "as->" op)
             (and (= sym (value (nth parts 2 nil)))
                  (not (before? loc (nth parts 2))))

             (= "letfn" op)
             (contains? (set (keep #(value (z/down %)) (children binding))) sym)

             (or letfn-method?
                 (contains? #{"fn" "fn*" "defn" "defn-" "defmacro" "defmethod"} op)
                 (and (= :vector (some-> parts first z/tag))
                      (or (contains? #{'fn 'fn* 'defn 'defn- 'defmacro} parent-head)
                          (= :vector (some-> ancestor z/up z/tag)))))
             (or (contains? (binding-names (value argvec)) sym)
                 (and (contains? #{"fn" "fn*"} op) (= sym (value binding))))

             (= "catch" op)
             (= sym (value (nth parts 2 nil)))

             :else false))))
     (take-while some? (iterate z/up loc)))))

(defn resolved-symbols
  "Resolve a symbol using namespace aliases and refers, respecting local definitions."
  [info sym]
  (when (symbol? sym)
    (if-let [qualifier (namespace sym)]
      (set (map #(symbol (str %) (name sym))
                (get (:aliases info) (symbol qualifier) #{qualifier})))
      (when-not (contains? (:own info) sym)
        (get (:refers info) sym)))))

;; --- Grain Declaration Parsing ---

(defn- declaration-kind
  "Return the canonical Grain macro name string if loc is a declaration list, else nil."
  [info loc kind-names]
  (when (and (= :list (z/tag loc)) (not (data? loc)))
    (let [head (value (z/down loc))]
      (when (symbol? head)
        (let [resolved (resolved-symbols info head)
              direct-name (name head)]
          (or (some #(when (contains? kind-names (name %)) (name %)) resolved)
              (when (contains? kind-names direct-name) direct-name)))))))

(defn- parse-grain-decl
  "Extract target keyword, options map loc, and body locs from a Grain handler macro form."
  [loc]
  (let [parts (vec (children loc))
        second-val (value (nth parts 1 nil))
        third-val (value (nth parts 2 nil))
        [target tail] (cond
                        (and (keyword? second-val) (namespace second-val))
                        [second-val (subvec parts 2)]

                        (and (keyword? second-val) (symbol? third-val))
                        [(keyword (name second-val) (name third-val)) (subvec parts 3)]

                        :else
                        [nil (subvec parts (min 2 (count parts)))])
        [options-loc tail] (if (= :map (some-> (first tail) z/tag))
                             [(first tail) (subvec tail 1)]
                             [nil tail])
        tail (if (string? (value (first tail)))
               (subvec tail 1)
               tail)
        body-locs (if (= :vector (some-> (first tail) z/tag))
                    (subvec tail 1)
                    tail)]
    {:loc loc
     :target target
     :options-loc options-loc
     :body-locs body-locs}))

(defn- parse-defn-forms
  "Return a map from local function symbol to {:loc :body-locs} for all top-level defn/defn- forms."
  [root]
  (into {}
        (keep (fn [loc]
                (when (and (= :list (z/tag loc))
                           (not (data? loc))
                           (contains? #{'defn 'defn-} (value (z/down loc))))
                  (let [parts (vec (children loc))
                        fn-name (value (nth parts 1 nil))
                        tail (subvec parts (min 2 (count parts)))
                        tail (if (string? (value (first tail))) (subvec tail 1) tail)
                        tail (if (= :map (some-> (first tail) z/tag)) (subvec tail 1) tail)
                        body-locs (if (= :vector (some-> (first tail) z/tag))
                                    (subvec tail 1)
                                    tail)]
                    (when (symbol? fn-name)
                      [fn-name {:loc loc :body-locs body-locs}])))))
        (top-level-forms root)))

(defn- call-locs
  "Return all non-data list call locs within body-locs whose head is a symbol."
  [body-locs]
  (for [body-loc body-locs
        loc (subtree-locs body-loc)
        :when (and (= :list (z/tag loc))
                   (not (data? loc))
                   (symbol? (value (z/down loc))))]
    loc))

(defn- call-head-sym
  "Return the head symbol of a call list loc."
  [call-loc]
  (value (z/down call-loc)))

;; --- Predicate Classifiers ---

(defn- process-command-sym?
  "Return true when resolved symbol is Grain command-processor process-command."
  [rsym]
  (and (symbol? rsym)
       (= "process-command" (name rsym))
       (boolean (re-find #"^ai\.obney\.grain\.command-processor(?:-[^.]+)?(?:\.|$)"
                         (str (namespace rsym))))))

(defn- core-commands-sym?
  "Return true when resolved symbol belongs to any *.core.commands namespace."
  [rsym]
  (and (symbol? rsym)
       (boolean (re-find #"\.core\.commands$" (str (namespace rsym))))))

(defn- service-interface-bang-sym?
  "Return true when resolved symbol is a !-suffixed helper on a *-service.interface namespace."
  [rsym]
  (and (symbol? rsym)
       (str/ends-with? (name rsym) "!")
       (boolean (re-find #"^app\.[^.]+-service(?:-v[0-9]+)?\.interface$"
                         (str (namespace rsym))))))

(defn- read-models-sym?
  "Return true when resolved symbol belongs to a *.core.read-models namespace."
  [rsym]
  (and (symbol? rsym)
       (boolean (re-find #"\.core\.read-models$" (str (namespace rsym))))))

(defn- raw-event-store-append-sym?
  "Return true when resolved symbol is Grain event-store append."
  [rsym]
  (and (symbol? rsym)
       (= "append" (name rsym))
       (boolean (re-find #"^ai\.obney\.grain\.event-store(?:-[^.]+)?(?:\.|$)"
                         (str (namespace rsym))))))

(def ^:private http-client-namespaces
  #{"clj-http.client"
    "clj-http.lite.client"
    "hato.client"
    "org.httpkit.client"
    "babashka.http-client"})

(def ^:private http-client-ops
  #{"get" "post" "put" "delete" "patch" "head" "options" "request"})

(defn- http-client-sym?
  "Return true when resolved symbol is a direct HTTP client request function."
  [rsym]
  (and (symbol? rsym)
       (contains? http-client-namespaces (namespace rsym))
       (contains? http-client-ops (name rsym))))

(defn- internal-command-sym?
  "Return true when resolved symbol is an internal Grain command dispatch helper."
  [rsym]
  (or (process-command-sym? rsym)
      (core-commands-sym? rsym)
      (service-interface-bang-sym? rsym)))

(defn- direct-command-call?
  "Return the matching command symbol if call-loc directly invokes a Grain command."
  [info call-loc]
  (let [head (call-head-sym call-loc)]
    (when (and (symbol? head)
               (not (shadowed? (z/down call-loc) head)))
      (some (fn [rsym]
              (when (internal-command-sym? rsym)
                rsym))
            (resolved-symbols info head)))))

(defn- direct-external-io-call?
  "Return the offending symbol if call-loc directly invokes an external I/O side effect."
  [info call-loc]
  (let [head (call-head-sym call-loc)]
    (when (and (symbol? head)
               (not (shadowed? (z/down call-loc) head)))
      (let [rsyms (resolved-symbols info head)]
        (cond
          (some internal-command-sym? rsyms)
          nil

          (some read-models-sym? rsyms)
          nil

          (some http-client-sym? rsyms)
          (some #(when (http-client-sym? %) %) rsyms)

          (str/ends-with? (name head) "!")
          (or (first rsyms) head)

          :else nil)))))

(defn- local-command-dispatch-fns
  "Compute the set of same-file defn/defn- symbols that directly or transitively dispatch commands."
  [info defns]
  (let [direct (set (keep (fn [[fn-sym {:keys [body-locs]}]]
                            (when (some #(direct-command-call? info %) (call-locs body-locs))
                              fn-sym))
                          defns))]
    (loop [dispatchers direct]
      (let [expanded
            (reduce
             (fn [acc [fn-sym {:keys [body-locs]}]]
               (if (contains? acc fn-sym)
                 acc
                 (let [calls-dispatcher?
                       (some (fn [call-loc]
                               (let [head (call-head-sym call-loc)]
                                 (and (symbol? head)
                                      (nil? (namespace head))
                                      (not (shadowed? (z/down call-loc) head))
                                      (contains? acc head))))
                             (call-locs body-locs))]
                   (if calls-dispatcher? (conj acc fn-sym) acc))))
             dispatchers
             defns)]
        (if (= expanded dispatchers)
          dispatchers
          (recur expanded))))))

(defn- make-finding
  "Construct a structured lint finding map with skill guidance."
  [rule file loc target detail]
  (let [[row col] (loc-pos loc)]
    {:rule rule
     :file file
     :row row
     :col col
     :target target
     :message (str "[" rule "] " detail " See " skill-reference)}))

;; --- Rule 1 View Command In Query ---

(defn- lint-queries-file
  "Check defquery bodies in core/queries.clj for command invocations."
  [path root info defns]
  (let [local-dispatchers (local-command-dispatch-fns info defns)
        queries (filter #(declaration-kind info % #{"defquery"}) (top-level-forms root))]
    (vec
     (for [q-loc queries
           :let [{:keys [target body-locs]} (parse-grain-decl q-loc)]
           call-loc (call-locs body-locs)
           :let [direct (direct-command-call? info call-loc)
                 head (call-head-sym call-loc)
                 local-hit (when (and (nil? direct)
                                      (symbol? head)
                                      (nil? (namespace head))
                                      (not (shadowed? (z/down call-loc) head))
                                      (contains? local-dispatchers head))
                             head)
                 hit (or direct local-hit)]
           :when hit]
       (make-finding
        :view/command-in-query
        path
        call-loc
        target
        (str "Query " target " invokes command/write helper " hit
             "; defquery handlers must be strictly read-only."))))))

;; --- Rule 2 Command In Command ---

(defn- lint-commands-file
  "Check defcommand bodies in core/commands.clj for nested command invocations."
  [path root info defns]
  (let [local-dispatchers (local-command-dispatch-fns info defns)
        commands (filter #(declaration-kind info % #{"defcommand"}) (top-level-forms root))]
    (vec
     (for [c-loc commands
           :let [{:keys [target body-locs]} (parse-grain-decl c-loc)]
           call-loc (call-locs body-locs)
           :let [direct (direct-command-call? info call-loc)
                 head (call-head-sym call-loc)
                 local-hit (when (and (nil? direct)
                                      (symbol? head)
                                      (nil? (namespace head))
                                      (not (shadowed? (z/down call-loc) head))
                                      (contains? local-dispatchers head))
                             head)
                 hit (or direct local-hit)]
           :when hit]
       (make-finding
        :command/command-in-command
        path
        call-loc
        target
        (str "Command " target " invokes nested command helper " hit
             "; decouple cross-command transitions via events and an Automation."))))))

;; --- Rule 3 Raw Event Store Append ---

(defn- enclosing-target
  "Determine the enclosing declaration target for a node (keyword, defn symbol, or :top-level)."
  [info loc]
  (or (some (fn [ancestor]
              (when (= :list (z/tag ancestor))
                (let [head (value (z/down ancestor))]
                  (cond
                    (declaration-kind info ancestor #{"defcommand" "defquery" "defprocessor" "defperiodic"})
                    (:target (parse-grain-decl ancestor))

                    (contains? #{'defn 'defn- 'def 'defonce 'defmethod} head)
                    (let [sym (value (z/right (z/down ancestor)))]
                      (when (symbol? sym) sym))))))
            (take-while some? (iterate z/up loc)))
      :top-level))

(defn- lint-raw-event-store-append
  "Reject direct Grain event-store append calls anywhere in service component sources."
  [path source root info]
  (if-not (and (str/includes? source "event-store")
               (str/includes? source "append"))
    []
    (vec
     (for [loc (all-nodes root)
           :when (and (= :token (z/tag loc))
                      (not (data? loc))
                      (not (in-ns? loc)))
           :let [sym (value loc)]
           :when (and (symbol? sym) (not (shadowed? loc sym)))
           :let [hit (some #(when (raw-event-store-append-sym? %) %)
                           (resolved-symbols info sym))]
           :when hit
           :let [target (enclosing-target info loc)]]
       (make-finding
        :command/raw-event-store-append
        path
        loc
        target
        (str "Direct event-store append (" hit ") in " target
             " bypasses Grain command validation and CAS."))))))

;; --- Rules 4 And 5 Processors ---

(defn- map-has-key?
  "Return true when a map zipper loc contains a literal entry with keyword key k."
  [map-loc k]
  (boolean (some (fn [[k-loc _]] (= k (value k-loc))) (map-entries map-loc))))

(defn- map-entry-value
  "Return the value zipper loc for literal keyword key k in a map zipper loc, or nil."
  [map-loc k]
  (some (fn [[k-loc v-loc]] (when (= k (value k-loc)) v-loc)) (map-entries map-loc)))

(defn- literal-keyword-set
  "Extract literal keyword elements from a set zipper loc, or #{} otherwise."
  [loc]
  (if (and loc (= :set (z/tag loc)))
    (into #{} (filter keyword?) (map value (children loc)))
    #{}))

(defn- map-keyword-keys
  "Extract literal keyword keys from a map zipper loc, or #{} otherwise."
  [loc]
  (if (and loc (= :map (z/tag loc)))
    (into #{}
          (keep (fn [[k-loc _]]
                  (let [k (value k-loc)]
                    (when (keyword? k) k))))
          (map-entries loc))
    #{}))

(defn- extract-event-model-data
  "Extract periodic task triggers, read models, queries, and todo-processor declarations from one event_model.clj file."
  [path root info]
  (let [models (filter #(declaration-kind info % #{"defeventmodel"}) (top-level-forms root))]
    (reduce
     (fn [acc m-loc]
       (let [model-map (first (filter #(= :map (z/tag %)) (children m-loc)))
             read-models-map (when model-map (map-entry-value model-map :read-models))
             queries-map (when model-map (map-entry-value model-map :queries))
             periodic-map (when model-map (map-entry-value model-map :periodic-tasks))
             procs-map (when model-map (map-entry-value model-map :todo-processors))
             triggers
             (for [[task-k-loc task-v-loc] (map-entries periodic-map)
                   :let [task-kw (value task-k-loc)
                         produces-loc (map-entry-value task-v-loc :produces)]
                   :when (and (keyword? task-kw) produces-loc (= :set (z/tag produces-loc)))
                   ev-loc (children produces-loc)
                   :let [ev-kw (value ev-loc)]
                   :when (keyword? ev-kw)]
               {:event ev-kw
                :task task-kw
                :file path
                :loc ev-loc})
             procs
             (for [[proc-k-loc proc-v-loc] (map-entries procs-map)
                   :let [proc-kw (value proc-k-loc)]
                   :when (and (keyword? proc-kw) (= :map (z/tag proc-v-loc)))
                   :let [reads-loc (map-entry-value proc-v-loc :reads)
                         reads-val (when reads-loc (value reads-loc))
                         reads-empty? (or (nil? reads-loc)
                                          (nil? reads-val)
                                          (and (coll? reads-val) (empty? reads-val)))]]
               {:processor proc-kw
                :subscribes (literal-keyword-set (map-entry-value proc-v-loc :subscribes))
                :reads (literal-keyword-set reads-loc)
                :reads-loc reads-loc
                :reads-missing? (nil? reads-loc)
                :reads-empty? reads-empty?
                :produces (literal-keyword-set (map-entry-value proc-v-loc :produces))
                :file path
                :loc proc-k-loc})]
         (-> acc
             (update :read-models into (map-keyword-keys read-models-map))
             (update :queries into (map-keyword-keys queries-map))
             (update :triggers into triggers)
             (update :processors into procs))))
     {:file path :read-models #{} :queries #{} :triggers [] :processors []}
     models)))

(defn- event-model-procs-by-target
  "Index modeled :todo-processors entries by processor keyword."
  [event-model]
  (into {} (map (juxt :processor identity)) (:processors event-model)))

(defn- sibling-event-model-procs
  "Load modeled :todo-processors entries from the sibling core/event_model file for proc-path."
  [proc-path event-model-by-path]
  (if-let [em-path (sibling-core-file proc-path "event_model")]
    (let [em-data (or (get event-model-by-path em-path)
                      (when-let [em-root (safe-parse-file em-path)]
                        (extract-event-model-data em-path em-root (namespace-info em-root))))]
      (event-model-procs-by-target em-data))
    {}))

(defn- check-processor-empty-reads
  "Enforce non-empty To-Do Query :reads across defprocessor and sibling defeventmodel :todo-processors."
  [path proc-decl em-procs-by-target]
  (let [{:keys [loc target options-loc]} proc-decl
        reads-loc (when options-loc (map-entry-value options-loc :grain.event-model/reads))
        reads-val (when reads-loc (value reads-loc))
        em-proc (get em-procs-by-target target)]
    (cond
      (nil? reads-loc)
      (if (and em-proc (not (:reads-empty? em-proc)))
        []
        [(make-finding
          :automation/processor-empty-reads
          path
          (or options-loc loc)
          target
          (str "Todo processor " target
               " is missing :grain.event-model/reads and has no non-empty :reads in defeventmodel :todo-processors; "
               "declare a To-Do Query backed by a To-Do Read Model (read-model -> query -> todo-processor)."))])

      (or (nil? reads-val)
          (and (coll? reads-val) (empty? reads-val)))
      [(make-finding
        :automation/processor-empty-reads
        path
        reads-loc
        target
        (str "Todo processor " target " declares empty :grain.event-model/reads " (pr-str reads-val)
             "; declare a non-empty To-Do Query backed by a To-Do Read Model (read-model -> query -> todo-processor)."))]

      :else [])))

(defn- valid-effect-map?
  "Return true when map-loc contains both :result/effect and :result/checkpoint."
  [loc]
  (and (= :map (z/tag loc))
       (map-has-key? loc :result/effect)
       (map-has-key? loc :result/checkpoint)))

(defn- collect-locs-outside-effect-thunks
  "Walk loc collecting descendants while skipping :result/effect value thunks in valid effect maps."
  [loc]
  (when loc
    (if (valid-effect-map? loc)
      (let [entries (map-entries loc)
            non-effect-locs (mapcat (fn [[k-loc v-loc]]
                                      (if (= :result/effect (value k-loc))
                                        [k-loc]
                                        (concat [k-loc] (collect-locs-outside-effect-thunks v-loc))))
                                    entries)]
        (cons loc non-effect-locs))
      (cons loc (mapcat collect-locs-outside-effect-thunks (children loc))))))

(defn- body-call-locs-outside-effect-thunks
  "Return non-data list call locs within body-locs outside valid :result/effect thunks."
  [body-locs]
  (for [loc (mapcat collect-locs-outside-effect-thunks body-locs)
        :when (and (= :list (z/tag loc))
                   (not (data? loc))
                   (symbol? (value (z/down loc))))]
    loc))

(defn- local-external-io-fns
  "Compute the set of same-file defn/defn- symbols that directly or transitively invoke external I/O."
  [info defns]
  (let [direct (set (keep (fn [[fn-sym {:keys [body-locs]}]]
                            (when (some #(direct-external-io-call? info %)
                                        (body-call-locs-outside-effect-thunks body-locs))
                              fn-sym))
                          defns))]
    (loop [io-fns direct]
      (let [expanded
            (reduce
             (fn [acc [fn-sym {:keys [body-locs]}]]
               (if (contains? acc fn-sym)
                 acc
                 (let [calls-io-fn?
                       (some (fn [call-loc]
                               (let [head (call-head-sym call-loc)]
                                 (and (symbol? head)
                                      (nil? (namespace head))
                                      (not (shadowed? (z/down call-loc) head))
                                      (contains? acc head))))
                             (body-call-locs-outside-effect-thunks body-locs))]
                   (if calls-io-fn? (conj acc fn-sym) acc))))
             io-fns
             defns)]
        (if (= expanded io-fns)
          io-fns
          (recur expanded))))))

(defn- external-io-call-in-processor?
  "Return the offending symbol if call-loc invokes an external I/O side effect directly or via a local helper."
  [info local-io-fns call-loc]
  (or (direct-external-io-call? info call-loc)
      (let [head (call-head-sym call-loc)]
        (when (and (symbol? head)
                   (nil? (namespace head))
                   (not (shadowed? (z/down call-loc) head))
                   (contains? local-io-fns head))
          head))))

(defn- check-processor-imperative-return
  "Reject :result/effect without :result/checkpoint and imperative external I/O returning bare {}."
  [path info local-io-fns proc-decl]
  (let [{:keys [target body-locs]} proc-decl
        all-body-locs (mapcat subtree-locs body-locs)
        uncheckpointed-effect-maps
        (for [loc all-body-locs
              :when (and (= :map (z/tag loc))
                         (not (data? loc))
                         (map-has-key? loc :result/effect)
                         (not (map-has-key? loc :result/checkpoint)))]
          (make-finding
           :automation/processor-imperative-bare-return
           path
           loc
           target
           (str "Todo processor " target " returns :result/effect without :result/checkpoint.")))
        outside-calls (body-call-locs-outside-effect-thunks body-locs)
        has-structured-return?
        (some (fn [loc]
                (and (= :map (z/tag loc))
                     (not (data? loc))
                     (or (valid-effect-map? loc)
                         (map-has-key? loc :result/events))))
              all-body-locs)
        imperative-calls
        (when-not has-structured-return?
          (keep (fn [loc]
                  (when-let [sym (external-io-call-in-processor? info local-io-fns loc)]
                    [loc sym]))
                outside-calls))
        imperative-findings
        (when-let [[call-loc sym] (first imperative-calls)]
          [(make-finding
            :automation/processor-imperative-bare-return
            path
            call-loc
            target
            (str "Todo processor " target " executes imperative external I/O side effect " sym
                 " and returns bare {} instead of :result/effect + :result/checkpoint or :result/events."))])]
    (vec (concat uncheckpointed-effect-maps imperative-findings))))

(defn- lint-processors-file
  "Check all defprocessor declarations in core/processors.clj."
  [path root info defns em-procs-by-target]
  (let [local-io-fns (local-external-io-fns info defns)
        processors (filter #(declaration-kind info % #{"defprocessor"}) (top-level-forms root))]
    (vec
     (mapcat (fn [p-loc]
               (let [decl (parse-grain-decl p-loc)]
                 (concat (check-processor-empty-reads path decl em-procs-by-target)
                         (check-processor-imperative-return path info local-io-fns decl))))
             processors))))

;; --- Rules 6 And 7 Event Model Topology ---

(defn- sibling-empty-reads-targets
  "Return the set of processor targets already flagged for :automation/processor-empty-reads by sibling core/processors.clj."
  [em-path em-procs-by-target proc-empty-reads-by-file parse-error-files]
  (if-let [proc-path (sibling-core-file em-path "processors")]
    (cond
      (contains? parse-error-files proc-path)
      #{}

      (contains? proc-empty-reads-by-file proc-path)
      (get proc-empty-reads-by-file proc-path)

      :else
      (if-let [proc-root (safe-parse-file proc-path)]
        (let [proc-info (namespace-info proc-root)
              processors (filter #(declaration-kind proc-info % #{"defprocessor"})
                                 (top-level-forms proc-root))]
          (into #{}
                (comp (map parse-grain-decl)
                      (mapcat #(check-processor-empty-reads proc-path % em-procs-by-target))
                      (map :target))
                processors))
        #{}))
    #{}))

(defn- lint-event-models
  "Check Rules 4, 6, and 7 across all scanned core/event_model.clj files."
  [event-model-records proc-empty-reads-by-file parse-error-files]
  (let [triggers (mapcat :triggers event-model-records)
        processors (vec (sort-by :processor (mapcat :processors event-model-records)))
        all-read-models (into #{} (mapcat :read-models) event-model-records)
        all-queries (into #{} (mapcat :queries) event-model-records)
        triggers-by-event (group-by :event triggers)
        shared-trigger-findings
        (for [[trigger-ev entries] (sort-by key triggers-by-event)
              :let [subscribers (->> processors
                                     (filter #(contains? (:subscribes %) trigger-ev))
                                     (map :processor)
                                     distinct
                                     sort
                                     vec)]
              :when (>= (count subscribers) 2)
              :let [primary (first (sort-by (juxt :file #(loc-pos (:loc %))) entries))]]
          (make-finding
           :automation/shared-periodic-trigger
           (:file primary)
           (:loc primary)
           trigger-ev
           (str "Periodic trigger event " trigger-ev " is subscribed to by multiple todo-processors "
                (pr-str subscribers) "; give each automation its own disjoint periodic trigger.")))
        overlap-findings
        (for [i (range (count processors))
              j (range (inc i) (count processors))
              :let [p1 (nth processors i)
                    p2 (nth processors j)
                    shared-reads (set/intersection (:reads p1) (:reads p2))
                    shared-produces (set/intersection (:produces p1) (:produces p2))]
              :when (and (seq shared-reads) (seq shared-produces))
              :let [pair (vec (sort [(:processor p1) (:processor p2)]))]]
          (make-finding
           :automation/overlapping-todo-processors
           (:file p1)
           (:loc p1)
           pair
           (str "Todo processors " (pr-str pair) " overlap on reads " (pr-str shared-reads)
                " and produced commands " (pr-str shared-produces)
                "; split into disjoint single-owner To-Do read models.")))
        empty-reads-findings
        (for [record event-model-records
              :let [em-procs-by-target (event-model-procs-by-target record)
                    flagged-in-sibling (sibling-empty-reads-targets (:file record)
                                                                    em-procs-by-target
                                                                    proc-empty-reads-by-file
                                                                    parse-error-files)]
              p (:processors record)
              :let [read-model-reads (vec (sort (filter #(and (contains? all-read-models %)
                                                              (not (contains? all-queries %)))
                                                        (:reads p))))
                    finding
                    (cond
                      (:reads-empty? p)
                      (when-not (contains? flagged-in-sibling (:processor p))
                        (make-finding
                         :automation/processor-empty-reads
                         (:file p)
                         (or (:reads-loc p) (:loc p))
                         (:processor p)
                         (str "Todo processor " (:processor p)
                              (if (:reads-missing? p)
                                " in defeventmodel :todo-processors is missing :reads"
                                " in defeventmodel :todo-processors declares empty :reads")
                              "; declare a non-empty To-Do Query backed by a To-Do Read Model (read-model -> query -> todo-processor).")))

                      (seq read-model-reads)
                      (make-finding
                       :automation/processor-empty-reads
                       (:file p)
                       (or (:reads-loc p) (:loc p))
                       (:processor p)
                       (str "Todo processor " (:processor p) " declares :reads " (pr-str read-model-reads)
                            " pointing directly to a Read Model instead of a To-Do Query; "
                            "wire read-model -> query -> todo-processor."))

                      :else nil)]
              :when finding]
          finding)]
    (vec (concat shared-trigger-findings overlap-findings empty-reads-findings))))

;; --- Rule 8 Periodic Missing CAS ---

(defn- map-wrapped-with-cas?
  "Return true when an enclosing assoc or merge call adds :result/cas to map-loc."
  [map-loc]
  (boolean
   (some (fn [ancestor]
           (when (and (= :list (z/tag ancestor)) (not (data? ancestor)))
             (let [head (value (z/down ancestor))]
               (and (symbol? head)
                    (contains? #{"assoc" "merge" "cond->"} (name head))
                    (some #(= :result/cas (value %)) (subtree-locs ancestor))))))
         (take 2 (rest (take-while some? (iterate z/up map-loc)))))))

(defn- missing-cas-maps
  "Find all map literals in body-locs that emit :result/events without :result/cas."
  [body-locs]
  (for [body-loc body-locs
        loc (subtree-locs body-loc)
        :when (and (= :map (z/tag loc))
                   (not (data? loc))
                   (map-has-key? loc :result/events)
                   (not (map-has-key? loc :result/cas))
                   (not (map-wrapped-with-cas? loc)))]
    loc))

(defn- called-local-defns
  "Return same-file defn/defn- symbols referenced inside body-locs."
  [defns body-locs]
  (into #{}
        (for [body-loc body-locs
              loc (subtree-locs body-loc)
              :when (and (= :token (z/tag loc))
                         (not (data? loc)))
              :let [sym (value loc)]
              :when (and (symbol? sym)
                         (nil? (namespace sym))
                         (contains? defns sym)
                         (not (shadowed? loc sym)))]
          sym)))

(defn- lint-periodic-tasks-file
  "Check defperiodic handlers and their reachable same-file helpers for :result/cas."
  [path root info defns]
  (let [periodics (filter #(declaration-kind info % #{"defperiodic"}) (top-level-forms root))]
    (vec
     (mapcat
      (fn [p-loc]
        (let [{:keys [target body-locs]} (parse-grain-decl p-loc)
              direct-hits (map (fn [m-loc] [m-loc nil]) (missing-cas-maps body-locs))
              helper-hits
              (loop [queue (vec (called-local-defns defns body-locs))
                     visited #{}
                     hits []]
                (if (empty? queue)
                  hits
                  (let [fn-sym (first queue)
                        rest-q (subvec queue 1)]
                    (if (contains? visited fn-sym)
                      (recur rest-q visited hits)
                      (let [h-body (:body-locs (get defns fn-sym))
                            h-hits (map (fn [m-loc] [m-loc fn-sym]) (missing-cas-maps h-body))
                            next-fns (remove visited (called-local-defns defns h-body))]
                        (recur (into rest-q next-fns)
                               (conj visited fn-sym)
                               (into hits h-hits)))))))
              all-hits (concat direct-hits helper-hits)]
          (for [[m-loc via-fn] all-hits]
            (make-finding
             :automation/periodic-missing-cas
             path
             m-loc
             target
             (str "Periodic task " target
                  (when via-fn (str " (via helper " via-fn ")"))
                  " emits :result/events without :result/cas guard.")))))
      periodics))))

;; --- File Linting And Scanning ---

(defn- parse-source-record
  "Parse one service source file into a reusable record, capturing parse errors cleanly."
  [path source]
  (try
    (let [root (parse-file source)
          info (namespace-info root)]
      {:path path
       :source source
       :root root
       :info info
       :event-model (when (event-model-file? path)
                      (extract-event-model-data path root info))
       :parse-error? false})
    (catch Exception error
      {:path path
       :source source
       :root nil
       :info nil
       :event-model nil
       :parse-error? true
       :parse-error-finding {:rule :parse/error
                             :file path
                             :row 1
                             :col 1
                             :target nil
                             :parse-error? true
                             :message (str "Cannot lint source: " (ex-message error))}})))

(defn- lint-parsed-file
  "Lint one parsed service source record using sibling event-model context where needed."
  [{:keys [path source root info event-model parse-error? parse-error-finding]} event-model-by-path]
  (if parse-error?
    {:findings [parse-error-finding]
     :event-model nil
     :parse-error? true}
    (let [need-defns? (or (queries-file? path)
                          (commands-file? path)
                          (processors-file? path)
                          (periodic-tasks-file? path))
          defns (when need-defns? (parse-defn-forms root))
          em-procs-by-target (when (processors-file? path)
                               (sibling-event-model-procs path event-model-by-path))
          findings (concat
                    (when (queries-file? path)
                      (lint-queries-file path root info defns))
                    (when (commands-file? path)
                      (lint-commands-file path root info defns))
                    (lint-raw-event-store-append path source root info)
                    (when (processors-file? path)
                      (lint-processors-file path root info defns em-procs-by-target))
                    (when (periodic-tasks-file? path)
                      (lint-periodic-tasks-file path root info defns)))]
      {:findings (vec findings)
       :event-model event-model
       :parse-error? false})))

(defn source-files
  "Collect sorted, normalized relative paths of service Clojure source files under roots."
  [roots]
  (->> roots
       (mapcat (fn [root]
                 (when-not (fs/exists? root)
                   (throw (ex-info "Lint input does not exist" {:path root})))
                 (if (fs/directory? root)
                   (fs/glob root "**.{clj,cljc,cljs}")
                   [(fs/path root)])))
       (map relative-path)
       (remove #(re-find #"(^|/)(test|tests|target|node_modules|\.git)/" %))
       (filter service-source-file?)
       distinct
       sort
       vec))

;; --- Shrinking Ratchet Evaluation ---

(defn- root-covers-path?
  "Return true when a scanned directory root covers repo-relative target-path."
  [roots target-path]
  (some (fn [root]
          (when (fs/directory? root)
            (let [rel-root (relative-path root)]
              (or (str/blank? rel-root)
                  (= "." rel-root)
                  (str/starts-with? target-path (str rel-root "/"))))))
        roots))

(defn- entry-in-scope?
  "Return true when an allowlist entry's file was scanned or deleted inside a scanned service."
  [roots scanned-set parse-error-files entry]
  (let [entry-file (:file entry)
        svc-prefix (service-dir-prefix entry-file)]
    (and (not (contains? parse-error-files entry-file))
         (or (contains? scanned-set entry-file)
             (and (not (fs/exists? entry-file))
                  svc-prefix
                  (fs/directory? svc-prefix)
                  (root-covers-path? roots entry-file))))))

(defn- allowlist-key
  "Return the ratchet matching key [:rule :file :target] for a finding or allowlist entry."
  [{:keys [rule file target]}]
  [rule file target])

(defn apply-ratchet
  "Filter findings against allowlist and emit failures for any stale in-scope allowlist entries."
  [roots scanned-files findings parse-error-files allowlist]
  (let [scanned-set (set scanned-files)
        active-keys (set (map allowlist-key (remove :parse-error? findings)))
        allowlist-keys (set (map allowlist-key allowlist))
        unallowlisted (vec (remove #(and (not (:parse-error? %))
                                         (contains? allowlist-keys (allowlist-key %)))
                                   findings))
        stale-findings
        (vec
         (for [entry allowlist
               :when (and (entry-in-scope? roots scanned-set parse-error-files entry)
                          (not (contains? active-keys (allowlist-key entry))))]
           {:rule (:rule entry)
            :file (:file entry)
            :row 1
            :col 1
            :target (:target entry)
            :stale? true
            :message (str "[" (:rule entry) "] Stale allowlist entry for "
                          (pr-str (:target entry))
                          " (issue " (pr-str (:issue entry))
                          "): violation no longer occurs. Delete this stale entry from scripts/lint_event_modeling.bb. See "
                          skill-reference)}))]
    (vec (sort-by (juxt :file :row :col (comp str :rule))
                  (concat unallowlisted stale-findings)))))

;; --- CLI Parsing And Entrypoint ---

(defn- parse-args
  "Parse CLI flags (--allowlist-file, --dump-allowlist) and positional paths."
  [args]
  (loop [remaining args
         opts {:allowlist-file nil
               :dump-allowlist? false
               :paths []}]
    (if (empty? remaining)
      opts
      (let [arg (first remaining)]
        (cond
          (= "--dump-allowlist" arg)
          (recur (rest remaining) (assoc opts :dump-allowlist? true))

          (= "--allowlist-file" arg)
          (if-let [path (second remaining)]
            (recur (nnext remaining) (assoc opts :allowlist-file path))
            (throw (ex-info "Missing path after --allowlist-file" {})))

          (str/starts-with? arg "--")
          (throw (ex-info (str "Unknown flag: " arg) {:flag arg}))

          :else
          (recur (rest remaining) (update opts :paths conj arg)))))))

(defn- load-allowlist
  "Load the active allowlist from --allowlist-file or return default-allowlist."
  [allowlist-file]
  (if allowlist-file
    (do
      (when-not (fs/exists? allowlist-file)
        (throw (ex-info "Allowlist file does not exist" {:path allowlist-file})))
      (let [data (edn/read-string (slurp allowlist-file))]
        (when-not (sequential? data)
          (throw (ex-info "Allowlist EDN must be a sequential collection of entry maps"
                          {:path allowlist-file})))
        (vec data)))
    default-allowlist))

(defn -main [& args]
  (try
    (let [{:keys [allowlist-file dump-allowlist? paths]} (parse-args args)]
      (if dump-allowlist?
        (do
          (println (pr-str default-allowlist))
          0)
        (let [allowlist (load-allowlist allowlist-file)
              roots (if (seq paths) paths (vec (filter fs/exists? default-roots)))
              files (source-files roots)
              parsed (mapv (fn [path] (parse-source-record path (slurp path))) files)
              event-model-by-path (into {}
                                        (keep (fn [{:keys [path event-model]}]
                                                (when event-model [path event-model])))
                                        parsed)
              results (mapv (fn [rec] [(:path rec) (lint-parsed-file rec event-model-by-path)]) parsed)
              file-findings (mapcat (comp :findings second) results)
              event-models (keep (comp :event-model second) results)
              parse-error-files (set (keep (fn [[p r]] (when (:parse-error? r) p)) results))
              proc-empty-reads-by-file
              (into {}
                    (keep (fn [[p {:keys [findings parse-error?]}]]
                            (when (and (processors-file? p) (not parse-error?))
                              [p (into #{}
                                       (comp (filter #(= :automation/processor-empty-reads (:rule %)))
                                             (map :target))
                                       findings)])))
                    results)
              topology-findings (lint-event-models event-models proc-empty-reads-by-file parse-error-files)
              all-findings (concat file-findings topology-findings)
              failures (apply-ratchet roots files all-findings parse-error-files allowlist)]
          (doseq [{:keys [file row col message]} failures]
            (println (format "%s:%s:%s: error: %s" file (or row 1) (or col 1) message)))
          (if (seq failures)
            (do
              (println (format "FAIL: %d Event Modeling violation(s)." (count failures)))
              1)
            (do
              (println (format "OK: Event Modeling rules satisfied (%d service source files checked)."
                               (count files)))
              0)))))
    (catch Exception error
      (println "FAIL:" (ex-message error) (ex-data error))
      1)))

(when (= *file* (System/getProperty "babashka.file"))
  (System/exit (apply -main *command-line-args*)))
