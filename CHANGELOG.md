# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html)
for the Kotlin API surface.

## [Unreleased]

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
