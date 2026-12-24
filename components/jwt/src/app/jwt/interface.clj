(ns app.jwt.interface
  (:require [buddy.sign.jwt :as jwt])
  (:import [java.time Instant]))

(defn sign [secret purpose claims expiration]
  (jwt/sign (assoc claims :purpose purpose :exp expiration) secret {:alg :hs256}))

(defn claims
  ([secret purpose tenant-id token]
   (claims secret purpose tenant-id token (.getEpochSecond (Instant/now))))
  ([secret purpose tenant-id token now-sec]
   (when (and (string? token) (<= 1 (count token) 4096))
     (try
       (let [now-epoch (long now-sec)
             payload (jwt/unsign token secret {:alg :hs256 :now now-epoch})]
         (when (and (= purpose (:purpose payload))
                    (= (str tenant-id) (:tenant-id payload))
                    (integer? (:exp payload))
                    (< now-epoch (:exp payload)))
           payload))
       (catch clojure.lang.ExceptionInfo _ nil)
       (catch IllegalArgumentException _ nil)))))
