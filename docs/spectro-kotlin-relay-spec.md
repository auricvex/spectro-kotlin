# spectro-kotlin OTLP relay — specification (client side)

Status: draft for Ade's review. Decided by Ade 2026-12-11: stock exporter
(§5, Q1), relay default batch size 256 (Q4), relay accepts gzip (Q7),
DPoP proof required on every relay request (§10, Q11 — implemented in
0.2.0). The rest is draft until Ade approves it.
Companion spec: `spectro-relay-spec.md` (Rust relay, server side, target spectro 0.3.0).
This spec is the Kotlin client half. It states what spectro-kotlin 0.2.0 must do so
an Android app can send telemetry through the relay without ever holding the
Grafana token.

Target: spectro-kotlin **0.2.0**. Additive-only; 0.1.0 (live on Maven Central
since 2026-12-10) is unaffected. No code in this spec is a placeholder: every
open question is in §13 with a recommendation, and every code claim is traced
in Appendix B.

## 1. Problem

An Android app cannot hold an OTLP credential. Anything shipped inside the
APK can be extracted by anyone who downloads the app, so a Grafana Cloud OTLP
token embedded in the APK is public the moment the app ships — shared by every
install, unrevocable per device, and usable by anyone to write fake telemetry
to the backend. Leaving the OTLP endpoint open (no auth) is worse: anyone on
the internet can flood it. So the app must not talk to the OTLP endpoint at
all. Instead it sends its telemetry to a relay running inside the host
server, authenticated with the per-device access token the app
already holds; the server validates the token, enforces per-device limits, and
forwards the batch to Grafana with the server-side token. The Rust spec
(`spectro-relay-spec.md` §1) covers this in depth; this spec covers only what
the Kotlin library must do to be a correct client of that relay.

## 2. Decisions at a glance

| # | Decision | Why (one line) |
|---|---|---|
| D1 | Relay mode uses the **stock SDK OTLP exporter** (§5) | Decided by Ade 2026-12-11. The relay accepts gzip, so the stock exporter's gzip is fine; its unswitchable retry and swallowed response are accepted v1 trade-offs, not blockers. A custom exporter would own transport code that is easy to get wrong. |
| D2 | Auth is a **`TokenProvider` seam** owned by the app (§4.1) | The library cannot know the app's token flow; the app supplies the current token per request and owns refresh. |
| D3 | Relay mode and direct OTLP mode are **mutually exclusive**, chosen at `init` (§4.3) | One config, one exporter path; a build-time error beats a first-export 401. |
| D4 | The **SDK owns response handling** (§7); the library owns **token supply and batch sizing only** | The stock exporter classifies each HTTP status internally and the library cannot see it — so §7 describes what the SDK does with each code, not behaviour the library implements. |
| D5 | Traces and logs only; **no metrics** in relay v1 (§9) | The relay has no `/v1/metrics`, and OTel Kotlin 0.11.0 cannot export metrics anyway. |
| D6 | **`Authorization: Bearer` plus a fresh `DPoP` proof on every request** (§10) | **DECIDED by Ade 2026-12-11, implemented in 0.2.0.** The relay requires the proof (Rust spec §10 Q11, issue #42): a DPoP-bound token without its proof is a stolen token. `TokenProvider.provideDpopProof(method, url)` supplies it; a missing proof means the batch is 401-dropped, never silently accepted. |

## 3. What the SDK 0.11.0 actually does (evidence)

All findings below were verified against the real 0.11.0 artifacts in the
Gradle cache on the dev VM (`exporters-otlp-jvm-0.11.0.jar`,
`exporters-core-jvm-0.11.0.jar`, `exporters-protobuf-jvm-0.11.0.jar`,
`config-dsl-jvm-0.11.0.jar`) with `javap -p -constants` / `javap -c`. No
`-sources` jars exist in the cache; behaviour is bytecode-verified, not
live-run. Where the bytecode leaves a gap, it is marked UNVERIFIED.

### 3.1 Headers: dynamic per-request supplier is supported

`OtlpHttpExporterConfigDsl` exposes `var headers: suspend () -> Map<String, String>`.
`OtlpClient.sendRequest` invokes that lambda **on every send attempt**,
wrapped in `withTimeoutOrNull(headersTimeoutMs)` where `headersTimeoutMs =
timeoutMs` (10,000 ms by default in spectro). If the supplier times out, the
SDK reports `"OTLP headers provider timed out"` to the `SdkErrorHandler` and
**proceeds with empty headers (fail-open)**. Spectro already uses this shape
(`OtelFactory.kt:151-158`, `212-219`) but with a static-valued lambda. So a
fresh bearer token per request **is possible with the stock exporter**. The
headers lambda is the library's one per-request hook into the stock
exporter — and, per §3.7, the only one: it is invoked before the request is
sent and never sees the response.

### 3.2 Retry: aggressive, fixed, cannot be disabled

Retryable statuses (`OtlpResponseProcessorKt.isRetryableStatus`): **429, 502,
503, 504 only**. Classification (`OtlpResponseProcessor.classify`): 200–299
→ `Success`, or `PartialSuccess` if the parsed body has `rejectedCount > 0`;
retryable → `RetryableError(statusCode, retryAfterMs, errorMessage)`; 400–499
→ `ClientError`; 500–599 → `ServerError`. **401 and 400 are `ClientError` —
never retried.** The retry engine is the internal `TelemetryExporter` worker:
`initialDelayMs = 30000`, `maxAttemptIntervalMs = 600000`, `maxAttempts = 8`,
backoff doubling (`nextBackoffMs = min(nextBackoffMs * 2, maxAttemptIntervalMs)`),
5 export workers, 100 ms max jitter. Waits run 30 s → 60 s → 120 s → 240 s →
480 s → 600 s → 600 s, so **one batch can be retried for ~35 minutes**.
`Retry-After` from 429/503 is parsed and carried on
`RetryableError.retryAfterMs` (exact cap applied to it is UNVERIFIED, likely
`maxAttemptIntervalMs` = 600 s). **No retry knob exists on the public DSL** —
`OtlpHttpExporterConfigDsl` has only `endpoint`, `headers`, `timeoutMs`,
`httpClientEngine`, `httpClient` (plus `configureTls`). `export()` returns
`OperationResultCode` as soon as the batch is queued; the caller never sees
per-attempt failure. The relay contract (§7) wants fail-fast drop semantics
and a 60-second backoff, not a 35-minute retry loop the library cannot see
or stop — but per Ade's decision (§2 D1) that loop is an **accepted v1
trade-off**, not a blocker. What the loop costs in practice: a rate-limited
batch occupies one of the exporter's 5 workers while it retries, and a
duplicate delivery is possible if the relay accepted a batch whose 200 was
lost — OTLP delivery is at-least-once, so duplicates are inherent to the
protocol, not a new failure mode. The relay's per-device limits (§3.3 of the
Rust spec) bound how much damage the retries can do.

### 3.3 gzip: on by default, no switch to turn it off

The default client (`HttpClientInstanceKt.createDefaultHttpClient`) installs
Ktor `HttpTimeout` + `ContentEncoding` with `mode = ContentEncodingConfig.Mode.All`
and `gzip()` + `deflate()`. `HttpClientInstance_jvmKt` sets
`supportsHttpCompression = true`. `OtlpClient.sendRequest` additionally calls
Ktor `compress("gzip")` per request when compression is supported. There is
**no compression option anywhere** in the DSL or `OtlpClient` — matching the
existing note in `OtelFactory.kt:47-50` ("The OTLP exporter has no compression
option") and `README.md:204`. The relay **accepts** `Content-Encoding: gzip`
in v1 (Rust spec §10 Q5 flipped by Ade's decision 2026-12-11; the relay
decompresses with the same 1 MiB cap applied to the decompressed size), so
the stock exporter's gzip is no longer a problem — it is the expected wire
format. Escape hatch (not needed in v1): a supplied custom
`httpClient` is used verbatim with no plugins added, so it should avoid gzip;
supplying only a custom `httpClientEngine` does **not** (the SDK still builds
its default plugin-equipped client around it). Whether `compress("gzip")` is a
no-op with a plugin-less custom client is UNVERIFIED (inferred from Ktor docs,
not runtime-verified).

> **Conflict with the Rust spec, resolved.** Rust spec §10 Q5 originally
> stated "The Kotlin exporter sends uncompressed protobuf by default, so
> nothing needs it today." That is **incorrect** for the stock SDK 0.11.0
> exporter, verified from bytecode as above. The resolution, decided by Ade
> 2026-12-11, is on the Rust side: the relay accepts gzip in v1 (Q5 flipped,
> decompressed size capped at the same 1 MiB). The Kotlin side changes
> nothing for gzip — the stock exporter gzips, the relay decompresses.

### 3.4 Response: swallowed; endpoint path is base URL + `/v1/<signal>`

`SpanExporter.export()` returns only `OperationResultCode` (queued /
delivered-or-dropped). `OtlpResponse` — including
`PartialSuccess{rejectedCount, errorMessage}` and
`RetryableError{retryAfterMs, errorMessage}` — never leaves the exporter; the
`TelemetryExporter` consumes it internally. Whether `partial_success`
rejections are reported anywhere (e.g. `SdkErrorHandler`) was checked in
§3.7: `onExportComplete`'s bytecode contains no error-handler call, so
there is no reporting path for them — treat rejected spans as silently
dropped under the stock exporter. The relay contract would like the client
to observe `partial_success` (§7), but the stock exporter cannot implement
it — per §2 D1 that invisibility is an accepted v1 trade-off: a
partially-dropped batch looks fully accepted to the client, and the
server-side `RelayStats` are the only record of the dropped spans.
Endpoint: `OtlpEndpoint` paths are the strings `"v1/traces"` / `"v1/logs"`;
`OtlpClient.sendRequest` builds `baseUrl + ("/" if needed) + endpoint.path`.
Default endpoint is `http://localhost:4318`. A custom path is impossible via
the DSL — `https://relay.example.com/ingest` becomes
`https://relay.example.com/ingest/v1/traces` — which happens to match the
relay exactly (it serves `/v1/traces` and `/v1/logs` under the configured base
URL). An endpoint already ending in `/v1/traces` would double-append (follows
from the concatenation logic; not runtime-tested).

### 3.5 Batch processor defaults and the relay limits

From `BatchTelemetryDefaults` and the `batchSpanProcessor` /
`batchLogRecordProcessor$default` bytecode: max queue size **2048**, schedule
delay **5,000 ms (spans) / 1,000 ms (logs)**, max export batch size **512**,
exporter timeout **30,000 ms**, force-flush / shutdown timeout **5,000 ms**
each. Spectro's own defaults match the SDK exactly (`Config.kt:411-414`:
schedule 5,000 ms, queue 2,048, batch 512; `timeoutMs` 10,000 ms). Against the
relay limits (Rust spec §3.3): **512 items/request < 2,000 ✓**. But there is
**no byte-size cap** — a 512-span batch of attribute-heavy spans can exceed
the relay's 1 MiB body limit, and the SDK will not split it; the relay would
reject it (413 → `ClientError`, dropped, no retry). Relay mode therefore
lowers the default max export batch size to 256 (§8.1). There is no
byte-chunking step: the stock exporter sends the whole batch in one POST, so
a 256-span batch of unusually large spans can still exceed 1 MiB and be
dropped with a 413 — that residual is accepted (§8.1).

### 3.6 HTTP client under the hood

The OTLP exporter uses **Ktor `HttpClient` 3.2.3**
(`exporters-otlp-jvm-0.11.0.pom`: `ktor-client-core-jvm`,
`ktor-client-encoding-jvm`, `ktor-client-okhttp-jvm`, all 3.2.3). Default
engine on JVM/Android is the **Ktor OkHttp engine**
(`HttpClientInstance_jvmKt`: `httpEngineFactory = OkHttp.INSTANCE`).
Replaceable via the DSL's `httpClientEngine: HttpClientEngine` and
`httpClient: HttpClient`; a supplied `HttpClient` is used verbatim, a supplied
engine gets the SDK's default client built around it via the shared
`HttpClientRegistry` lease. Version wrinkle: `ktor-client-okhttp-jvm-3.2.3.pom`
declares OkHttp **4.12.0**, while spectro pins OkHttp **5.0.0**
(`gradle/libs.versions.toml:34`, `library/build.gradle.kts:124`
`api(libs.okhttp)`), so the stock exporter runs Ktor's engine on OkHttp 5.x;
no incompatibility is visible in-repo and CI is green, but spectro's tests
never drive the real OTLP exporter over HTTP (test mode uses in-memory
exporters; the MockWebServer tests cover only `SpectroOkHttpInterceptor`).
Relay mode uses the stock exporter's default Ktor client as-is: no custom
`httpClient`, no custom engine. The SDK's protobuf builders
(`ExportTracesServiceRequestCreatorKt.toProtobufByteArray` etc.) are **not**
needed by the library in relay mode — the stock exporter serializes
internally — so their stability / `@ExperimentalApi` markers are no longer a
build gate and are dropped from §11.4.

### 3.7 What the library can and cannot observe or control (verified 2026-12-11)

This subsection settles the 401-stop question (§13 Q3) from bytecode, so no
mechanism is specced that the SDK cannot do. Verified against the same
0.11.0 artifacts (`exporters-otlp-jvm-0.11.0.jar`,
`exporters-core-jvm-0.11.0.jar`, `error-handling-jvm-0.11.0.jar`,
`sdk-api-jvm-0.11.0.jar`) with `javap -p` / `javap -c`.

- **`export()` returns success on queueing, before any HTTP.** 
  `TelemetryExporter.export()` enqueues the batch (`Channel.trySend`) and
  returns `OperationResultCode.Success` immediately; the HTTP round trip
  happens later on the exporter's worker. The batch processor — and any
  wrapper around the exporter — therefore never learns the HTTP outcome
  from `export()`.
- **A 401 leaves no signal anywhere.** `TelemetryExporter.onExportComplete`
  only removes the finished entry from the queue; its bytecode contains no
  error-handler call. A `ClientError` (401/403/400/413/415) ends there and
  is silently dropped. The `OtlpResponse` never leaves the exporter.
- **The error handler cannot see a 401 either.** `SdkErrorHandler` has one
  method, `onError(SdkError)`, and `SdkError` carries only a message
  `String` and a severity — no status code, no structured fields. The
  handler is invoked from `TelemetryExporter` only via
  `guardOrDefaultSuspend(..., "OTLP export failed", ...)` wrapping the
  export action, i.e. only when the export action itself **throws**
  (transport exception, encoding failure) — never for a classified HTTP
  error response. Even the one failure class the handler does see arrives
  as a bare message string, not a code the library could switch on.
- **There is no pause / disable / stop API.** `BatchSpanProcessorImpl`
  (and `BatchLogRecordProcessorImpl`) expose only `onEnd`, `forceFlush`,
  and `shutdown` — no pause, no disable, no way to skip the next export.
  `shutdown()` ends all telemetry for that provider, not just relay mode.
- **The headers supplier cannot see the response.** It is invoked before
  the request is sent (§3.1); it receives no status, and it runs again on
  every retry attempt — which is useful (a retried batch can pick up a
  rotated token) but gives the library no 401 signal.
- **Supplier throw: UNVERIFIED.** If the headers lambda throws a
  non-timeout exception, `withTimeoutOrNull` does not catch it (it only
  swallows `TimeoutCancellationException`); the exception propagates out
  of `sendRequest` into the export action, where the
  `guardOrDefaultSuspend("OTLP export failed")` path presumably reports it
  — whether the worker then retries or drops that batch was not
  established from bytecode. The library therefore **never lets the
  supplier throw**: the headers lambda catches everything from
  `TokenProvider` and returns an empty map (§5.2). Build gate (§11.4)
  covers the throw path with a live test.
- **Content-Type confirmed.** `OtlpClient` sends
  `Content-Type: application/x-protobuf` (string constant in the class).

**Consequence.** With the stock exporter the library cannot detect a 401,
cannot stop sending after one, and cannot run a probe timer (it could never
tell whether a probe succeeded). §6.3's stopped state, the probe timer,
`authProbeIntervalMs`, and the `forceRefresh` parameter are all deleted as
unimplementable. The honest fallback is §6.3 as rewritten: each batch is
sent once with the current token; a bad token is a `ClientError`, dropped,
no retry; recovery is automatic when the app's token flow rotates the
token.

## 4. Public API

All new public declarations follow the repo's strict explicit API mode
(`kotlin { explicitApi() }` in the build-logic convention plugin): explicit
`public` visibility and explicit return types, or the build fails. No OTel
type may appear in a public signature — the repo invariant
(`library/build.gradle.kts:110-113`) is that the public API exposes no OTel
types, and relay mode keeps it: `TokenProvider` deals only in `String?`,
`RelayConfig` only in `String`/`Int`/the provider.

### 4.1 `TokenProvider`: the auth seam

```kotlin
public fun interface TokenProvider {
    /**
     * Returns the current device access token, or null when no
     * token is available (e.g. the user is logged out). Called once per
     * export attempt by the SDK's headers supplier (§3.1, §5.2). Must
     * complete quickly (see timeout below); must never return a refresh
     * token or any long-lived credential. Refresh is the app's job: the
     * app rotates its token on its own schedule, and the next export
     * attempt picks the new token up automatically. There is no
     * force-refresh call: the library cannot see a 401 (§3.7), so it has
     * no trigger to ask for one.
     */
    public suspend fun provideToken(): String?

    /**
     * Returns a fresh DPoP proof (RFC 9449) for the request being
     * made, or null when no proof can be produced. Called once per
     * export attempt, after `provideToken`, only when a token was
     * returned. `method` is always `"POST"`; `url` is the exact URL
     * the batch is being sent to (`<baseUrl>/v1/traces` or
     * `<baseUrl>/v1/logs`, no query string), so it can be used as
     * the proof's `htu` claim verbatim and `method` as its `htm`
     * claim. The proof must be fresh per call: the relay rejects a
     * replayed proof. Default returns null — a seam default, not a
     * fallback: with it every batch is sent with `Authorization`
     * only and rejected by the relay with 401 (see below).
     */
    public suspend fun provideDpopProof(method: String, url: String): String? = null
}
```

Design decisions, each deliberate:

- **`suspend`, not sync.** It matches the SDK's own headers-lambda shape
  (`suspend () -> Map<String, String>`, §3.1) and lets the provider read
  token storage (DataStore, encrypted storage) without blocking a thread.
  The app's token flow is suspending in practice; a sync interface would
  force the app to block or cache unsafely.
- **`fun interface` (SAM).** The app passes a lambda; no subclassing ceremony.
  `TokenProvider { tokenRepository.currentToken() }` — that lambda form
  implements `provideToken()` only and inherits the default
  `provideDpopProof()` returning null. An app that needs relay mode
  against a DPoP-requiring relay must override the proof as well, with an
  `object : TokenProvider` implementing both methods; the README's relay
  section shows that form.
- **One defaulted method, not a second abstract one.** Adding a second
  abstract method would end the SAM interface (a `fun interface` has
  exactly one abstract member) and break every existing `TokenProvider`
  lambda. The default returns null, which keeps source compatibility —
  but it is a seam default, not a fallback: with it, every batch is sent
  with `Authorization` only and rejected by the relay with 401. The
  relay, not the seam, enforces DPoP; the failure is visible in the
  proof diagnostics (`dpopProofNulls`, §4.4) and in the server-side
  relay stats, never as accepted telemetry. The KDoc and the README say
  this in plain language so the default is never mistaken for "DPoP
  optional".
- **Proof only when a token exists.** The headers lambda (§5.2) asks for
  a proof only after `provideToken()` returned non-null. A proof without
  a token is useless — the relay would reject the batch either way — so
  no signing work is spent while logged out, and `dpopProofCalls` counts
  only attempts that could have carried a proof.
- **The 5-second bound is shared by token + proof.** One `withTimeout`
  wraps both calls (§5.2): the proof is normally a fast local signing
  operation, and the shared budget preserves the existing invariant that
  the provider can never eat the export timeout. A timeout is attributed
  to whichever call was in flight, so the diagnostics distinguish a slow
  token store from a slow signer.
- **The seam matches what the app can sign.** Verified against the
  the host server's DPoP validator source:
  a proof is a JWT with `typ: dpop+jwt`, `alg: ES256`, and claims `htm`
  (HTTP method) and `htu` (URL, no query/fragment), verified against the
  request being made. The provider receives exactly those two inputs —
  method and the exact request URL — so the app can sign a proof with
  `htm` = method and `htu` = url verbatim. The library generates no
  proofs, holds no key, and invents no proof format.
- **One method, no `forceRefresh` parameter.** The earlier draft had
  `provideToken(forceRefresh: Boolean)` for a 401 re-auth call. That call
  cannot exist: with the stock exporter the library never learns a 401
  happened (§3.7), so there is no trigger for it, and a parameter no caller
  can meaningfully set would be dead API. Refresh is entirely the app's
  schedule; the library asks for the current token on every attempt.
- **Nullable return — and what `null` means now.** `null` means "no token
  right now". With the stock exporter the library **cannot** drop the batch
  locally without sending: the headers lambda can only return a map, and
  the exporter always sends. So `null` produces an empty headers map, the
  request goes out unauthenticated, the relay answers 401, and the SDK
  drops the batch as a `ClientError` with no retry (§6.3). That costs one
  wasted round trip per scheduled batch while logged out — bounded, silent,
  and self-healing the moment the app has a token again. If the app wants
  zero relay traffic while logged out, it can call `Spectro.shutdown()`; the
  library does not invent a pause API the SDK cannot honour (§3.7).
- **Provider call timeout: 5,000 ms.** The headers lambda wraps the call
  in `withTimeout(5_000)` and catches everything (§5.2); a timeout is
  treated exactly like a `null` return (empty headers → unauthenticated
  send → 401 drop). Rationale: app code must never be able to stall the
  batch-processor worker thread past the export timeout (`timeoutMs`,
  default 10,000 ms, `Config.kt:411`). 5,000 ms leaves the other half of
  the budget for the HTTP round trip. Note the consequence is different
  from the earlier draft: the timeout does not prevent the request, it only
  bounds the provider — the request still goes out without a token.
- **The provider is never given the refresh token, and the relay never sees
  one** (Rust spec §7: "The token is refreshed by the app's normal token
  flow; the relay never sees a refresh"). The provider returns access tokens
  only.
- **The provider must never throw.** The headers lambda catches all
  exceptions from `provideToken()` — except `CancellationException`,
  which is rethrown (§5.2) — and returns an empty map: a throwing provider
  must degrade to an unauthenticated send (401, dropped), never to an
  uncaught exception in the SDK worker, whose retry behaviour on a thrown
  export action is UNVERIFIED (§3.7).
- **No token is ever logged.** Neither the headers lambda nor the provider
  wrapper may log a token value, a token prefix, or a token length. Tests
  assert on the `Authorization` header value at a MockWebServer, never in
  logs.

### 4.2 `RelayConfig`: relay mode configuration

```kotlin
public class RelayConfig internal constructor(
    public val baseUrl: String,
    public val tokenProvider: TokenProvider,
    public val maxExportBatchSize: Int,
) {
    public companion object {
        public const val DEFAULT_MAX_EXPORT_BATCH_SIZE: Int = 256
    }
}
```

Set from `ConfigBuilder` via a DSL block (the builder pattern matches the
existing `spectroConfig { }` style; the `RelayConfig` constructor is
`internal` like `SpectroConfig`'s, `Config.kt:27`):

```kotlin
public class ConfigBuilder {
    // ... existing fields ...
    public fun relay(block: RelayConfigBuilder.() -> Unit) // sets relay config
}

public class RelayConfigBuilder {
    public var baseUrl: String? = null
    public var tokenProvider: TokenProvider? = null
    public var maxExportBatchSize: Int = RelayConfig.DEFAULT_MAX_EXPORT_BATCH_SIZE
    internal fun build(): RelayConfig // throws SpectroError.InvalidConfig on bad input
}
```

Fields:

- **`baseUrl`** (required): the relay host, e.g.
  `https://relay.example.com`. The exporter appends `/v1/traces` and
  `/v1/logs` itself (§5.3). `build()` rejects a base URL that already ends
  in `/v1/traces` or `/v1/logs` — the stock SDK's double-append behaviour
  (§3.4) is exactly the bug this guard prevents.
- **`tokenProvider`** (required): the §4.1 seam. There is no relay mode
  without it; a relay config without a provider is a build-time error, not
  a runtime 401.
- **`maxExportBatchSize`** (default **256**): the per-request span/log count
  cap in relay mode. Rationale: 512 (the direct-mode default) fits the
  relay's 2,000-item cap but not its 1 MiB body cap (§3.5); 256 gives roughly
  4 KiB of headroom per span on average. There is no byte chunking in relay
  mode — the stock exporter sends the whole batch in one POST — so the count
  cap is the only client-side size control, and a 256-span batch of unusually
  large spans can still exceed 1 MiB and be dropped with a 413 (§8.1). Must
  be in `1..2000` (the relay count cap); `build()` rejects anything outside
  it.

`SpectroConfig` gains one field: `public val relay: RelayConfig?` (`null` =
direct mode). The TOML config file gains one section, `[relay]`, with one key,
`base_url` (`ConfigFile.kt` schema: unknown sections are rejected, so the
section must be added to `checkSections`). The token provider is **always
code-supplied and never file-settable** — a callback cannot come from a file,
and a file must never be a place where a token or a token source is named.
Builder precedence is unchanged (builder > file > defaults, `Config.kt:20-21`).

### 4.3 Mode selection and validation

Relay mode is selected iff `relay != null`. `ConfigBuilder.build()` enforces
mutual exclusivity and fails fast at `init` time:

- Relay set **and** any of `endpoint`, `tracesEndpoint`, `logsEndpoint`,
  `bearerToken` set (builder or file) → `SpectroError.InvalidConfig`
  ("relay mode conflicts with direct OTLP endpoint/bearerToken"). Rationale:
  a config that names both modes is a bug, and the first export's 401 is a
  worse place to discover it than `init`.
- Relay set with `baseUrl` blank, unparseable, or without a host →
  `InvalidConfig`. `http` is allowed (tests run against MockWebServer);
  production deployments must use `https` — documented, not enforced,
  same as direct mode.
- Relay set with `maxExportBatchSize` outside `1..2000` → `InvalidConfig`.
- Direct mode is byte-for-byte unchanged: same config validation as today
  (`Config.kt:293-386`), same exporter construction, same behaviour. Relay
  mode must not change any direct-mode code path except the branch in
  `OtelFactory.buildSdk` that chooses the exporter (§5.1).

`tracesEnabled` / `logsEnabled` keep their existing meaning in relay mode:
a disabled signal is not exported (and needs no relay scope). `metricsEnabled`
is ignored in relay mode exactly as it is in direct mode — metrics are
recorded in-process and never exported (§9). The relay's scope check
(`telemetry:traces` / `telemetry:logs`, Rust spec §4 step 5) is server-side;
the client does not send scope information and must not try to.

### 4.4 Errors and diagnostics

- Configuration errors use the existing `SpectroError.InvalidConfig` — no new
  error type for config. This keeps the `SpectroError` sealed hierarchy
  untouched for the config path.
- There is **no per-request export error type in relay mode.** The earlier
  draft had a `SpectroError.RelayExportFailed(statusCode, reason)` subtype,
  delivered via `onError` once per dropped batch. That subtype is deleted:
  with the stock exporter the library never learns a batch's HTTP status
  (§3.7), so there is no status code to put in it and no moment at which to
  deliver it. Inventing one would be a lie about what the library observes.
- Diagnostics in relay mode are limited to what the library actually owns:
  **token- and proof-supply counters**, recorded by the headers lambda
  (§5.2) and surfaced by `Guard.diagnostics()` — provider calls, `null`
  returns, provider timeouts, provider throws, counted separately for the
  token (`tokenProviderCalls/Nulls/Timeouts/Throws`) and the proof
  (`dpopProofCalls/Nulls/Timeouts/Throws`), all counted, never with a
  token or proof value. No counters exist for requests sent, batches
  accepted, batches dropped by status, or `partial_success` rejections:
  the stock exporter gives the library none of those numbers. The one other failure class the
  library can see is a transport exception in the export action, which the
  SDK reports through the existing error-handler path as `OTLP export
  failed` (§3.7) — a bare message with no status code, counted as an export
  error by the existing path and visible to `Guard.flush()`'s `firstError`
  (`Guard.kt:90-115`) exactly as transport failures are in direct mode
  today. A relay that answers 401/429/413 is **silent** on the client: no
  `onError`, no diagnostic, no log. The server-side `RelayStats` are the
  only record of those outcomes — that silence is the price of the stock
  exporter, accepted in §2 D1, and the README's relay section must say so
  in plain language rather than implying the client reports relay errors.

## 5. Exporter design (the decision: stock exporter)

**Decision (Ade, 2026-12-11): use the stock SDK OTLP exporter.** The earlier
draft recommended a thin custom exporter because the stock exporter gzips
every request, retries aggressively with no off-switch, and swallows the
HTTP status. The decision flips the resolution: the relay accepts gzip in
v1 (§3.3), so gzip is no longer a blocker, and the retry loop and response
invisibility are accepted as v1 trade-offs (§3.2, §3.4, §3.7) rather than
reasons to own transport code. A custom exporter is easy to get wrong —
protobuf encoding, batching, backoff, and connection handling would all be
ours to maintain — and the stock exporter is the code the SDK authors test
against real OTLP backends. If a later SDK ships a retry switch and response
visibility, relay mode gains them for free; until then the trade-offs in §7
stand. Relay mode therefore contains **no exporter implementation of its
own**: it configures the stock exporter differently (endpoint, headers,
batch size) and nothing else.

### 5.1 Wiring

In `OtelFactory.buildSdk` (`OtelFactory.kt:63-130`), when `config.relay !=
null`, the traces and logs processors are built with the stock exporters
exactly as in direct mode, with three differences:

- Traces: `otlpHttpSpanExporter { endpoint = relay.baseUrl; headers =
  <relay headers lambda, §5.2>; timeoutMs = config.timeoutMs }`, wrapped in
  `batchSpanProcessor(..., maxExportBatchSize = relay.maxExportBatchSize)`
  and the existing `SpectroSpanProcessor` exactly as today
  (`OtelFactory.kt:156-188`). Logs: `otlpHttpLogRecordExporter` the same way
  (`OtelFactory.kt:218-228`). No new exporter class, no `internal`
  `RelaySpanExporter` / `RelayLogRecordExporter`.
- The endpoint is the relay base URL. The SDK appends `/v1/traces` /
  `/v1/logs` itself (§3.4); the §4.2 guard rejecting a base URL that already
  ends in `/v1/traces` or `/v1/logs` prevents the double-append. The base
  URL is stored without a trailing slash at build time.
- TLS: relay mode uses the existing `configureTlsIfNeeded` path
  (`OtelFactory.kt:235-243`) exactly as direct mode does when `tlsCaFile`
  or `tlsClientKeyFile` is set. There is no skip-verify option, in either
  mode.
- No `SpectroOkHttpInterceptor` is involved in relay traffic. Export
  requests are made by the SDK's own Ktor client (§3.6), not by app OkHttp,
  so the interceptor — which creates a CLIENT span per wrapped request —
  never sees them and no feedback loop arises. Relay-bound requests carry
  no `traceparent` of their own; the trace context they carry is inside the
  exported spans, which is the correct layer.
- The `resource` in each serialized request is the SDK-built resource
  (service name, version, environment, `service.instance.id`, caller
  resource attributes) — the relay stamps `device.id` server-side and drops
  client-claimed `device.id` (Rust spec §4 step 9), so the client must
  **not** set a `device.id` resource attribute. `service.name` and
  `service.instance.id` are untouched by the relay and stay client-set, as
  today.

### 5.2 The headers lambda (the library's only per-request hook)

Both exporters get the same headers lambda. It is the whole of the
library's relay-mode transport code:

```kotlin
// endpointUrl is "<baseUrl>/v1/traces" or "<baseUrl>/v1/logs", fixed
// per exporter at wiring time (§5.1); the method is always "POST".
headers = relayHeaders(relay, diagnostics, endpointUrl)

// Inside relayHeaders:
var token: String? = null
var proof: String? = null
var proofPhase = false
try {
    withTimeout(5_000) { // one shared budget for token + proof (§4.1)
        token = relay.tokenProvider.provideToken()
        if (token == null) {
            diagnostics.countTokenProviderNull()
        } else {
            diagnostics.countDpopProofCall()
            proofPhase = true
            proof = relay.tokenProvider.provideDpopProof("POST", endpointUrl)
            if (proof == null) {
                diagnostics.countDpopProofNull()
            }
        }
    }
} catch (_: TimeoutCancellationException) {
    // Counted against whichever call was in flight.
    if (proofPhase) diagnostics.countDpopProofTimeout() else diagnostics.countTokenProviderTimeout()
    if (proofPhase) proof = null else token = null
} catch (e: CancellationException) {
    throw e // never swallow cancellation
} catch (_: Exception) {
    if (proofPhase) diagnostics.countDpopProofThrow() else diagnostics.countTokenProviderThrow()
    if (proofPhase) proof = null else token = null
}
// Token- and proof-supply diagnostics (§4.4) are counted here, on this path only.
buildMap {
    token?.let { put("Authorization", "Bearer $it") }
    proof?.let { put("DPoP", it) }
}
```

Rules for the lambda:

- It runs on the SDK exporter's worker thread, under the 5,000 ms timeout
  shared by the token and the proof (§4.1). It must never throw except by
  rethrowing `CancellationException`: every other exception from the
  provider is caught here, because a throwing supplier has UNVERIFIED
  retry behaviour in the SDK worker (§3.7). A caught exception degrades
  to a send without the missing credential, exactly like a `null`
  return — a token throw means no headers at all, a proof throw means
  `Authorization` only.
- It is invoked **on every send attempt, including retries** (§3.1). A
  batch retried after a 429 therefore re-asks the provider and can pick up
  a rotated token and a new proof — the one useful side effect of the SDK's
  retry loop. The proof is fresh per attempt by construction: the lambda
  calls the provider again rather than caching a proof.
- It returns `Authorization: Bearer <token>` when a token exists, plus a
  `DPoP: <proof>` header when a proof exists; no headers for a missing
  credential. No other header is added by the library.
  `Content-Type: application/x-protobuf` and `Content-Encoding: gzip`
  are set by the SDK itself (§3.3, §3.7).
- A missing proof is never worked around: the request goes out with
  `Authorization` only and the relay rejects it with 401 (§6.3). There
  is no retry without a proof, no stripping DPoP as a strategy, and no
  way to hold the batch back — the lambda can only return a map, and
  the exporter always sends.
- It must never log a token or proof value, prefix, or length (§4.1).

### 5.3 What the stock exporter sends (no library code involved)

Per export attempt, per signal, the stock exporter POSTs the batch to
`baseUrl + "/v1/traces"` or `baseUrl + "/v1/logs"` with
`Content-Type: application/x-protobuf`, `Content-Encoding: gzip`, and the
headers from §5.2. Serialization, batching, retry, and response
classification are all the SDK's (§3.2–§3.5). The library does not
chunk by bytes: the SDK caps batches by count (`maxExportBatchSize`, 256
in relay mode) and sends the whole batch in one POST. A batch that exceeds
the relay's 1 MiB body cap is answered 413 and dropped as a `ClientError`
with no retry (§7) — the residual risk accepted in §8.1.

There is no byte-chunking step, no per-chunk response handling, and no
backoff / stopped-state machine in the library: §6.2–§6.3 of the earlier
draft are deleted with the custom exporter, and §6–§7 as rewritten describe
what the SDK does, not what the library implements.

## 6. Request flow (per export attempt)

The library implements none of these steps except step 1. Steps 2–5 are
the SDK's, described here so the reader knows what actually happens to a
batch. There is no backoff state, no stopped state, and no per-chunk
handling anywhere in the library — the earlier draft's §6.2–§6.3 state
machine is deleted with the custom exporter.

1. **Token.** The SDK invokes the headers lambda (§5.2) on the export
   attempt. The lambda asks `TokenProvider.provideToken()` under the
   5,000 ms timeout and returns `Authorization: Bearer <token>` or an
   empty map. The token-supply diagnostics (§4.4) are counted here.
2. **Send.** The SDK POSTs the gzipped protobuf batch to `baseUrl +
   /v1/traces` or `/v1/logs` (§5.3). `export()` has already returned
   `Success` to the batch processor at queue time (§3.7) — the processor
   considers the batch delivered the moment it is queued, whatever the
   HTTP outcome turns out to be.
3. **Classify.** The SDK classifies the HTTP status internally
   (`OtlpResponseProcessor.classify`, §3.2): 200–299 → Success (or
   PartialSuccess if the body carries `rejectedCount > 0`); 429/502/503/504
   → RetryableError; 400–499 → ClientError; 500–599 → ServerError. The
   classification never leaves the exporter.
4. **Retry or drop.** A RetryableError is retried by the SDK worker on its
   own schedule (§6.2). Any other outcome ends the batch: Success /
   PartialSuccess / ClientError / ServerError are all terminal, and the
   batch is dropped from the worker queue with no further action.
5. **Record.** Nothing is recorded per batch except the token-supply
   counters from step 1 and, for a thrown export action, the existing
   transport-error path (§4.4). There are no per-status diagnostics.

### 6.1 The 200 path and `partial_success`

On HTTP 200 the SDK treats the batch as delivered. If the body carries
`partial_success` (the relay sets it only when its sampling dropped spans;
`rejected_log_records` is always 0 in v1 — Rust spec §4 step 14), the
library **cannot see it**: `OtlpResponse.PartialSuccess` never leaves the
exporter (§3.4), and no counter, callback, or log records the rejected
count. A partially-dropped batch therefore looks exactly like a fully
accepted batch to the client. That is the accepted trade-off (§2 D1): the
only record of relay-dropped spans is the server-side `RelayStats`. The
relay's response reflects the relay's decisions only (Rust spec §4 step
14) — the upstream's `partial_success` is never visible here — but neither
is the relay's, from the client side. Do not spec, build, or test any
client-side handling of `partial_success` in v1.

### 6.2 The 429 / 502 / 503 / 504 path (SDK retry, not client backoff)

On a retryable status the SDK worker retries the same batch: up to 8
attempts, waits 30 s → 60 s → 120 s → 240 s → 480 s → 600 s → 600 s
(~35 minutes worst case, §3.2). `Retry-After` from a 429/503 is parsed and
carried on `RetryableError.retryAfterMs` (exact cap applied to it is
UNVERIFIED, likely 600 s). The headers lambda runs again on every retry
attempt (§5.2), so a retried batch can pick up a rotated token and a
fresh proof. The batch is **not** dropped on a 429 — it is retried, and
the client cannot shorten
the wait, cannot enforce the relay's 60-second `Retry-After`, and cannot
tell a rate-limit 429 from a count-cap 429 (Rust spec §4 step 8, decoded
count over 2,000 — same retry treatment, no `Retry-After` header per the
Rust spec). While one batch is retrying it occupies one of the exporter's
5 workers; other batches continue on the remaining workers. A 502 or 503
is retried exactly like a 429 — the SDK does not distinguish them, and
neither can the library. There is no client-side backoff deadline and no
"send nothing until" window: "back off and resume" in the Rust spec §7
means, for this client, whatever the SDK's retry schedule does.

### 6.3 The 401/403 path (no handling — the honest fallback)

On HTTP 401 or 403 the SDK classifies `ClientError` and drops the batch:
no retry, no re-authentication, no signal to the library (§3.7). A 401
covers a missing, expired, or revoked token — and a missing or invalid
DPoP proof, which the relay treats exactly like a bad token (Rust spec
§7, §10 Q11). A batch whose proof is missing therefore costs one round
trip and is dropped, identically to a bad token, and recovery is the same:
a fresh proof on the next attempt. The library therefore implements
**no 401 handling at all**:

- There is no re-authenticate-once-and-retry step: the library never learns
  a 401 happened, so it has no trigger to call the provider again — and
  the next scheduled batch asks the provider for the current token anyway.
- There is no stopped state: the library cannot enter one, because it
  cannot detect the condition that would enter it. Every scheduled batch
  is sent once with the current token, whatever the previous batch's
  outcome was.
- There is no probe timer: the library could never tell whether a probe
  succeeded (§3.7), so a probe would be a request whose outcome is
  unknowable — pointless. `authProbeIntervalMs` is deleted (§4.2).
- Recovery is **automatic**: when the app's token flow rotates the token,
  the next batch carries the new token and succeeds. No library state, no
  app action, no resume call.

Cost of a persistent 401: one HTTP round trip per scheduled batch per
signal (at most ~12/min each at the default 5 s schedule), each answered
401 and dropped. The relay rejects at authentication (Rust spec §4 step 4),
**before** the rate-limit quota check (step 6), so a 401 costs no quota.
Server work per attempt is bounded to reading the capped body and checking
the token. Nothing is surfaced to the user (no toast, no notification, no
exception — telemetry is invisible by design), and nothing is surfaced to
the app either: a persistent 401 is visible only as absent telemetry in
Grafana and as auth rejections in the server-side `RelayStats`. A 401 and a
403 behave identically on the client — the distinction (bad token vs
revoked device) is server-side knowledge. The 5xx rule from the earlier
draft is moot: there is no re-authentication step for any status to
wrongly trigger on.

## 7. Response-code handling (exact table)

This table describes what the **SDK** does with each code the relay
returns (Rust spec §4 step 14 and §7). It is a description of SDK
behaviour, not a behaviour the library implements — the library cannot see
any of these codes (§3.7). "Client sees" says what, if anything, is
observable from library or app code. Every row is normative in the sense
that the build's tests (§11) assert the observable column, not the SDK's
internal classification.

| Code | Meaning (relay) | SDK does | Client sees |
|---|---|---|---|
| 200 | Accepted; may carry `partial_success` | Success (or PartialSuccess if `rejectedCount > 0`); batch done | Nothing. A partially-dropped batch looks fully accepted; no counter, no callback (§6.1) |
| 429 | Rate limit or count cap | RetryableError → retries up to 8 attempts, 30 s → 600 s doubling; `Retry-After` parsed (cap UNVERIFIED) (§6.2) | Nothing per attempt. The batch is retried, not dropped; the 60 s relay backoff is not enforced |
| 401 | Token missing / malformed / invalid / expired — or DPoP proof missing / invalid | ClientError → batch dropped, no retry | Nothing. No re-auth trigger, no stop (§6.3). A missing proof is counted in `dpopProofNulls/Timeouts/Throws` only |
| 403 | Revoked / killed device, or missing scope | ClientError → batch dropped, no retry | Nothing. Same as 401 |
| 502 | Upstream failure after relay retries | RetryableError → retried like 429 | Nothing |
| 503 | Auth backend failed (relay) or upstream unavailable | RetryableError → retried like 429 | Nothing |
| 504 | Upstream timeout | RetryableError → retried like 429 | Nothing |
| 400 | Bad encoding, decode failure | ClientError → batch dropped, no retry | Nothing. No `onError`, no log from the library — a client bug is silent (§4.4) |
| 413 | Body over 1 MiB | ClientError → batch dropped, no retry | Nothing. Same silence as 400 |
| 415 | Wrong `Content-Type` | ClientError → batch dropped, no retry | Nothing |
| 404 | Unknown path | ClientError → batch dropped, no retry | Nothing. A wrong base URL is visible only as absent telemetry |
| 405 | Non-POST method | ClientError → batch dropped, no retry | Nothing. Cannot occur from the stock exporter (it only POSTs) |
| (none) | Network failure / call timeout | Export action throws → reported to the error handler as `OTLP export failed` (§3.7); retry behaviour on a thrown action is UNVERIFIED (§11.4 gate) | The existing transport-error path only (§4.4). No status, no per-batch signal |
| (none) | Provider `null` / timeout / throw (token) | Headers lambda returns empty map (§5.2); request sent unauthenticated → 401 → dropped, no retry | Token-supply counters only (§4.4) |
| (none) | Proof `null` / timeout / throw | Headers lambda returns `Authorization` only, no `DPoP` header (§5.2); relay 401s the token without its proof → dropped, no retry | Proof-supply counters only (§4.4) |

Notes:

- **404 / 405.** Rust spec §7's response-code paragraph omits them although
  §4 step 1 defines them. They are `ClientError`s like 400/413/415 —
  dropped, never retried. A 404 in practice means the base URL is wrong
  (the relay serves only `/v1/traces` and `/v1/logs`); a 405 cannot occur
  from the stock exporter. Both are configuration bugs, and with the stock
  exporter they are **silent** configuration bugs: no `onError`, no
  diagnostic. The defence is the §11.2 fake-relay integration test proving
  a correct config delivers end to end, so a wrong base URL is caught at
  integration time, not discovered from missing telemetry in production.
- **502 vs 503.** Both are retried exactly like a 429 — the SDK does not
  distinguish them, and neither can the library. The earlier draft's rule
  ("never re-authenticate on a 5xx") is moot: there is no re-authentication
  step for any status to wrongly trigger on.
- **400/413/415 are never retried** by the SDK (400–499 are `ClientError`).
  A 413 means the batch exceeded the relay's 1 MiB cap — with no byte
  chunking (§5.3) the only defence is the 256-item default (§8.1), and a
  256-span batch of unusually large spans can still trip it. That batch is
  lost silently; the fix, if it ever matters in practice, is a smaller
  `maxExportBatchSize` in the app's config, not a retry.
- **Retry is the SDK's, not the client's.** The only retry in the design is
  the SDK's 8-attempt loop for 429/502/503/504 (§6.2). There is no
  client-side retry anywhere, and no infinite retry: the loop is bounded
  at 8 attempts and ~35 minutes per batch.
- **No `onError` for relay outcomes.** The earlier draft invoked `onError`
  once per dropped batch for the `client_error` rows. That is deleted with
  `RelayExportFailed` (§4.4): the library never learns the code, so it
  cannot report it. The only `onError`-adjacent signal is the existing
  transport-error path for thrown export actions, which carries no status.

## 8. Batching, buffering, and backpressure

### 8.1 Batch sizes and schedule (relay mode)

- Batch processor settings come from the existing config, unchanged in
  meaning: `batchMaxQueueSize` (default 2,048), `batchScheduleDelayMs`
  (default 5,000 ms), `batchMaxExportBatchSize` (direct default 512;
  **relay default 256** via `RelayConfig.maxExportBatchSize`, §4.2). The
  SDK's log schedule delay is 1,000 ms (§3.5); the library passes
  `config.batchScheduleDelayMs` for both signals today
  (`OtelFactory.kt:167-174, 221-228`) and keeps doing so — the log
  processor's 1,000 ms SDK default is overridden by the configured 5,000
  ms in both modes, as today.
- Rate arithmetic against the relay limits (60/min sustained, 120 burst,
  Rust spec §3.3): spans export at most every 5 s → ~12 requests/min;
  logs likewise ~12/min at the configured schedule. Both are far under
  60/min sustained, and a burst of queued batches after a connectivity
  gap stays under the 120 burst cap in any realistic schedule (the
  processor exports one batch per schedule tick, not all queued batches at
  once). The daily 10 MiB/device budget is a server-side cap; the client
  cannot know how much budget remains, and must not try to track it — it
  sends on its normal schedule and the SDK retries when the relay answers
  429 (§6.2).
- The client batches spans/logs and sends them on its normal schedule
  (Rust spec §7: "not one request per span"). Nothing in relay mode sends
  one request per span; a flush (`Guard.flush()`) exports whatever is
  queued, once.
- **No byte cap, residual 413 risk.** The stock exporter caps batches by
  count only (§3.5). The 256-item default makes a >1 MiB batch unlikely
  in practice, but a batch of 256 attribute-heavy spans can still exceed
  the relay's 1 MiB body cap and be answered 413 — dropped silently, no
  retry (§7). That is accepted: a dropped batch is lost telemetry, not a
  broken app, and the app can lower `maxExportBatchSize` if it ever
  matters. There is no byte-chunking step in v1.

### 8.2 Bounded buffer, oldest dropped first

The bounded buffer is the SDK batch processor's queue (`maxQueueSize`,
default 2,048 spans/logs per signal). When the buffer is full, the oldest
data is dropped, not the newest (Rust spec §7). **Verification gate:** the
build must verify the SDK 0.11.0 batch processor's queue-full drop policy
from the artifact (it was not established during this spec's investigation).
If the SDK drops the newest span when full, that is a deviation from the
relay contract, and the spec's decision is: accept the deviation in v1 and
document it in the README's relay section (the 2,048-deep queue makes
full-queue drops rare in practice), and treat a custom processor as v1.1
scope — see §13 Q8. Do not silently reimplement the batch processor in v1
to chase this: the processor is the most failure-prone piece of the
pipeline, and a wrong custom processor loses more telemetry than the
deviation does.

### 8.3 Never blocks the UI or an API call

Telemetry export runs on the SDK batch processor's worker thread (§5.3);
`Spectro` API calls (span start/end, log emit) only enqueue. The SDK's
Ktor export call never runs on the main thread. `TokenProvider` is
called from that same worker thread, under the 5,000 ms timeout (§4.1) —
an app whose provider blocks the main thread anyway is an app bug, and the
timeout bounds its damage to one unauthenticated send (§4.1).

### 8.4 Relay unreachable, app keeps working

If the relay is unreachable (DNS failure, connection refused, timeout),
the export action throws, the SDK reports `OTLP export failed` through
the existing error-handler path (§3.7, §4.4), and the batch is dropped
after the worker's handling of the thrown action — whether the SDK retries
a thrown action or drops it immediately is UNVERIFIED (§11.4 gate). The
app works normally and the telemetry is lost — exactly as the Rust spec §7
requires. There is no local disk persistence of telemetry in v1: the
bounded in-memory queue is the only buffer, and a batch that cannot be
exported is dropped, not spooled to disk. (Disk spooling would need
encryption-at-rest decisions for telemetry that may contain redacted
fields, and is out of scope.)

### 8.5 Flush and shutdown

`Guard.flush()` / `flushAsync()` and `shutdown()` / `shutdownAsync()`
(`Guard.kt:87-157`) behave in relay mode exactly as in direct mode: they
delegate to `sdk.forceFlush()` / `sdk.shutdown()` with the 10-second
shutdown timeout (`OtelFactory.kt:100, 316`). There is no backoff or
stopped state for a flush to be subject to (§6). On shutdown the exporters
stop accepting new batches; any still-queued spans are dropped after the
SDK shutdown timeout, as in direct mode — `Guard` today does not
preserve the batch-processor queue (`Guard.kt` investigation), and relay
mode does not change that. `Spectro.autoFlushOnBackground()` is unchanged:
on `ON_STOP` it flushes, which in relay mode exports whatever is queued.

## 9. What does NOT change

- **Span / log / metrics APIs.** `Spectro`, `Guard`, span creation,
  `recordError`, log emission, sampling configuration, redaction modes,
  propagation (TraceContext + Baggage, B3 opt-in), and the OkHttp
  interceptor are unchanged. An app that switches from direct mode to
  relay mode changes only its `init` block.
- **Direct OTLP mode.** Same exporter construction, same headers (static
  bearer token + `config.headers`), same gzip behaviour (the stock
  exporter gzips; Grafana accepts gzip), same retry behaviour. Relay mode
  must not alter any direct-mode code path except the exporter-selection
  branch in `OtelFactory.buildSdk`.
- **Redaction.** Client-side redaction (built-in, Standard mode default)
  runs exactly as today, before export. The relay re-redacts server-side
  after stamping (Rust spec §4 step 10); the two are independent and both
  stay on. The client must not weaken its redaction because the relay
  also redacts.
- **Sampling.** Client-side sampling (parent-based always-on default plus
  `SamplingRules`, `Config.kt:168-171`) runs exactly as today. Relay-side
  sampling is post-hoc, spans only, default off (everything forwards —
  Rust spec §4 step 11, §10 Q2). The two filters are independent: a span
  the client drops never reaches the relay ("it cannot keep what the
  client already dropped"), and a span the relay drops is reported in
  `partial_success` — which the client cannot see (§6.1); only the
  server-side `RelayStats` record it. No Kotlin change is needed for relay
  sampling.
- **Resource attributes.** `service.name`, `service.version`,
  `environment`, `service.instance.id`, and caller resource attributes are
  set exactly as today. The relay stamps `device.id` and
host-namespaced attributes server-side and drops client-claimed `device.id`
  (Rust spec §4 step 9); the library must not set `device.id` itself.
- **TestTelemetry.** The in-memory harness is unchanged and still swaps
  the exporters for in-memory ones (`OtelFactory.kt:155, 208-210`). Relay
  tests use MockWebServer (§11.2), not `TestTelemetry`, because
  `TestTelemetry` captures spans before export and cannot observe the
  relay wire behaviour.
- **Public API compatibility.** The only public additions are
  `TokenProvider`, `RelayConfig`, `RelayConfigBuilder`,
  `ConfigBuilder.relay()`, and the `SpectroConfig.relay` field. All are
  additive; no existing public declaration changes signature or meaning.
  (The earlier draft's `SpectroError.RelayExportFailed` subtype is deleted
  with the custom exporter — §4.4.) The BCV `.api` dump is regenerated
  (`apiDump`) as part of the change (§11.4).

## 10. DPoP — DECIDED and implemented in 0.2.0

**Decision (Ade, 2026-12-11): the relay requires a fresh `DPoP` proof
header on every request** (Rust spec §10 Q11, issue #42, spectro
0.3.0). A DPoP-bound token presented without a valid proof is rejected
with 401, because a token without its proof is exactly a stolen token.
The earlier TBC is resolved: the relay's authenticator validates the
proof with the server's existing DPoP validator, and the client sends a
fresh proof per batch through the stock exporter's per-request header
supplier.

Facts, verified against the host server's DPoP validator
source:

- A proof is a JWT with header `{"typ":"dpop+jwt","alg":"ES256",
  "jwk":<public JWK>}` and claims `htm` (the HTTP method) and `htu`
  (the URL), `iat`, `jti`. `verify_dpop_proof` checks the header type,
  the algorithm, the `jwk` against the expected device key, and that
  `htm` / `htu` match the request being made, and that `iat` is fresh.
  Production proofs come from the app (the app holds the device key);
  the server crate also has a `build_dpop_proof` builder used by its
  own tests.
- The provider seam therefore receives exactly what signing needs:
  `provideDpopProof(method, url)` (§4.1) — method for `htm`, the exact
  request URL for `htu`. The library generates no proofs, holds no key,
  and invents no proof format. The app-side signer is still to be built
  in the consumer app; the seam is defined here so the app knows what
  the library will ask for.

What the library does in 0.2.0: send `Authorization: Bearer <token>`
plus `DPoP: <proof>` on every relay batch (traces and logs), the proof
fresh per send attempt, via the headers lambda (§5.2).

What happens when the proof is missing — null return, timeout, throw,
or an implementation that leaves the default `provideDpopProof` in
place: the request goes out with `Authorization` only, the relay
answers 401, and the batch is dropped silently as a `ClientError` with
no retry (§6.3). That is the safe failure mode: silent, bounded, and
visible only as absent telemetry, as the proof diagnostics
(`dpopProofNulls/Timeouts/Throws`, §4.4), and as auth rejections in the
server-side relay stats — not a crash and not a fallback to an
unauthenticated send. There is deliberately **no** fallback that strips
DPoP or retries without a proof, and no way for the library to hold a
batch back: the stock exporter sends whatever the headers supplier
returns (§3.7). The default-null proof is a seam default that keeps the
`fun interface` a SAM (§4.1), not a statement that DPoP is optional —
the KDoc and the README say so in plain language.

What this does not change: relay mode against a real host is still blocked
until the end-to-end check against the real relay passes (§12) — the
proof must be verified to work against the real authenticator, not just
asserted against the fake relay. The remaining app-side work is the
consumer app's DPoP signer (proof generation with the device key);
that belongs to the consumer app, not to this library.

## 11. Testing and definition of done

### 11.1 Unit tests (JVM, MockWebServer)

MockWebServer (`okhttp-mockwebserver` 5.0.0, already a test dependency,
`library/build.gradle.kts`) is the fake relay. Tests enqueue scripted
responses and assert on the requests the exporter actually made — method,
path, headers, body bytes — exactly as the existing interceptor tests do
(`TestTelemetryTest.kt:318-400`). Each test below is required; a test that
only asserts on `TestTelemetry.spans()` cannot observe relay behaviour and
does not count.

- **Token injection.** Provider returns token `tok-1`, then `tok-2` on the
  next export: assert request 1 carries `Authorization: Bearer tok-1` and
  request 2 carries `Bearer tok-2` (proves per-request, not per-init,
  token resolution). Provider returning `null`: assert the request is
  still made, with **no** `Authorization` header, and the relay's 401
  drops the batch with no retry (§4.1, §6.3). The token-supply diagnostic
  records one `null` return.
- **Provider timeout.** Provider that never returns: assert the headers
  lambda gives up within ~5 s and the request goes out with no
  `Authorization` header (fail-open, §3.1), then the 401 drops the batch;
  the diagnostic records one provider timeout.
- **Provider throw.** Provider that throws: assert the request still goes
  out with no `Authorization` header and no exception escapes into the
  test — the lambda catches everything (§5.2).
- **DPoP proof present on traces and logs.** Provider returns a token and
  a proof: assert both the traces and the logs request carry a `DPoP`
  header with the returned proof value, alongside `Authorization`, and
  the proof provider was called once per request with `("POST",
  "<baseUrl>/v1/traces")` and `("POST", "<baseUrl>/v1/logs")`
  respectively — the proof is bound to the exact method and URL of the
  request it accompanies (§4.1, §5.2).
- **DPoP proof fresh per request.** Two consecutive exports: assert the
  proof differs between them and the provider was called once per send
  attempt with the same method and URL — the proof is never cached
  across requests.
- **Null proof.** Provider returns a token but a null proof: assert the
  request carries `Authorization` and **no** `DPoP` header, the relay's
  401 drops the batch with no retry, and the diagnostic records one
  `dpopProofNull`.
- **Proof timeout.** Provider returns a token, then never returns for
  the proof: assert the headers lambda gives up within ~5 s (the shared
  bound, §4.1), the request goes out with `Authorization` and no `DPoP`
  header, and the diagnostic records one `dpopProofTimeout` (and no
  token timeout).
- **Proof throw.** Provider throws from the proof call: assert the
  request still goes out with `Authorization` and no `DPoP` header and
  no exception escapes; the diagnostic records one `dpopProofThrow`.
- **No token, no proof call.** Provider returns a null token: assert the
  proof provider is never called (`dpopProofCalls` stays 0) and the
  request carries neither header.
- **gzip on.** Assert every relay request carries
  `Content-Encoding: gzip` and the body, after gunzipping, decodes as the
  expected protobuf (decode it with the SDK's proto types and compare
  span/log fields to what was recorded). The relay accepts gzip in v1
  (§3.3) — this test pins the wire format the relay now relies on.
- **Paths and content type.** Traces POST to `/v1/traces`, logs to
  `/v1/logs`, both with `Content-Type: application/x-protobuf`. A base URL
  with a trailing slash still produces exactly one `/` before `v1/`.
- **200 + `partial_success` (limitation test).** Respond 200 with a
  protobuf body carrying `partial_success { rejected_spans: 2 }`: assert
  the export completes successfully and **no** client-side record of the
  2 rejected spans exists — no diagnostic, no `onError`, nothing. This
  test pins the §6.1 limitation: partial success is invisible to the
  client by design, and any future code that claims to observe it must
  change this test first.
- **429 → retry on the SDK schedule.** Respond 429, then 200 to the
  retried attempt: assert the batch is eventually delivered — a second
  request for the same batch arrives, carrying a fresh token from the
  provider (proves the headers lambda runs again on retry, §5.2). The
  first retry waits ~30 s (the SDK's fixed `initialDelayMs`, §3.2), so
  this test waits up to ~40 s and is marked slow; it is the one live proof
  of the retry loop. 502/503 share the retryable code path
  (`isRetryableStatus`, §3.2, bytecode-verified) and need no separate
  slow test.
- **Persistent 401: no stop, automatic recovery.** Respond 401 to every
  request: assert two consecutive scheduled exports each make exactly one
  request, both 401, no crash, no user-visible effect — the library does
  **not** stop sending (§6.3). Then have the provider return a good token
  and respond 200: assert the next batch is accepted with no probe, no
  resume call, no library state change. Recovery is automatic on token
  rotation.
- **403.** Same expectations as persistent 401 (one request per batch,
  dropped, no stop, no special casing). 403 is not treated as "token
  expired" anywhere.
- **400 / 413 / 415 / 404 / 405.** One test per code: assert exactly one
  request per batch, the batch is dropped, no retry follows, and nothing
  is reported — no `onError`, no diagnostic (§4.4, §7). These tests pin
  the silence: a client bug is invisible on the client, and the fake
  relay's request log is the only place it shows.
- **Network failure.** MockWebServer shut down mid-test (connection
  refused): assert the batch is dropped, the app-side call that produced
  the span never threw, and the `OTLP export failed` transport-error path
  (§3.7) is the only signal. Whether the SDK retries a thrown export
  action is UNVERIFIED — the test records what it observes (request count
  over a short window) and the result is written into §7's table at build
  time instead of assumed here.
- **Oversize batch → 413.** Record spans with large attributes until one
  256-span batch exceeds 1 MiB serialized: assert the exporter sends a
  single POST, the relay answers 413, and the batch is dropped with no
  retry and no split. This test pins the §8.1 residual: there is no byte
  chunking, and the only defence is the 256-item default.
- **Config validation.** Relay + `endpoint` set → `InvalidConfig`. Relay +
  `bearerToken` set → `InvalidConfig`. Relay without provider →
  `InvalidConfig`. Base URL ending in `/v1/traces` → `InvalidConfig`.
  `maxExportBatchSize` 0 and 2001 → `InvalidConfig`. Relay with no
  `endpoint` and no `bearerToken` → init succeeds.
- **Never blocks the caller.** Assert that recording a span and emitting a
  log return promptly while the relay is unresponsive (MockWebServer with
  a hung response delayed past the export timeout): the test thread is
  never blocked past `timeoutMs`, and no exception reaches the caller.

### 11.2 Fake-relay integration test

One integration test in the JVM test suite (not instrumented): a fake relay
implemented on MockWebServer that (a) asserts on received bytes — gunzips
each request body, decodes it as `ExportTraceServiceRequest` /
`ExportLogsServiceRequest`, and checks resource attributes (service name
present, no `device.id` claimed by the client), span/log counts, and
trace/span ID correlation between a span and its log; (b) asserts on
headers — `Authorization: Bearer <token>` present and current,
`Content-Type` correct, `Content-Encoding: gzip` present; (c) returns
scripted responses per §7 and asserts the exporter's observable behaviour:
429 retried on the SDK schedule with a fresh token (§11.1), persistent 401
sending once per batch with no stop and automatic recovery on token
rotation, 400/413 dropped with exactly one request and no report. This
mirrors the Rust spec's fake-upstream integration test (§8.2), which asserts
on decoded received bytes and on non-forwarding of client auth — the Kotlin
twin asserts on what the client actually put on the wire, including the
gzip the relay now relies on.

### 11.3 Instrumented tests and the sample

- Instrumented tests (existing suite): relay mode initialised against a
  MockWebServer in the test APK — init succeeds, a span and a log flow to
  the fake relay, `autoFlushOnBackground()` still flushes on background.
  This proves relay mode works on a real Android runtime, where the SDK's
  Ktor client and the provider's suspend call run on the real
  main/background threading.
- Sample app on the headless emulator (existing verification practice):
  run the sample against a fake relay served on the dev machine, and
  observe one trace (with its trace ID in Logcat) arriving at the fake
  relay with the correct headers and gzipped. This is a smoke check, not
  a substitute for §11.1/§11.2.
- No live Grafana or live host server is used in any test. End-to-end
  verification against the real Rust relay happens at rollout (§12), not in
  the Kotlin test suite.

### 11.4 Verification gates

- `just ci` green locally on the dev VM: check-pins, android-check
  (`lintRelease`, `lintDebug`, detekt, ktlint, `apiCheck`), android-build,
  unit tests. `apiCheck` will fail until `apiDump` regenerates the
  committed `library/api/library.api` with the new public types
  (`TokenProvider`, `RelayConfig`, `RelayConfigBuilder`,
  `ConfigBuilder.relay()`, `SpectroConfig.relay`) — the dump update is part
  of the change, not an afterthought, and the diff is reviewed (additive
  only).
- detekt / ktlint / Android lint clean, with no rule disabled and no
  baseline addition to hide a finding.
- Unit tests (§11.1) and instrumented tests (§11.3) green.
- Build gates (run before the change is declared done, not after):
  (a) determine the SDK worker's behaviour when the export action throws
  (transport failure): retried or dropped — record the observed behaviour
  in §7's table and in the §11.1 network-failure test (UNVERIFIED during
  this spec, §3.7); also confirm the headers-lambda throw path degrades
  to an empty map as §5.2 requires; (b) verify the SDK batch processor's
  queue-full drop policy from the 0.11.0 artifact (§8.2); (c) DPoP —
  RESOLVED 2026-12-11: the relay requires a fresh proof per request
  (§10), verified against the host server's DPoP validator source
  and the Rust spec §10 Q11 decision. No gate remains here; the
  remaining check is the end-to-end one against the real relay (§12).
- Honesty rules (same as the Rust spec §8.5): the fake relay is the only
  server in tests; no Grafana behaviour is claimed without a live check;
  no test counts are claimed without running them; no host function
  name is written down unless it was read from the host source.

## 12. Versioning and rollout

- **Version: 0.2.0.** New public API (`TokenProvider`, `RelayConfig`,
  `ConfigBuilder.relay()`, `SpectroConfig.relay`) is a minor bump in 0.x.
  No existing public item changes; no breaking change. Direct mode is
  untouched, so 0.1.0 behaviour is preserved verbatim for existing
  consumers.
- **CHANGELOG entry shape** (append under a `## [0.2.0]` heading, dated on
  release day):

```markdown
## [0.2.0] - 2026-12-XX

### Added
- Relay mode: send traces and logs through a host OTLP relay
  instead of directly to an OTLP endpoint, using the stock OTLP
  exporter. Configure with
  `relay { baseUrl = "https://relay.example.com"; tokenProvider = ... }`.
  The app's device token authenticates each request; the
  Grafana token never leaves the server. Direct OTLP mode is unchanged.
- DPoP proof per relay request: `TokenProvider.provideDpopProof(method,
  url)` supplies a fresh RFC 9449 proof, sent as the `DPoP` header
  alongside `Authorization` on every batch. The relay requires it — a
  token without a valid proof is rejected with 401. A missing proof
  means the batch is dropped by the relay; there is no fallback that
  strips DPoP.
  Note: with the stock exporter the client cannot observe relay response
  codes — a 401 drops the batch silently with no retry, a 429 is retried
  on the SDK's own schedule, and `partial_success` is not visible to the
  client. See the README's relay section.
```

- **0.1.0 is unaffected.** It stays live on Maven Central as published;
  nothing in this change republishes or alters it.
- **Rollout order.** (1) Rust relay ships in spectro 0.3.0 and a host
  server mounts it (parallel work, issue #40, other chat). (2) Kotlin
  0.2.0 ships relay mode. Either may land first — Kotlin 0.2.0 is
  developable and testable against the fake relay (§11.2) before the Rust
  relay exists, and relay mode simply has no production server to talk to
  until a host server mounts it. (3) End-to-end verification:
  a consumer app (or a test app) with spectro-kotlin 0.2.0 in relay mode
  against a real host relay, observing one trace end-to-end in
  Grafana with the correct `device.id` stamped server-side. That check
  belongs to the host integration, not to the Kotlin release gate —
  but relay mode must not be advertised to consumers until it
  has passed.
- **Crates.io token expiry (Dec 16, 2026)** is a Rust-side rollout fact
  (Rust spec §9); it does not affect the Kotlin release, which publishes
  to Maven Central under the existing setup.

## 13. Open questions for Ade

Each question has a recommendation, or is marked DECIDED / RESOLVED where
Ade has decided it (Q1, Q3, Q4, Q7, Q11). None of them is a blank in the spec —
the recommended or decided answer is the specified behaviour unless Ade
decides otherwise.

**Q1. Custom exporter vs stock exporter.**
**DECIDED by Ade 2026-12-11: stock exporter** (§5). The relay accepts gzip
in v1, which removed the one hard blocker; the retry loop and response
invisibility are accepted v1 trade-offs (§3.2, §3.4, §3.7). The custom
exporter is not built.

**Q2. `TokenProvider`: `suspend` vs sync.**
Recommend **`suspend fun provideToken(): String?`** (§4.1). It matches the
SDK's own headers-lambda shape, lets the provider read token storage
without blocking, and the 5,000 ms timeout bounds a slow provider. A sync
interface would force the app to block a worker thread or to cache the
token unsafely. The `forceRefresh` parameter from the earlier draft is
deleted: the library cannot see a 401 (§3.7), so it has no trigger to ask
for a refresh.

**Q3. 401-stop recovery: probe timer vs app-driven resume.**
**RESOLVED, no mechanism exists.** Verified from bytecode (§3.7): with
the stock exporter the library cannot detect a 401 at all — `export()`
returns success on queueing, `onExportComplete` is silent, the error
handler never sees classified HTTP errors, and the batch processor has no
pause API. So there is no stopped state to recover from and no probe whose
outcome could be observed. The specified behaviour (§6.3) is the honest
fallback: every batch is sent once with the current token, a 401 drops it
silently with no retry, and recovery is automatic when the app's token
flow rotates the token. The 15-minute probe timer and
`authProbeIntervalMs` are deleted.

**Q4. Relay default `maxExportBatchSize`: 256 vs 512.**
**DECIDED by Ade 2026-12-11: 256** (§4.2). 512 fits the relay's 2,000-item
cap but not its 1 MiB body cap for attribute-heavy spans; 256 gives
roughly 4 KiB of headroom per span on average. There is no byte chunking
in the stock-exporter design (§5.3), so the count cap is the only
client-side size control — a 256-span batch of unusually large spans can
still exceed 1 MiB and be dropped with a 413 (§8.1). The value is
configurable per app.

**Q5. Sampling on relayed spans: should the client change anything?**
Recommend **no Kotlin change**. Relay sampling is post-hoc, spans only,
default off (Rust spec §4 step 11, §10 Q2); client sampling stays as-is.
The two filters are independent, and a span the client drops never reaches
the relay. If Ade later enables relay sampling rules, the client still
changes nothing.

**Q6. Metrics in relay mode?**
Recommend **out of v1**, same as the relay itself (Rust spec §10 Q6).
The relay has no `/v1/metrics`, and OTel Kotlin 0.11.0 cannot export
metrics anyway (README Metrics section). Metrics stay in-process only, as
in 0.1.0. Adding relayed metrics later needs both a `/v1/metrics` relay
endpoint and an SDK metric reader — neither exists today.

**Q7. Should the relay accept gzip (Rust-spec change)?**
**DECIDED by Ade 2026-12-11: yes, the relay accepts gzip in v1.** Rust
spec §10 Q5 is flipped (the Rust spec and its issue #40 build are being
amended separately): the relay decompresses gzip inbound with the same
1 MiB cap applied to the decompressed size. The Kotlin side needs no
change either way — the stock exporter gzips always (§3.3) — but the
decision is what makes the stock-exporter design work at all: without it
every relay request would be answered 400. The earlier claim in Rust spec
§10 Q5 that the Kotlin exporter sends uncompressed protobuf by default
was incorrect for the stock exporter (§3.3).

**Q8. Queue-full drop policy: oldest vs newest?**
Recommend **verify at build; accept the SDK's behaviour in v1 and document
any deviation** (§8.2). The policy was not established from the 0.11.0
artifact during this spec. Reimplementing the batch processor in v1 to
chase it risks losing more telemetry than the deviation costs; a custom
processor is v1.1 scope if the deviation matters in practice.

**Q9. Can Kotlin 0.2.0 ship before the Rust relay (0.3.0) exists?**
Recommend **yes** (§12). Relay mode is developed and tested against the
fake relay (§11.2); it simply has no production server until a host
server mounts the relay. The release is not blocked on the Rust side,
but relay mode must not be advertised to consumers until the
end-to-end check (§12) has passed.

**Q10. Naming: `relay` / `RelayConfig` / `TokenProvider`.**
Recommend **keep**, matching the Rust spec's naming (`relay` feature,
`RelayService`, `Authenticator`). One vocabulary across the Rust and Kotlin
halves avoids a translation layer in every discussion and document.


**Q11. DPoP proof header: required or not?**
**DECIDED by Ade 2026-12-11: required** (§10). The relay requires a fresh
`DPoP` proof on every request (Rust spec §10 Q11, issue #42); the client
sends it through the stock exporter's per-request header supplier. The
`TokenProvider` seam grew `provideDpopProof(method, url)` with a default
returning null — a seam default that keeps the SAM interface, not a
fallback: a missing proof means the batch is 401-dropped, never accepted.
Implemented in 0.2.0; the remaining app-side work is the consumer app's
DPoP signer.

## Appendix A. File layout at build time

New files (all under `library/src/main/kotlin/tech/auricvex/spectro/`):

- `TokenProvider.kt` — the §4.1 `fun interface` (public).
- `RelayConfig.kt` — `RelayConfig` + `RelayConfigBuilder` (public, internal
  constructor on `RelayConfig`).

No exporter implementation file: relay mode uses the stock exporters (§5).
There is no `RelayExporter.kt`, no byte chunking, and no backoff /
stopped-state machine.

Modified files:

- `Config.kt` — `SpectroConfig.relay` field; `ConfigBuilder.relay()`;
  `build()` mutual-exclusivity validation (§4.3).
- `ConfigFile.kt` — `[relay]` section with `base_url` in `checkSections`
  and parsing (§4.2).
- `OtelFactory.kt` — exporter selection branch in `buildSdk`: in relay
  mode the stock exporters are built with the relay base URL, the §5.2
  headers lambda, and `maxExportBatchSize = 256` (§5.1). No direct-mode
  code path changes besides the branch.
- `Guard.kt` / diagnostics — `DiagnosticsSnapshot` gains the token-supply
  counters (§4.4); no change to flush/shutdown semantics, and no
  per-status relay counters (they are unobservable, §3.7).
- `library/api/library.api` — regenerated with `apiDump` (additive only,
  §11.4).
- `README.md` — new Relay section: mode selection, `TokenProvider`
  example, the response-code behaviour in plain language (including the
  silence: 401s drop invisibly, 429s are retried on the SDK schedule,
  `partial_success` is not visible to the client), the DPoP TBC, the
  queue-full policy as verified at build time, and the statement that
  direct mode is unchanged. The Metrics section's "no metric export"
  statement is extended to relay mode.
- `CHANGELOG.md` — the §12 entry.

Test files (under `library/src/test/` and `src/androidTest/`):

- `RelayModeTest.kt` — the §11.1 MockWebServer unit tests (named for the
  mode, not an exporter class: there is no custom exporter to test).
- `RelayIntegrationTest.kt` — the §11.2 fake-relay integration test.
- Instrumented relay smoke test (§11.3) in the existing androidTest
  suite; sample app exercised against a fake relay on the dev machine.

## Appendix B. Evidence this spec rests on

Every code claim in this spec traces to one of these. Anything not listed
here was not verified and is marked UNVERIFIED or TBC in the body.

**spectro-kotlin repo** (`auricvex/spectro-kotlin`, main
`31c2dbb`, verified 2026-12-11, read-only):

- `library/src/main/kotlin/tech/auricvex/spectro/Config.kt` — `SpectroConfig`
  (line 27, internal constructor; serviceName required, lines 28–29),
  `ConfigBuilder` (line 131), defaults (lines 133–213; `timeoutMs` 10,000,
  lines 156/411; sampling, lines 168–171; batch 5,000 ms / 2,048 / 512,
  lines 201–207, 412–414), endpoint semantics (lines 34–49), `bearerToken`
  (line 50), `headers` (line 52), `fromFile` (lines 148–152, 420–426),
  `build()` validation (lines 243–245, 293–386), precedence builder > file
  > defaults (lines 20–21, 234–235), `enabledFlag` (lines 448–452).
- `library/src/main/kotlin/tech/auricvex/spectro/ConfigFile.kt` (718
  lines) — `checkSections` (lines 458–476), section schemas (lines
  525–679); no `[logger_provider.otlp]` section, no relay section.
- `library/src/main/kotlin/tech/auricvex/spectro/OtelFactory.kt` —
  `buildSdk` (lines 63–130), endpoint resolution (lines 66–67),
  `otlpHttpSpanExporter` with headers lambda (lines 156–161),
  `batchSpanProcessor` (lines 167–174), `SpectroSpanProcessor` wrap
  (lines 180–188), `otlpHttpLogRecordExporter` (lines 218–227),
  `batchLogRecordProcessor` (lines 221–228), `configureTlsIfNeeded`
  (lines 235–243), "no compression option" comment (lines 47–50), metrics
  no exporter (lines 51–54), `shutdownTimeout` 10,000 ms (lines 100, 316).
- `library/src/main/kotlin/tech/auricvex/spectro/SpectroOkHttpInterceptor.kt`
  (85 lines) — class (lines 29–32), span creation (line 49), traceparent
  injection (lines 51, 74–83), error status ≥500 (lines 55–60).
- `library/src/main/kotlin/tech/auricvex/spectro/Guard.kt` (160 lines) —
  `FlushReport` (lines 15–22), `flush`/`flushAsync` (lines 87–115),
  idempotent `shutdown` (lines 123–152, `AtomicBoolean` line 43),
  `exporting` (lines 49–52); no explicit force-flush before shutdown.
- `library/src/main/kotlin/tech/auricvex/spectro/Spectro.kt` — `init`
  (lines 48–79), `shutdown` (lines 107–113), `autoFlushOnBackground`
  (lines 118–146).
- `library/src/main/kotlin/tech/auricvex/spectro/TestTelemetry.kt` (177
  lines) — class (lines 67–71), `init` (lines 106–144), `spans()`/`logs()`
  (lines 82–85), isolation rules (lines 60–65);
  `DirectProcessors.kt` (lines 36–88, doc lines 20–35).
- `library/build.gradle.kts` — OTel Kotlin SDK 0.11.0 pinned exactly,
  OkHttp 5.0.0 `api` scope (lines 122–124), coroutines 1.10.2,
  lifecycle-process 2.9.3, `okhttp-mockwebserver` 5.0.0 (test), no OTel
  types in public API (lines 110–113), coordinates (line 60);
  `gradle/libs.versions.toml` (lines 30–67).
- `library/api/library.api` (688 lines, committed ABI dump).
- Build-logic convention plugin — `explicitApi()`, binary-compatibility
  validator 0.18.2 with hand-rolled `apiBuild`/`apiCheck`/`apiDump`,
  `check` depends on `apiCheck`, module-wide
  `io.opentelemetry.kotlin.ExperimentalApi` opt-in.
- `README.md` — Publishing (lines 210–232), Metrics (lines 140–151,
  known gap: no metric export in 0.11.0), Known SDK gaps (lines 197–208).

**OTel Kotlin SDK 0.11.0 artifacts** (Gradle cache on the dev VM,
`~/.gradle/caches/modules-2/files-2.1/io.opentelemetry.kotlin/`,
`javap -p -constants` / `javap -c`; no `-sources` jars in the cache):

- `exporters-otlp-jvm-0.11.0.jar` — `OtlpHttpExporterConfigDsl.headers:
  suspend () -> Map<String, String>`; `OtlpClient.sendRequest` per-attempt
  header invocation with `headersTimeoutMs = timeoutMs`, fail-open on
  timeout; `OtlpClient` sends `Content-Type: application/x-protobuf`;
  `OtlpResponseProcessorKt.isRetryableStatus` (429/502/503/504);
  `OtlpResponseProcessor.classify` (200–299 Success/PartialSuccess,
  400–499 ClientError, 500–599 ServerError); `TelemetryExporter` retry
  constants (`initialDelayMs = 30000`, `maxAttemptIntervalMs = 600000`,
  `maxAttempts = 8`, 5 workers, 100 ms jitter); `TelemetryExporter.export()`
  enqueues via `Channel.trySend` and returns `OperationResultCode.Success`
  immediately (§3.7); `onExportComplete` only removes the finished entry —
  no error-handler call (§3.7); `sdkErrorHandler` used only via
  `guardOrDefaultSuspend(..., "OTLP export failed", ...)` around the export
  action (§3.7); `OtlpEndpoint` paths `"v1/traces"` / `"v1/logs"`; default
  endpoint `http://localhost:4318`; Ktor `HttpClient` 3.2.3 with Ktor OkHttp
  engine (`HttpClientInstance_jvmKt`: `httpEngineFactory = OkHttp.INSTANCE`,
  `supportsHttpCompression = true`); `ContentEncoding` plugin
  `Mode.All` + `compress("gzip")` per request; no compression option in
  the DSL or `OtlpClient`.
- `exporters-core-jvm-0.11.0.jar` — `BatchTelemetryDefaults` (queue 2048,
  schedule 5,000 ms spans / 1,000 ms logs, max export batch 512, exporter
  timeout 30,000 ms, flush/shutdown timeout 5,000 ms);
  `BatchSpanProcessorImpl` / `BatchLogRecordProcessorImpl` expose only
  `onEnd`, `forceFlush`, `shutdown` — no pause / disable (§3.7).
- `error-handling-jvm-0.11.0.jar` — `SdkErrorHandler.onError(SdkError)`,
  `SdkError` carries only a message `String` and a severity (§3.7).
- `sdk-api-jvm-0.11.0.jar` — `SpanExporter` / `LogRecordExporter`
  interfaces: one suspend `export()` returning `OperationResultCode` (§3.7).
- `exporters-otlp-jvm-0.11.0.pom` — Ktor client modules 3.2.3;
  `ktor-client-okhttp-jvm-3.2.3.pom` declares OkHttp 4.12.0 (spectro pins
  5.0.0; runs on 5.x, CI green).

UNVERIFIED items carried from this amendment (each tied to a build gate in
§11.4): what the SDK worker does when the export action throws (retry vs
drop); the exact cap applied to a parsed `Retry-After` (likely 600 s);
whether `compress("gzip")` is a no-op with a plugin-less custom client
(no longer load-bearing — relay mode uses the default client).

**Rust relay spec** (`docs/spectro-relay-spec.md` in `auricvex/spectro`,
997 lines, draft for Ade's review):

- §3.3 (lines 295–326) — limits: 1 MiB body, 2,000 spans/logs, 60/min
  sustained, 120 burst, 10 MiB/day per identity; no unlimited mode.
- §4 (lines 450–589) — request flow steps 1–14; step 2 (400 for a bad
  encoding, 413, 415 — and, since the 2026-12-11 amendment, gzip
  **accepted** with the decompressed size capped at the same 1 MiB),
  step 4 (401/403/503 auth), step 5 (scope check), step 6
  (429 + `Retry-After: 60`, quota consumed even on decode failure — note
  that a 401 fails at step 4, before this quota check, so unauthenticated
  attempts cost no quota), step 7 (decode, empty batch → 200), step 8
  (count over-cap → 429, whole request rejected), step 9 (identity
  stamping; `device.id` dropped and reset; `service.name` /
  `service.instance.id` untouched), step 10 (redaction after stamping),
  step 11 (sampling post-hoc, spans only, default off), step 14 (200 +
  `partial_success`, 502 upstream).
- §5 (lines 590–631) — auth mandatory, limits on by default, kill-switch
  server-side, client headers never forwarded upstream.
- §6 (lines 633–704) — `ExampleHostAuth` sketch, DPoP-bound token
  validation, identity scopes `telemetry:traces` / `telemetry:logs` plus
  `example.group.id`; mount via `route_service` on `/v1/traces` and
  `/v1/logs`; server depends on spectro 0.3 `relay` feature; token
  validation function names TBC.
- §7 (lines 705–736) — the client contract this spec implements
  (transport, auth, batching, response codes, best-effort).
- §9 (lines 831–862) — Rust relay version 0.3.0; crates.io token expiry
  Dec 16, 2026.
- §10 (lines 864–921) — Q1 decode–stamp, Q2 sampling default off, Q3
  limits (daily cap a guess), Q4 JSON out, Q5 gzip **accepted in v1**
  (flipped by Ade's decision 2026-12-11; the earlier claim that the Kotlin
  exporter sends uncompressed protobuf by default was incorrect, §3.3 of
  this spec), Q6 metrics out, Q8 `Unavailable` → 503, Q9 in-memory store
  accepted.

**Known ambiguities carried from the Rust spec (resolved on the Kotlin
side where stated, otherwise flagged):** 429 `Retry-After` scope (count-cap
429 carries no header — the client cannot enforce the 60 s default anyway,
§6.2; the SDK retries on its own schedule); §7 omits 404/405 (resolved in
§7: `ClientError`, dropped, silent); token-bucket refill interval unstated
(client does not depend on it — it sends on its normal schedule and the SDK
retries 429s). The earlier draft's resolutions that depended on the custom
exporter (empty batch → no request sent; 60 s backoff default) are deleted
with it: the stock exporter sends whatever the batch processor hands it,
and an empty batch is a processor-level non-event.
