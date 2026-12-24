(ns app.jwt.interface-test
  (:require [clojure.test :refer [deftest is]]
            [app.jwt.interface :as jwt])
  (:import [java.time Instant]))

(deftest accepts-only-current-tokens-for-the-purpose-and-tenant
  (let [tenant (random-uuid)
        key (str (random-uuid))
        data {:tenant-id (str tenant)}
        expiry (+ 1800 (.getEpochSecond (Instant/now)))
        token (jwt/sign key "magic-link" data expiry)]
    (is (= "magic-link" (:purpose (jwt/claims key "magic-link" tenant token))))
    (doseq [[secret purpose scope value]
            [[key "session" tenant token] [key "magic-link" (random-uuid) token]
             [(str (random-uuid)) "magic-link" tenant token]
             [key "magic-link" tenant (jwt/sign key "magic-link" data 1)]
             [key "magic-link" tenant "bad"]]]
      (is (nil? (jwt/claims secret purpose scope value))))))

(deftest evaluates-expiration-against-explicit-now-sec
  (let [tenant (random-uuid)
        key (str (random-uuid))
        token (jwt/sign key "session" {:tenant-id (str tenant)} 1000)]
    (is (= "session" (:purpose (jwt/claims key "session" tenant token 999))))
    (is (nil? (jwt/claims key "session" tenant token 1000)))
    (is (nil? (jwt/claims key "session" tenant token 1001)))))
