(ns app.turnstile.interface-test
  (:require [clojure.test :refer [deftest is testing]]
            [app.turnstile.interface :as turnstile]))

(deftest noop-verifier-is-unconfigured-and-bypasses
  (let [v (turnstile/noop-verifier)]
    (is (turnstile/verifier? v))
    (is (= :noop (turnstile/verifier-kind v)))
    (is (false? (turnstile/configured? v)))
    (is (nil? (turnstile/site-key v)))
    (is (= {:outcome :bypassed-unconfigured}
           (turnstile/verify-token! v {:token nil :remote-ip "203.0.113.1"})))))

(deftest stub-verifier-records-calls-and-switches-outcomes
  (let [v (turnstile/stub-verifier {:site-key "0x4AAAAAAA_TEST" :outcome :passed})]
    (is (turnstile/verifier? v))
    (is (= :stub (turnstile/verifier-kind v)))
    (is (true? (turnstile/configured? v)))
    (is (= "0x4AAAAAAA_TEST" (turnstile/site-key v)))
    (is (= {:outcome :passed}
           (turnstile/verify-token! v {:token "tok-1" :remote-ip "203.0.113.5"})))
    (turnstile/set-outcome! v :rejected ["timeout-or-duplicate"])
    (is (= {:outcome :rejected :error-codes ["timeout-or-duplicate"]}
           (turnstile/verify-token! v {:token "tok-2" :remote-ip "203.0.113.6"})))
    (turnstile/set-outcome! v :unavailable)
    (is (= {:outcome :unavailable}
           (turnstile/verify-token! v {:token "tok-3"})))
    (testing "recorded calls capture every invocation in order"
      (is (= [{:token "tok-1" :remote-ip "203.0.113.5"}
              {:token "tok-2" :remote-ip "203.0.113.6"}
              {:token "tok-3"}]
             (turnstile/recorded-calls v))))))
