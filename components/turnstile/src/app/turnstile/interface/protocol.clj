(ns app.turnstile.interface.protocol)

(defprotocol TurnstileVerifier
  "Provider-neutral contract for server-side human verification challenge tokens."
  (verifier-kind [verifier]
    "Return a keyword identifying this verifier backend, such as :cloudflare, :noop, or :stub.")
  (configured? [verifier]
    "Return true when client challenge widgets must be rendered and server-side verification enforced.")
  (site-key [verifier]
    "Return the public client site key string when configured, or nil when unconfigured.")
  (verify-token! [verifier opts]
    "Verify a single-use challenge response token described by
     {:token string :remote-ip (optional string)}.
     Returns {:outcome (:passed | :rejected | :unavailable | :bypassed-unconfigured) ...}."))
