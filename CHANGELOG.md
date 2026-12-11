# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html)
for the Kotlin API surface.

## [Unreleased]

### Changed

- Build/CI synced with android-library-template: consolidated
  `ci.yml` (Lint / Test / Build, shared Gradle cache written only by
  main, docs-only paths ignored), weekly OSV-Scanner `audit.yml`,
  release workflow now parses coordinates from `library/build.gradle.kts`
  (tag must match, changelog section required and used as release
  notes, dry-run dispatch with version input), and the Jackson
  build-tooling pin moved to 2.22.3. No library API or behaviour
  change.

## [0.2.0] - 2026-12-11

### Added

- Relay mode: send traces and logs through a server-side OTLP relay
  instead of directly to an OTLP endpoint, using the stock OTLP
  exporter. Configure with
  `relay { baseUrl = "https://relay.example.com"; tokenProvider = ... }`.
  The app's device token authenticates each request; the
  Grafana token never leaves the server. Direct OTLP mode is unchanged.
  Note: with the stock exporter the client cannot observe relay response
  codes — a 401 drops the batch silently with no retry, a 429 is retried
  on the SDK's own schedule, and `partial_success` is not visible to the
  client. See the README's relay section.
- DPoP proof per relay request: `TokenProvider.provideDpopProof(method, url)`
  supplies a fresh RFC 9449 proof, sent as the `DPoP` header alongside
  `Authorization` on every traces and logs batch. The relay requires it —
  a token without a valid proof is rejected with 401, exactly like a bad
  token. The proof is signed by the app with the device key; the library
  never generates proofs. A missing proof (null, timeout, throw, or the
  default implementation left in place) means the batch goes out with
  `Authorization` only and is dropped by the relay — there is no fallback
  that strips DPoP and no retry without a proof.
- Token- and proof-supply diagnostics in `Guard.diagnostics()`: provider calls,
  null returns, timeouts, throws, for the token and the proof separately.
  There are no per-status relay counters — the stock exporter gives the
  library none of those numbers.
- TOML `[relay]` section (`base_url` only); the token provider is always
  code-supplied, never file-settable.
- Relay-mode tests against a fake relay (MockWebServer): token injection
  per request, provider null/timeout/throw fail-open, gzip protobuf
  decoding, paths, `partial_success` invisibility, 429 retry with a
  fresh token, persistent 401 with automatic recovery, client-error
  silence, network-failure retry, oversize-batch 413, config validation,
  plus a fake-relay integration test and an instrumented smoke test.

### Fixed

- An unparseable endpoint or relay base URL (e.g. `::::`) leaked
  `URISyntaxException` instead of failing as `InvalidConfig`.

### Known limitations

- The library never generates DPoP proofs: the host app supplies a
  fresh proof per batch via
  `TokenProvider.provideDpopProof(method, url)`, signed with the
  device key. A missing proof (null, timeout, or throw) means the
  batch is sent with `Authorization: Bearer` only and the relay
  rejects it with 401 — there is no fallback and no retry without a
  proof.
- When the batch processor's queue is full, the SDK drops the newest
  record, not the oldest — a deviation from the relay contract, accepted
  in v1 and documented in the README.
- A network failure is retried by the SDK worker like a 429 (up to 8
  attempts, ~35 minutes worst case), not dropped immediately — verified
  from the SDK 0.11.0 source and proved live against a restarted fake
  relay.

## [0.1.0] - 2026-12-10

The spectro v1.0 scope, as 0.1.0 — a pure-Kotlin Android port of
[spectro](https://github.com/auricvex/spectro) (Rust) 0.2.0, on the
OpenTelemetry Kotlin SDK 0.11.0 (pinned exactly).

### Added

- One-call init: `Spectro.init {}` / `ConfigBuilder` with `serviceName`
  (required, never hardcoded), endpoint, bearer token, TLS options,
  and builder > config file > defaults precedence. No endpoint means
  Logcat/console-only with one clear log line; never silently sends
  to `localhost:4318`. A second init throws `AlreadyInitialized`.
- Traces: `SpectroTracer` with `span {}` (current span, OK on success,
  `recordError` sets Error + a real `exception` event and rethrows),
  `startSpan` with an explicit parent span or incoming `traceparent`
  headers. Sampling: parent-based always-on default, trace-id-ratio,
  plus rule-based sampling — `DropRoute` / `DropSpanName` at span
  start, `KeepErrors` (on by default) / `KeepSlow` / `KeepStatusRange`
  rescued at span end. Propagation W3C TraceContext + Baggage by
  default, B3 single-header opt-in.
- Logs: Logcat bridge carrying trace/span IDs inside a span, OTel log
  records when an endpoint is configured.
- Metrics: long/double counters, gauges, histograms, up-down counters
  via `guard.metrics()`; labels redacted at bind time; an in-process
  store with `snapshot()` (see the README for the SDK export gap).
- Guard: `flush()` / `shutdown()` reporting the first export error
  plus diagnostics (export errors, drop-rule drops, rescues,
  redactions); `Spectro.autoFlushOnBackground()` flushes on app
  background via `ProcessLifecycleOwner`.
- OkHttp interceptor: adds `traceparent` to every request and creates
  client HTTP spans; route pattern as attribute, never the concrete
  URL, user IDs, or bodies. 5xx sets the span Error.
- Built-in redaction: sensitive field names, emails, JWTs, Bearer
  tokens, AWS keys, Luhn-checked card numbers, high-entropy keys,
  secret prefixes, PEM blocks — at span end, in log bodies, and in
  metric labels. `Redactor` hook runs after the built-in one and can
  never un-redact.
- Test harness: `TestTelemetry` with in-memory span/log/metric
  capture, no network.
- TOML config file (`ConfigBuilder.fromFile`), mirroring spectro
  `Config::from_file`, with `${VAR}` / `${VAR:-default}`
  substitution.
- Resource detection: service name/version/instance ID (generated
  UUID when unset), deployment environment, OS version, device model,
  app version — best-effort, never fails init.
- 57 JVM unit tests (JUnit 5), a Compose sample app demonstrating
  init + traced work + traced fetch, and an instrumented test that
  runs the same behaviour on the emulator.

### Known gaps (OTel Kotlin SDK 0.11.0)

- No metric export: no metric reader, no OTLP metric exporter, no
  synchronous counter/histogram factories. Counters and histograms
  are recorded in-process only; gauges and up-down counters are also
  recorded in the SDK's storage.
- No `io.opentelemetry.kotlin:core` artifact (it 404s); the init path
  is `implementation` + `exporters-otlp` + `exporters-core`.
- No custom `Sampler` from public API; no OTLP compression; no
  skip-verify (custom CA / mTLS only); no batch-queue drop counter.
