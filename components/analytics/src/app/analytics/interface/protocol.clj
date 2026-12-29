(ns app.analytics.interface.protocol)

(defprotocol AnalyticsProvider
  "Provider-neutral contract for optional cookieless web analytics delivery and CSP scoping."
  (provider-kind [provider]
    "Return a keyword identifying this analytics provider backend, such as :umami, :noop, or :stub.")
  (configured? [provider]
    "Return true when analytics head elements and Content-Security-Policy origins must be emitted.")
  (csp-script-origins [provider]
    "Return the ordered vector of Content-Security-Policy script-src origins required by this provider.")
  (csp-connect-origins [provider]
    "Return the ordered vector of Content-Security-Policy connect-src origins required by this provider.")
  (head-elements [provider asset-root]
    "Return a sequence of Hiccup head elements (for example [:script {...}]) for Datastar pages, or empty when unconfigured.")
  (head-html [provider asset-root]
    "Return an HTML fragment string for server-rendered <head> injection, or nil when unconfigured."))
