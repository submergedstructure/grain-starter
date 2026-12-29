(function () {
  "use strict";

  var ALLOWED_UTM_PARAMS = {
    utm_source: true,
    utm_medium: true,
    utm_campaign: true,
    utm_term: true,
    utm_content: true,
  };
  var lastTrackedPathname = null;

  function isDisabledInStorage() {
    try {
      return Boolean(
        window.localStorage && window.localStorage.getItem("umami.disabled")
      );
    } catch (_) {
      return false;
    }
  }

  function allowedDomainsFromScript() {
    try {
      var script =
        document.querySelector(
          'script[data-website-id][data-before-send="grainUmamiBeforeSend"]'
        ) || document.querySelector("script[data-website-id]");
      if (!script) return null;
      var raw = script.getAttribute("data-domains") || "";
      var domains = raw
        .split(",")
        .map(function (entry) {
          return entry.trim().toLowerCase();
        })
        .filter(Boolean);
      return domains.length ? domains : null;
    } catch (_) {
      return null;
    }
  }

  function sanitizePathname(rawPath) {
    var path = String(rawPath || "/");
    if (!path.startsWith("/")) {
      path = "/" + path;
    }
    // Adopters can add private-route redaction here, for example:
    // if (/^\/private\/[^/]+(?:\/.*)?$/.test(path)) return "/private/*";
    return path;
  }

  function sanitizeRelativeUrl(rawUrl) {
    var parsed;
    try {
      parsed = new URL(
        String(rawUrl || "/"),
        (window.location && window.location.origin) || "https://example.invalid"
      );
    } catch (_) {
      return { pathname: "/", url: "/" };
    }
    var cleanPath = sanitizePathname(parsed.pathname);
    var kept = new URLSearchParams();
    parsed.searchParams.forEach(function (value, key) {
      var lowerKey = String(key || "").toLowerCase();
      if (
        ALLOWED_UTM_PARAMS[lowerKey] &&
        typeof value === "string" &&
        value.trim().length > 0
      ) {
        kept.append(lowerKey, value);
      }
    });
    var qs = kept.toString();
    return {
      pathname: cleanPath,
      url: qs ? cleanPath + "?" + qs : cleanPath,
    };
  }

  function sanitizeReferrer(rawReferrer) {
    if (typeof rawReferrer !== "string") return rawReferrer;
    var trimmed = rawReferrer.trim();
    if (!trimmed) return "";
    try {
      var refUrl = new URL(trimmed, window.location.origin);
      if (
        window.location &&
        window.location.origin &&
        refUrl.origin.toLowerCase() === window.location.origin.toLowerCase()
      ) {
        var sanitized = sanitizeRelativeUrl(refUrl.pathname + refUrl.search);
        return refUrl.origin + sanitized.url;
      }
      return trimmed;
    } catch (_) {
      return trimmed;
    }
  }

  window.grainUmamiBeforeSend = function grainUmamiBeforeSend(type, payload) {
    try {
      if (!payload || typeof payload !== "object") {
        return false;
      }
      if (isDisabledInStorage()) {
        return false;
      }

      var allowedDomains = allowedDomainsFromScript();
      var currentHost = String(
        payload.hostname || (window.location && window.location.hostname) || ""
      )
        .trim()
        .toLowerCase();
      if (
        allowedDomains &&
        (!currentHost || allowedDomains.indexOf(currentHost) === -1)
      ) {
        return false;
      }

      var rawUrl =
        payload.url ||
        (window.location
          ? window.location.pathname +
            window.location.search +
            window.location.hash
          : "/");
      var sanitizedUrlInfo = sanitizeRelativeUrl(rawUrl);
      var sanitizedPathname = sanitizedUrlInfo.pathname;
      var hasCustomEventName =
        typeof payload.name === "string" && payload.name.trim().length > 0;

      if (type === "event" && !hasCustomEventName) {
        if (
          lastTrackedPathname !== null &&
          lastTrackedPathname === sanitizedPathname
        ) {
          return false;
        }
        lastTrackedPathname = sanitizedPathname;
      }

      var sanitizedReferrer = sanitizeReferrer(payload.referrer);

      return Object.assign({}, payload, {
        url: sanitizedUrlInfo.url,
        referrer: sanitizedReferrer,
      });
    } catch (_) {
      return false;
    }
  };
})();
