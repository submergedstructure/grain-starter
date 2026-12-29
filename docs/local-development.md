# Run Grain Starter locally

You'll need Git, a JDK (21 recommended), the Clojure CLI, and Babashka (`bb`, used for repository lints and the `.nrepl-port` discovery/evaluation helper; `bb >= 1.13.232` is recommended if you also use `bb repl --connect`). Node.js/npm is needed when editing and recompiling ClojureScript client assets with `shadow-cljs`. Docker Compose is optional and only needed if you want to inspect rendered HTML OTP emails in a local Mailpit inbox.

## Zero-Docker quick start (default)

From the repository root, start the application with no environment variables:

```sh
(cd projects/app && clojure -M:run)
```

To also open a loopback nREPL server for interactive development:

```sh
(cd projects/app && NREPL_PORT=7888 clojure -M:run)
```

In a second terminal, once the app is listening, `curl -fsS http://127.0.0.1:8080/healthcheck` returns `OK`. SQLite stores committed events in `projects/app/storage/events.sqlite`, and disposable LMDB read models are rebuilt automatically in a temporary directory on startup.

## Try self-serve sign-in locally

In `dev` mode with default settings, `auth-provider-local` runs completely in-memory with zero Docker containers or cloud credentials:

1. Open [http://127.0.0.1:8080/](http://127.0.0.1:8080/) and follow **Sign in** to [http://127.0.0.1:8080/auth/sign-in](http://127.0.0.1:8080/auth/sign-in).
2. **Email 6-digit OTP:** Enter any non-disposable email address and click **Send 6-digit code**. Development mode displays the generated 6-digit code directly in a banner on the verification screen; enter it to create your account and sign in.
3. **Simulated Google OAuth (PKCE):** Click **Continue with Google** to open the dev-only local simulator (`/auth/oauth/google/local`), enter any verified email address, and complete the PKCE callback. Signing in with Google or Email OTP using the same email address opens the exact same account.
4. **Account management & deletion:** Visit [http://127.0.0.1:8080/account](http://127.0.0.1:8080/account) to sign out across all sessions or test confirmed permanent account deletion (and clean re-signup with the same email).

## Optional: inspect rendered OTP emails in Mailpit

To preview the rendered HTML and plain-text 6-digit OTP emails in a local inbox, start Mailpit with Docker Compose and enable the `mailpit` email provider:

```sh
docker compose up -d mailpit
(cd projects/app && EMAIL__PROVIDER=mailpit clojure -M:run)
```

Request a 6-digit code on [http://127.0.0.1:8080/auth/sign-in](http://127.0.0.1:8080/auth/sign-in), then open the [Mailpit inbox](http://127.0.0.1:8025) to inspect the delivered HTML and plain-text email. Local delivery requires no cloud credentials. To stop, press Ctrl-C in the app terminal and run `docker compose down` to remove the Mailpit container and its messages.

## Interactive JVM nREPL workflow (Babashka-first & MCP-agnostic)

Use Babashka's `scripts/nrepl.bb` helper as the default CLI/agent workflow for discovering and safely evaluating against a running JVM nREPL (alongside plain `bb repl --connect` for quick one-liners, editor clients such as CIDER/Calva/Conjure, or an optional connected nREPL MCP server), with cold Polylith CLI test runs as the final fallback:

- **Discover an existing worktree-local server first (read-only):**
  ```sh
  bb scripts/nrepl.bb discover
  ```
  Probes `<repo-root>/.nrepl-port` (`brick`) and `<repo-root>/projects/app/.nrepl-port` (`app`) strictly within the current repository/worktree root (never walking parent directories, never auto-starting a JVM, and never deleting stale `.nrepl-port` files).
- **Lightweight brick-level nREPL (pure logic, schemas, reducers, brick tests):**
  ```sh
  clojure -M:dev:test:nrepl
  ```
  Uses the `:nrepl` alias in root `deps.edn` (bound to `127.0.0.1`) and writes `.nrepl-port` automatically.
- **Full-app loopback nREPL (live Grain system, Event Store, read models, HTTP routes):**
  ```sh
  (cd projects/app && NREPL_PORT=7888 clojure -M:run)
  ```
  Starts the application on `127.0.0.1:8080`, listens for nREPL connections on `127.0.0.1:7888`, installs Grain's dev `code-agent-tools`, automatically writes `projects/app/.nrepl-port` on start (recording the actual bound port, including for ephemeral `NREPL_PORT=0`), and removes `projects/app/.nrepl-port` on clean stop or failed startup. Because `<repo-root>/.nrepl-port` (`brick`) and `projects/app/.nrepl-port` (`app`) are kept separate, both REPLs can run side-by-side without overwriting each other.
- **Evaluate safely in a fresh stateless session:**
  ```sh
  bb scripts/nrepl.bb eval -e "(+ 1 2)"
  bb scripts/nrepl.bb eval --target app -e "(keys (ns-publics 'user))"
  bb scripts/nrepl.bb eval --stdin <<'EOF'
  (require 'app.user-service.core.logic)
  (app.user-service.core.logic/normalize-email " Alice@Example.com ")
  EOF
  ```
  Connects automatically when one worktree target is live, fails fast when both `brick` and `app` are live so you choose explicitly with `--target brick`, `--target app`, or `--port <port>`, enforces bounded printing (`--print-length 100`, `--print-level 20`, `--max-output-chars 16000`) and a default timeout (`--timeout-ms 10000`), and prints structured exception diagnostics to stderr on failure.
- **Quick ad-hoc one-liners (`bb repl --connect`):** On Babashka `>= 1.13.232`, you can also run `bb repl --connect -e '(+ 1 2)'` (or `bb repl --connect 7888 -e '(+ 1 2)'`) directly.

Reload only the edited application namespaces while iterating, restart the app whenever Grain registrations or HTTP routes change, and finish with a cold `clojure -M:poly test` run before committing.

## Develop client-side code in ClojureScript (`shadow-cljs`)

Application-owned browser scripts (`auth-sign-in`, `umami-analytics`, and `webmcp`) are authored in ClojureScript under each owning component's `src/app/<component>/client/` directory and compiled with [shadow-cljs](https://shadow-cljs.github.io/docs/UsersGuide.html) using `deps.edn` (`:cljs` alias) and `shadow-cljs.edn`.

Install the local `shadow-cljs` npm launcher once per clone:

```sh
npm install
```

Watch a build while editing ClojureScript sources:

```sh
npx shadow-cljs watch auth-sign-in
# or: npx shadow-cljs watch umami-analytics
# or: npx shadow-cljs watch webmcp
```

Attach a CLJS REPL strictly per the official [shadow-cljs User's Guide](https://shadow-cljs.github.io/docs/UsersGuide.html) once the watched build is open in a browser tab:

- **Via nREPL (`.shadow-cljs/nrepl.port`):** Connect your nREPL MCP or editor client to the port in `.shadow-cljs/nrepl.port`, switch to a build with `(shadow.cljs.devtools.api/nrepl-select :auth-sign-in)` (or `:umami-analytics` / `:webmcp`), and return to JVM Clojure with `:cljs/quit`.
- **Via CLI (`shadow-cljs cljs-repl`):** Run `npx shadow-cljs cljs-repl auth-sign-in` (or `umami-analytics` / `webmcp`) and exit with `:cljs/quit`.

Generate optimized release bundles into each component's `resources/web-api/public/assets/` directory before committing or building an uberjar:

```sh
npm run cljs:release
```
