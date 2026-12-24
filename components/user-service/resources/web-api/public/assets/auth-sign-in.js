(function () {
  if (window.__grainAuthSignInInitialized) return;
  window.__grainAuthSignInInitialized = true;

  let googleSubmitInFlight = false;

  function resetGoogleSignInButton() {
    googleSubmitInFlight = false;
    const button = document.getElementById("google-sign-in-btn");
    if (button) {
      button.disabled = false;
      button.removeAttribute("aria-disabled");
    }
  }

  function attachSignInGuards() {
    const form = document.getElementById("google-oauth-form");
    if (!form || form.dataset.submitGuardBound === "true") return;
    form.dataset.submitGuardBound = "true";
    form.addEventListener("submit", function (event) {
      const button = document.getElementById("google-sign-in-btn");
      if (googleSubmitInFlight || (button && button.disabled)) {
        event.preventDefault();
        return;
      }
      googleSubmitInFlight = true;
      if (button) {
        button.disabled = true;
        button.setAttribute("aria-disabled", "true");
      }
    });
  }

  window.addEventListener("pageshow", function () {
    resetGoogleSignInButton();
    attachSignInGuards();
  });

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", attachSignInGuards, { once: true });
  } else {
    attachSignInGuards();
  }
})();
