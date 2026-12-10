# spectro-kotlin

Modern, modular observability helpers for Kotlin/Android — traces, metrics, and logs via OTLP, behind one-call initialization.

This is the Kotlin/Android port of [spectro](https://github.com/auricvex/spectro) (Rust) 0.2.0: same ideas, same defaults, same redaction and sampling rules, on the [OpenTelemetry Kotlin SDK 0.11.0](https://opentelemetry.io/docs/languages/kotlin/) (pinned exactly). Android-only — not KMP, not UniFFI.

## Quickstart

```kotlin
val guard = Spectro.init {
    serviceName = "family-hub"          // required, never hardcoded
    serviceVersion = "1.0.0"
    environment = "production"
    endpoint = "https://otel.example.com:4318"
    bearerToken = "…"                    // sent as Authorization: Bearer …
}
Spectro.autoFlushOnBackground()          // flush when the app backgrounds

// … later, or via Spectro.shutdown()
guard.shutdown()
```

Traces, logs, metrics:

```kotlin
val tracer = Spectro.tracer("http")
tracer.span("sync-users") { span ->
    span.setAttribute("http.route", "/users")
    Spectro.logger("sync").info("syncing users")
    Spectro.metrics().longCounter("sync_total").add(1)
}
```

With no endpoint configured, init still succeeds: spans and logs print to Logcat, and one clear line says telemetry is not being exported. spectro never silently sends to the spec's `localhost:4318` default. A second `init()` throws `SpectroError.AlreadyInitialized` instead of crashing.

## Layout

| Path | Role |
| --- | --- |
| `library/` | Android library module: the AAR, the public Kotlin API, JVM unit tests |
| `sample/` | Compose sample app consuming `:library` (and its instrumented test) |
| `build-logic/` | Convention plugins (AGP markers and the Compose BOM are pinned here, not in the version catalog) |
| `gradle/libs.versions.toml` | Version catalog for everything else |
| `scripts/` | `rename.sh`, `check-prereqs.sh`, `check-version-pins.sh` |
| `.github/workflows/` | One workflow per stage (`check`, `test`, `build`) + Dependabot weekly |

## Requirements

- JDK 17, Android SDK with platform 37.2 and build-tools 37.0.0, `just`

`just` lives in `~/.cargo/bin`, which non-interactive shells do not put on `PATH` — if `just` is not found, run `export PATH="$HOME/.cargo/bin:$PATH"` first.

Run `./scripts/check-prereqs.sh` to verify the host, or `just setup`.

## Configuration

`ConfigBuilder` — or `spectroConfig {}` — with precedence builder > config file > defaults. `OTEL_*` environment variables do not exist on Android, so they are not read: the builder and an optional TOML config file are the configuration surface.

| Field | Default | Notes |
| --- | --- | --- |
| `serviceName` | — (required) | Never hardcoded, never defaulted |
| `serviceVersion` | `null` | Reported as `service.version` |
| `environment` | `null` | Reported as `deployment.environment.name` |
| `endpoint` | `null` | OTLP/HTTP base URL; `null` means console-only |
| `tracesEndpoint` / `logsEndpoint` | `endpoint` | Per-signal endpoints; a signal with its own endpoint exports on its own |
| `bearerToken` | `null` | `Authorization: Bearer …` on every export |
| `headers` | `{}` | Extra headers on every export |
| `timeoutMs` | `10000` | HTTP export request timeout |
| `tlsCaFile` | `null` | Custom CA (PEM path) for a self-signed collector |
| `tlsClientKeyFile` / `tlsClientCertFile` | `null` | mTLS pair; must be set together |
| `sampling` | parent-based always-on | `AlwaysOn`, `AlwaysOff`, `TraceIdRatio(ratio)`, `ParentBased(root)` |
| `samplingRules` | keep 100% of errors | See [Sampling](#sampling) |
| `propagation` | W3C TraceContext + Baggage | Or `B3` (adds B3 single-header) |
| `redactionMode` | `STANDARD` | `OFF`, `STANDARD`, `STRICT` |
| `allowFields` | `{}` | Fields that always pass redaction, in every mode |
| `customRedactor` | `null` | Runs after the built-in redactor; can never un-redact |
| `tracesEnabled` / `logsEnabled` / `metricsEnabled` | `true` | Disable a signal |
| `resourceAttributes` | `{}` | Extra resource attributes; explicit values win |
| `applicationContext` | `null` | Best-effort `app.version` detection; never fails init |
| `batchScheduleDelayMs` / `batchMaxQueueSize` / `batchMaxExportBatchSize` | `5000` / `2048` / `512` | Batch processor settings |
| `serviceInstanceId` | generated UUID | `service.instance.id`; set it for stable identity |
| `onError` | `null` | Called on export/shutdown failure; must not throw |

A TOML config file is the other surface (`ConfigBuilder.fromFile(path)`), mirroring spectro (Rust) `Config::from_file` — a subset of the OTel declarative schema, TOML only:

```toml
[service]
name = "my-service"
version = "1.0.0"

[exporter]
endpoint = "http://localhost:4318"
bearer_token = "${OTEL_TOKEN}"        # ${VAR} and ${VAR:-default}; unset fails, naming the var

[tracer_provider]
sampler = "parentbased_traceidratio"
sampler_arg = 0.25

[redaction]
mode = "standard"
allow_fields = ["user.email"]
```

## Traces

`Spectro.tracer(scope)` gives a `SpectroTracer`: `startSpan(...)` or the `span {}` helper, which makes the span current, marks it OK on success, and on failure records the error (status Error + a real OTel `exception` event with `exception.type` / `exception.message` / `exception.stacktrace` + the `error.type` attribute) and rethrows.

```kotlin
tracer.span("checkout", SpanKind.SERVER) { span ->
    span.setAttribute("http.route", "/checkout")
    span.recordError(e)               // or throw: span{} records and rethrows
}
```

A span whose parent lives in another process starts with `startSpan(..., parentHeaders = headers)` — the trace continues from the incoming `traceparent`.

## Sampling

The default is parent-based always-on: a root span is always sampled, a child follows its parent. `TraceIdRatio(ratio)` is the probability sampler; `jaeger_remote` is rejected, like the Rust side — it needs a collector round-trip the SDK cannot do.

Rule-based sampling (`samplingRules`) layers on top:

- Start-time drop rules — `DropRoute("/healthz")`, `DropSpanName("...")` — win over the inner sampler.
- End-time keep rules — `KeepErrors` (on by default), `KeepSlow(thresholdMs)`, `KeepStatusRange(min, max)` — rescue spans the sampler dropped, by exporting them directly at span end. A span dropped by a drop rule is never rescued; `DropStatusRange` wins over keeps.

The sampler can only see a span at creation, when its status, duration, and response code do not exist yet — so the keep rules are enforced by a span processor at span end. `Guard.diagnostics()` reports `droppedByDropRule` and `rescuedSpans`.

## Propagation

W3C TraceContext + Baggage by default (`traceparent` / `tracestate` + `baggage` headers). `Propagation.B3` adds B3 single-header for legacy hops. The OkHttp interceptor (below) is what makes this real app → server: the Family Hub server already extracts `traceparent`, so a span started in the app continues on the server.

## Logs

`Spectro.logger(scope)` writes to Logcat always, and emits OTel log records when an endpoint is configured. A log inside a span carries its trace and span IDs (`[trace_id=… span_id=…]` in Logcat). Bodies and attributes are scrubbed by the redactor first.

```kotlin
Spectro.logger("sync").info("syncing users", mapOf("route" to "/users"))
```

## Metrics

`guard.metrics()` (or `Spectro.metrics()`): long/double counters, gauges, histograms, and up-down counters, under `meter(name)` scopes or the default scope. Labels are redacted at bind time; negative counter/histogram values are rejected.

```kotlin
val metrics = Spectro.metrics()
metrics.longCounter("requests_total", unit = "1").add(1, mapOf("route" to "/users"))
metrics.longGauge("queue_depth").record(7)
metrics.longHistogram("request_duration_ms", unit = "ms").record(120)
```

**Known gap — OTel Kotlin SDK 0.11.0 has no metric export.** There is no metric reader, no periodic reader, and no OTLP metric exporter in the SDK, and its public `Meter` API has no synchronous counter or histogram factory at all. So in 0.1.0 no metric can leave the process: gauges and up-down counters are recorded in the SDK's storage, counters and histograms are recorded in spectro's own in-process store, and everything is visible in `metrics.snapshot()` and in tests. When the SDK ships a reader, these instruments will export without an API change — the names, units, and descriptions are already the OTel ones. Observable instruments are deliberately omitted in 0.1.0: their callbacks never fire without a metric reader.

## Guard, flush, shutdown

`Guard` owns the SDK instance. `flush()` flushes all three signals and reports the first export error plus diagnostics (`FlushReport(success, firstError, diagnostics)`); `shutdown()` / `close()` flushes then stops the SDK, idempotently. Android has no process shutdown — call `Spectro.autoFlushOnBackground()` once (from `Application.onCreate`) to flush when the app backgrounds, or call `flush()` yourself at a natural boundary.

`Guard.diagnostics()` is the shutdown-diagnostics snapshot: export errors (capped at 100), spans dropped by drop rules, spans rescued by keep rules, attributes redacted. (`droppedByBatchQueue` is always 0 on SDK 0.11.0 — the SDK exposes no batch-queue drop counter.)

## OkHttp interceptor

The Android equivalent of spectro's tower middleware. It adds `traceparent` (and Baggage, and B3 when configured) to every request and creates a client HTTP span for the exchange:

```kotlin
val client = OkHttpClient.Builder()
    .addInterceptor(SpectroOkHttpInterceptor())
    .build()
```

Labels carry the route pattern, never the concrete URL, user IDs, or request bodies — pass a `routeProvider` (e.g. from Retrofit) to map a request to its route pattern (`/users/{id}`); when it returns null no `http.route` is set. The span name is `{method} {route}` when the route is known, else `HTTP {method}`. 5xx sets the span Error. When spectro is not initialized, requests pass through untouched.

## Redaction

Built in, in 0.1.0 — not an add-on. It runs everywhere telemetry leaves the process: span attributes are redacted at span end, log fields and bodies are scrubbed as the record is built, metric labels are redacted at bind time.

Redacted by field name (`Authorization`, `Cookie`, `x-api-key`, `password`, `secret`, `token`, `api_key`, … — matching is case-insensitive and ignores `.` / `_` / `-` differences) and by value shape (emails, JWTs, Bearer tokens, AWS access keys, Luhn-checked card numbers, high-entropy keys, secret prefixes like `sk_live_` / `ghp_` / `github_pat_`, PEM blocks, `data:` URIs). `RedactionMode.STRICT` additionally redacts every string value whose field is not on the allowlist. `RedactionMode.OFF` opts out explicitly.

A custom `Redactor` set on the config runs after the built-in one — custom patterns add to the built-in set; they can never un-redact a built-in secret.

## Testing

`TestTelemetry` is the in-memory harness for downstream tests — no network, no collector:

```kotlin
val telemetry = TestTelemetry.init { serviceName = "test" }
telemetry.tracer("test").span("work") { }
telemetry.flush()
telemetry.spans()            // List<CapturedSpan>
telemetry.logs()             // List<CapturedLog>
telemetry.metricsSnapshot()  // List<MetricPoint>
telemetry.diagnostics()
telemetry.reset()
telemetry.shutdown()
```

57 JVM unit tests cover the library (`just test`); the sample's instrumented test runs the same behaviour on the emulator (`./gradlew :sample:connectedDebugAndroidTest`, locally only).

## Known SDK gaps (OTel Kotlin 0.11.0)

Found by reading the 0.11.0 sources, not by guessing — spectro wraps the SDK, it does not reimplement OTel, so these are the SDK's limits, stated plainly:

- **No metric export** (see [Metrics](#metrics)): no reader, no OTLP metric exporter, no synchronous counter/histogram factories.
- **No `io.opentelemetry.kotlin:core` artifact** — the getting-started docs name one; it 404s on Maven Central. The init path is `implementation` + `exporters-otlp` + `exporters-core`.
- **Custom samplers cannot be written from public API** — the sampling-result implementation is internal, so rule-based sampling uses the SDK's composable samplers plus the span processor for end-time rules.
- **No OTLP compression option; no skip-verify** — `configureTls` covers a custom CA and mTLS only. Deliberate: a local collector with a self-signed certificate gets a CA file, not a bypass.
- **No batch-queue drop counter** — `droppedByBatchQueue` is always 0.
- **Unit-test variant quirk** — AGP resolves KMP dependencies to their `-android` AAR variants on the JVM unit-test classpath, and the SDK's Android clock calls `android.os.SystemClock`, which throws "not mocked" on plain JVM. The library substitutes every `io.opentelemetry.kotlin` module with its `-jvm` artifact for unit tests only (see `library/build.gradle.kts`); the main build and the published POM keep the `-android` variants. Downstream consumers need the same substitution in their own unit-test configurations if their JVM tests touch `TestTelemetry` (or any OTel Kotlin API).
- **Kotlin version for consumers** — the library is built with Kotlin 2.5.0, and a consumer on Kotlin 2.4.20 (AGP 9.5.3 + the Compose plugin 2.4.20, the Family Hub shape) compiles and passes against it: the 2.4.20 compiler reads 2.5.0 metadata. Verified 2026-12-10 with a minimal 2.4.20 consumer (1 test, green). A consumer with no Kotlin plugin configured at all falls back to the compiler Gradle embeds (2.2.0), which cannot read 2.5.0 metadata — every real app configures a Kotlin version, so this only bites a bare project.
- Trace flags on spans are `03` (sampled + random trace ID), not `01` — the SDK marks randomly generated trace IDs with the random bit.

## Publishing

`publishToMavenLocal` lands the AAR + sources + Javadoc jars + POM + `.module` under `tech/auricvex/spectro/spectro-kotlin/0.1.0/`.

Maven Central: the vanniktech 0.37.0 wiring is in place
(`publishToMavenCentral()` in `library/build.gradle.kts`,
`coordinates("tech.auricvex.spectro", "spectro-kotlin", "0.1.0")`,
GPG signing when a key is present) and `.github/workflows/release.yml`
uploads a signed deployment on every `v*` tag. Releases are manual:
the deployment sits in the Central Portal until it is published
there by hand. See `RELEASING.md` for the full setup — namespace
verification, the signing key, the Portal user token, and how to cut
a release. 0.1.0 is LIVE on Maven Central since 2026-12-10
20:08 WIB:

```kotlin
implementation("tech.auricvex.spectro:spectro-kotlin:0.1.0")
```

The verified namespace is the root `tech.auricvex` (DNS TXT on
the `auricvex.tech` apex), which authorizes `tech.auricvex.spectro`
and any future `tech.auricvex.*` group.

## Versioning

Pre-1.0: the milestone is "v1.0" (the spectro v1.0 scope), the version is 0.1.0 — matching spectro (Rust) shipping its v1.0 scope as 0.1.0/0.2.0.
