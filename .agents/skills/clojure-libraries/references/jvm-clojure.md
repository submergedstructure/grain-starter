# Curated JVM Clojure Library Catalog

Proven, well-used **JVM Clojure** libraries to prefer over raw Java interop (`:import`) in `.clj` application code. Always verify the latest stable release with `bb .agents/skills/clojure-libraries/scripts/search_clojars.bb info <coord>` and check `clojure -A:dev -Stree` for already-present versions.

> **Do not use Babashka libraries (`babashka/fs`, `babashka/http-client`, `babashka/process`) in JVM Clojure application bricks.** Reserve Babashka libraries for `scripts/*.bb` tooling scripts.

---

## Libraries Already Transitive in This Workspace

Check `clojure -A:dev -Stree` and declare the matching version explicitly in the owning brick's `deps.edn` before introducing a new alternative:

| Domain | Library | Replaces Java imports |
|---|---|---|
| **URL & form encoding** | `ring/ring-codec` (`ring.util.codec`) | `java.net.URLEncoder`, `URLDecoder`, UTF-8 `StandardCharsets` |
| **Crypto, hashing, HMAC, Base64, CSPRNG, constant-time eq** | `buddy/buddy-core` (`buddy.core.hash`, `mac`, `codecs`, `codecs.base64`, `nonce`, `bytes`) | `MessageDigest`, `javax.crypto.Mac`, `SecretKeySpec`, `SecureRandom`, `java.util.Base64` |
| **JWT signing & verification** | `buddy/buddy-sign` (`buddy.sign.jwt`) | Manual JWT / JWS assembly |
| **JSON** | `org.clojure/data.json` (or `cheshire/cheshire`) | Hand-rolled JSON or Jackson Java interop |
| **Schemas & coercion** | `metosin/malli` | Manual validation / Java Bean validation |
| **Time (`.cljc` + JVM)** | `tick/tick` (built on `cljc.java-time`) | Verbose `java.time.*` arithmetic & formatting |
| **UUIDs (v3/v5/v1/v4)** | `danlentz/clj-uuid` | `java.util.UUID/nameUUIDFromBytes` |
| **AWS / S3-compatible APIs** | `com.cognitect.aws/api` (+ service descriptors like `com.cognitect.aws/s3`, `sesv2`) | Hand-rolled AWS SigV4 signing + raw HTTP |
| **SQL / JDBC** | `com.github.seancorfield/next.jdbc` | Raw `java.sql.*` JDBC interop |
| **HTTP server / routing** | `io.pedestal/*` / `ring/ring-core` (Jetty) | Raw `com.sun.net.httpserver.*` in tests |
| **Structured logging** | `org.clojure/tools.logging`, `com.brunobonacci/mulog` | *(Note: this repo standardizes on `java.util.logging` in `src/` and JUL `Handler` assertions in tests — check `AGENTS.md` before changing logging.)* |

---

## Well-Used JVM Clojure Libraries by Category

### HTTP Clients
- **`hato/hato`** — Idiomatic Clojure HTTP client wrapping JDK 11+ `java.net.http.HttpClient` with Ring-style request/response maps, connection pooling, timeouts, and async support. Best modern default on JVM 11+.
- **`clj-http/clj-http`** — Battle-tested, feature-rich Apache HttpClient wrapper; widely used when advanced cookie stores, multipart, or Apache HTTP features are needed.
- **`org.clj-commons/clj-http-lite`** — Lighter-weight `clj-http`-compatible client over `HttpURLConnection`.
- **`http-kit/http-kit`** (`org.httpkit.client`) — Fast, zero-external-dep async HTTP client (and server) in one tiny JAR.

### HTTP Servers & Test Stub Servers
- **`http-kit/http-kit`** (`org.httpkit.server`) — Tiny, fast Ring-compatible HTTP server; ideal for clean in-process Ring test stubs instead of `com.sun.net.httpserver.HttpServer`.
- **`ring/ring-jetty-adapter`** — Standard Ring Jetty adapter (Jetty is already on this workspace's classpath via Pedestal).
- **`metosin/reitit`** — Data-driven routing (works on JVM & CLJS) with Malli coercion.

### URI, URL & Codecs
- **`ring/ring-codec`** — `url-encode`, `url-decode`, `form-encode`, `form-decode`, `base64-encode`, `base64-decode`.
- **`lambdaisland/uri`** — Pure Clojure (`.cljc`) RFC 3986 URI parsing, joining, query-map conversion, and origin/path manipulation; replaces `java.net.URI` boilerplate.

### Crypto, Auth & Security
- **`buddy/buddy-core`** — Hashing (`sha256`, `sha512`), HMAC, encryption, Base64/hex codecs, CSPRNG (`nonce/random-bytes`), constant-time byte comparison (`bytes/equals?`).
- **`buddy/buddy-sign`** — JWS / JWT / JWE signing & verification.
- **`buddy/buddy-hashers`** — Password hashing (`bcrypt`, `argon2id`, `scrypt`).

### Data Formats (JSON, YAML, CSV, XML, Transit, EDN)
- **`metosin/jsonista`** — Fastest Jackson-backed Clojure JSON library when throughput matters.
- **`org.clojure/data.json`** — Pure Clojure, zero transitive deps, ideal for lightweight Polylith bricks.
- **`cheshire/cheshire`** — Mature Jackson-backed JSON/Smile/CBOR library.
- **`org.clojure/data.csv`** / **`org.clojure/data.xml`** — Official Clojure contrib libraries for CSV and XML.
- **`clj-commons/clj-yaml`** — YAML parsing/generation.
- **`com.cognitect/transit-clj`** — Compact, typed wire serialization between JVM Clojure and ClojureScript.

### Time & Scheduling
- **`clojure.java-time/clojure.java-time`** — Idiomatic JVM Clojure wrapper over `java.time` (zero CLJS overhead).
- **`tick/tick`** — `.cljc` date/time library (already transitive via Grain).
- **`jarohen/chime`** — Lightweight `java.time`-based scheduler (already transitive via Grain).

### Filesystem & I/O
- **`clojure.java.io`** (built-in) — Prefer `io/file`, `io/reader`, `io/writer`, `io/input-stream`, `io/output-stream`, `io/copy`, `io/resource`, `io/make-parents`, `io/delete-file` over raw `java.io.*` streams/readers.
- **`clj-commons/fs`** (`me.raynes.fs`) — Mature JVM Clojure filesystem utilities (`temp-dir`, `temp-file`, `delete-dir`, `copy`, `normalized`, `exists?`, `size`).
- *Note:* For simple security-critical path containment (`Path/.normalize` + `.startsWith`) or single-call `Files/createTempDirectory`, keeping minimal `java.nio.file` interop is also reasonable when avoiding extra deps.

### Async & Concurrency
- **`funcool/promesa`** — Composable Promises / `CompletableFuture` (`p/let`, `p/all`, `p/timeout`) across JVM & CLJS.
- **`org.clojure/core.async`** — CSP channels & `go` blocks (already transitive).
- **`manifold/manifold`** — Deferreds and streams for JVM async pipelines.

### Testing & Assertions
- **`nubank/matcher-combinators`** — Rich structural assertions for nested maps/sequences in `clojure.test`.
- **`org.clojure/test.check`** — Property-based generative testing (already transitive via Malli).

---

## Where Thin Java Interop Remains Preferred

Do not force a wrapper library when JDK interop is 1–3 clean lines with no well-maintained Clojure equivalent:
- **Unicode normalization:** `java.text.Normalizer/normalize` (`NFC` / `NFD`).
- **Locale-specific number/case formatting:** `java.util.Locale/ROOT`, `Locale/US`, `java.text.NumberFormat`.
- **IPv4/IPv6 address byte parsing:** `java.net.InetAddress` / `Inet4Address` / `Inet6Address`.
- **Low-level JDK primitives:** `java.util.zip.GZIPInputStream` (paired with `clojure.java.io/reader`), `java.net.ServerSocket` ephemeral port lookup, `java.util.Arrays/copyOfRange`.
- **Repo-mandated logging:** `java.util.logging.Logger` (and JUL `Handler` in tests) per `AGENTS.md`.
