(ns app.turnstile.interface
  (:require [clojure.string :as str]
            [app.turnstile.interface.protocol :as protocol]))

(def default-stub-site-key
  "Default public site key used by stub-verifier when none is supplied."
  "1x00000000000000000000AA")

(defn- non-blank [value]
  (when (string? value)
    (let [trimmed (str/trim value)]
      (when (seq trimmed) trimmed))))

(defn verifier?
  "Return true when value satisfies the TurnstileVerifier protocol."
  [value]
  (satisfies? protocol/TurnstileVerifier value))

(defn verifier-kind
  "Return the keyword identifying the configured TurnstileVerifier."
  [verifier]
  (protocol/verifier-kind verifier))

(defn configured?
  "Return true when the TurnstileVerifier is actively configured."
  [verifier]
  (boolean (protocol/configured? verifier)))

(defn site-key
  "Return the public client site key string for verifier, or nil when unconfigured."
  [verifier]
  (protocol/site-key verifier))

(defn verify-token!
  "Verify a single-use challenge token through the configured TurnstileVerifier."
  [verifier opts]
  (protocol/verify-token! verifier opts))

(defn noop-verifier
  "Build an unconfigured no-op TurnstileVerifier for local development and unconfigured tests."
  []
  (reify protocol/TurnstileVerifier
    (verifier-kind [_] :noop)
    (configured? [_] false)
    (site-key [_] nil)
    (verify-token! [_ _] {:outcome :bypassed-unconfigured})))

(defn stub-verifier
  "Build a deterministic in-memory recording TurnstileVerifier for automated tests."
  ([] (stub-verifier {}))
  ([{:keys [site-key outcome error-codes]}]
   (let [resolved-site-key (or (non-blank site-key) default-stub-site-key)
         state (atom {:outcome (or outcome :passed)
                      :error-codes (vec (or error-codes []))
                      :calls []})]
     (with-meta
       (reify protocol/TurnstileVerifier
         (verifier-kind [_] :stub)
         (configured? [_] true)
         (site-key [_] resolved-site-key)
         (verify-token! [_ opts]
           (swap! state update :calls conj opts)
           (let [{:keys [outcome error-codes]} @state]
             (cond-> {:outcome outcome}
               (seq error-codes) (assoc :error-codes error-codes)))))
       {::state state}))))

(defn recorded-calls
  "Return the vector of verification call maps recorded by a stub-verifier."
  [verifier]
  (when-let [state (::state (meta verifier))]
    (:calls @state)))

(defn set-outcome!
  "Update the simulated verification outcome (and optional error-codes) on a stub-verifier."
  ([verifier outcome]
   (set-outcome! verifier outcome []))
  ([verifier outcome error-codes]
   (when-let [state (::state (meta verifier))]
     (swap! state assoc
            :outcome outcome
            :error-codes (vec (or error-codes []))))))
