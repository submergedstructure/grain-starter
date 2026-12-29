# Set up and run the tests

Use Git, a JDK (21 recommended), the Clojure CLI and Babashka. From the repository root, install the Git hook once per clone.

```sh
./scripts/install-hooks.sh
```

On a new machine, install the versions of Chromium, Firefox and WebKit used by the browser tests.

```sh
(cd projects/app && clojure -M:test -e '(com.microsoft.playwright.CLI/main (into-array String ["install" "chromium" "firefox" "webkit"]))')
```

Run the full suite from the repository root.

```sh
clojure -M:poly test :all
```

For a smaller run while editing, `clojure -M:poly test` selects changed bricks and their dependants. Add `:project` to include affected project tests. Use `clojure -M:poly info` to inspect the workspace.

## Linting, Event Modeling & Spec Verification

Run the repository static checks, workspace check, Clojure static analysis, and Allium specification validation before finishing a change:

```sh
allium check app.allium
allium analyse app.allium
./scripts/lint.sh
clojure -M:poly check
clj-kondo --lint bases components projects development
```

`./scripts/lint.sh` runs all repository policy checks in parallel, including the Event Modeling static lint (`scripts/lint_event_modeling.bb`), Malli schema policy, read-model version check, and service component allowlist. You can also run the standalone Babashka unit tests for the Event Modeling static lint directly:

```sh
bb scripts/tests/lint_event_modeling_test.bb
```

The [contributor instructions](../AGENTS.md#verification) cover linting and verification. The [behaviour specification](../app.allium) describes what the application should do.
