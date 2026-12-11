package tech.auricvex.spectro

import io.opentelemetry.kotlin.createOpenTelemetry
import io.opentelemetry.kotlin.error.SdkErrorHandler
import io.opentelemetry.kotlin.export.configureTls
import io.opentelemetry.kotlin.init.SamplerConfigDsl
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.logging.export.batchLogRecordProcessor
import io.opentelemetry.kotlin.logging.export.inMemoryLogRecordExporter
import io.opentelemetry.kotlin.logging.export.otlpHttpLogRecordExporter
import io.opentelemetry.kotlin.logging.export.simpleLogRecordProcessor
import io.opentelemetry.kotlin.logging.export.stdoutLogRecordExporter
import io.opentelemetry.kotlin.propagation.B3Format
import io.opentelemetry.kotlin.propagation.TextMapPropagator
import io.opentelemetry.kotlin.propagation.createB3Propagator
import io.opentelemetry.kotlin.propagation.createCompositePropagator
import io.opentelemetry.kotlin.propagation.createW3CBaggagePropagator
import io.opentelemetry.kotlin.propagation.createW3CTraceContextPropagator
import io.opentelemetry.kotlin.tracing.export.SpanExporter
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.export.batchSpanProcessor
import io.opentelemetry.kotlin.tracing.export.inMemorySpanExporter
import io.opentelemetry.kotlin.tracing.export.otlpHttpSpanExporter
import io.opentelemetry.kotlin.tracing.export.simpleSpanProcessor
import io.opentelemetry.kotlin.tracing.export.stdoutSpanExporter
import io.opentelemetry.kotlin.tracing.sampling.ComposableSampler
import io.opentelemetry.kotlin.tracing.sampling.Sampler
import io.opentelemetry.kotlin.tracing.sampling.SamplingPredicate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.milliseconds

/**
 * Assemble the OpenTelemetry Kotlin SDK from a resolved
 * [SpectroConfig]. Wraps the official SDK (0.11.0, pinned exactly) —
 * spectro never re-implements OTel.
 *
 * Notes on the SDK surface, verified against the 0.11.0 sources:
 * - There is no `io.opentelemetry.kotlin:core` artifact (the
 *   getting-started docs name one; it 404s on Maven Central). The
 *   init path is `implementation` + `exporters-otlp` +
 *   `exporters-core`.
 * - A custom [Sampler] cannot be written from public API: the
 *   [io.opentelemetry.kotlin.tracing.sampling.SamplingResult]
 *   implementation is internal. Rule-based sampling is therefore
 *   built from the SDK's composable samplers (`composableRuleBased`
 *   + `composableParentThreshold`), and end-time keep rules
 *   (`KeepErrors` et al) are enforced by [SpectroSpanProcessor].
 * - The OTLP exporter has no compression option; the SDK's
 *   `configureTls` covers a custom CA and mTLS only — there is no
 *   skip-verify. That is deliberate: a local collector with a
 *   self-signed certificate gets a CA file, not a bypass.
 * - Metrics have no reader and no OTLP exporter in 0.11.0 (see
 *   [Metrics]); the meter provider is left unconfigured.
 * - Relay mode ([RelayConfig]) uses the same stock exporters with
 *   the relay base URL, per-request `Authorization` and `DPoP`
 *   headers from the [TokenProvider] ([relayHeaders]), and a
 *   256-item batch cap — no custom exporter, no byte chunking, no
 *   backoff state machine.
 *   The SDK owns response handling: a 401 drops the batch silently,
 *   a 429 is retried on the SDK's own schedule, and
 *   `partial_success` is invisible to the client.
 */
internal fun buildSdk(
    config: SpectroConfig,
    redactor: BuiltInRedactor,
    diagnostics: Diagnostics,
    testMode: Boolean,
): SdkBuild {
    val tracesEndpoint = config.tracesEndpoint ?: config.endpoint
    val logsEndpoint = config.logsEndpoint ?: config.endpoint
    val willExportTraces = config.tracesEnabled && (tracesEndpoint != null || config.relay != null)
    val willExportLogs = config.logsEnabled && (logsEndpoint != null || config.relay != null)
    if (!willExportTraces && !willExportLogs && !testMode) {
        PlatformLog.info(
            TAG,
            "spectro: telemetry is not being exported — no OTLP endpoint configured; " +
                "spans and logs print to Logcat only",
        )
    }
    var testSpanExporter: io.opentelemetry.kotlin.tracing.export.InMemorySpanExporter? = null
    var testLogExporter: io.opentelemetry.kotlin.logging.export.InMemoryLogRecordExporter? = null
    val sdk =
        createOpenTelemetry {
            serviceName = config.serviceName
            resource(detectResourceAttributes(config))
            errorHandler(
                SdkErrorHandler { error ->
                    diagnostics.reportError(error.toString())
                },
            )
            shutdownTimeout(SHUTDOWN_TIMEOUT_MS)
            propagator { buildPropagator(config) }
            // In test mode the providers are always wired so the
            // in-memory exporters exist even when the config disables a
            // signal — TestTelemetry asserts on real behaviour.
            if (config.tracesEnabled || testMode) {
                tracerProvider {
                    sampler {
                        buildSampler(config, diagnostics)
                    }
                    export {
                        val tracerExport =
                            buildTracerProcessor(
                                config,
                                redactor,
                                diagnostics,
                                testMode,
                            )
                        testSpanExporter = tracerExport.spanExporter
                        tracerExport.processor
                    }
                }
            }
            if (config.logsEnabled || testMode) {
                loggerProvider {
                    export {
                        val loggerExport = buildLoggerProcessor(config, diagnostics, testMode)
                        testLogExporter = loggerExport.logExporter
                        loggerExport.processor
                    }
                }
            }
        }
    return SdkBuild(sdk, testSpanExporter, testLogExporter)
}

private fun buildPropagator(config: SpectroConfig): TextMapPropagator =
    when (config.propagation) {
        Propagation.TRACE_CONTEXT_BAGGAGE ->
            createCompositePropagator(
                createW3CTraceContextPropagator(),
                createW3CBaggagePropagator(),
            )
        Propagation.B3 ->
            createCompositePropagator(
                createW3CTraceContextPropagator(),
                createW3CBaggagePropagator(),
                createB3Propagator(B3Format.SINGLE),
            )
    }

/** A tracer processor plus the in-memory exporter it writes to in test mode (null otherwise). */
private class TracerExport(
    val processor: SpanProcessor,
    val spanExporter: io.opentelemetry.kotlin.tracing.export.InMemorySpanExporter?,
)

private fun io.opentelemetry.kotlin.init.ExportConfigDsl.buildTracerProcessor(
    config: SpectroConfig,
    redactor: BuiltInRedactor,
    diagnostics: Diagnostics,
    testMode: Boolean,
): TracerExport {
    val tracesEndpoint = config.tracesEndpoint ?: config.endpoint
    var testSpanExporter: io.opentelemetry.kotlin.tracing.export.InMemorySpanExporter? = null
    val relay = config.relay
    val exporter: SpanExporter =
        when {
            testMode -> inMemorySpanExporter().also { testSpanExporter = it }
            relay != null ->
                otlpHttpSpanExporter {
                    endpoint = relay.baseUrl
                    headers = relayHeaders(relay, diagnostics, "${relay.baseUrl}/v1/traces")
                    timeoutMs = config.timeoutMs
                    configureTlsIfNeeded(config)
                }
            tracesEndpoint != null ->
                otlpHttpSpanExporter {
                    endpoint = tracesEndpoint
                    headers = {
                        buildMap {
                            config.bearerToken?.let { put("Authorization", "Bearer $it") }
                            putAll(config.headers)
                        }
                    }
                    timeoutMs = config.timeoutMs
                    configureTlsIfNeeded(config)
                }
            else -> stdoutSpanExporter()
        }
    val delegate =
        if (testMode) {
            DirectSpanProcessor(exporter)
        } else if (tracesEndpoint != null || relay != null) {
            batchSpanProcessor(
                exporter,
                maxQueueSize = config.batchMaxQueueSize,
                scheduleDelay = config.batchScheduleDelayMs.milliseconds,
                exportTimeout = config.timeoutMs.milliseconds,
                maxExportBatchSize = relay?.maxExportBatchSize ?: config.batchMaxExportBatchSize,
            )
        } else {
            simpleSpanProcessor(exporter)
        }
    val rescueExporter =
        if (config.samplingRules.hasEndTimeKeepRule) exporter else null
    val processor =
        SpectroSpanProcessor(
            delegate = delegate,
            rescueExporter = rescueExporter,
            redactor = redactor,
            customRedactor = config.customRedactor,
            rules = config.samplingRules,
            diagnostics = diagnostics,
        )
    return TracerExport(processor, testSpanExporter)
}

/** A logger processor plus the in-memory exporter it writes to in test mode (null otherwise). */
private class LoggerExport(
    val processor: LogRecordProcessor,
    val logExporter: io.opentelemetry.kotlin.logging.export.InMemoryLogRecordExporter?,
)

private fun io.opentelemetry.kotlin.init.ExportConfigDsl.buildLoggerProcessor(
    config: SpectroConfig,
    diagnostics: Diagnostics,
    testMode: Boolean,
): LoggerExport {
    val logsEndpoint = config.logsEndpoint ?: config.endpoint
    var testLogExporter: io.opentelemetry.kotlin.logging.export.InMemoryLogRecordExporter? = null
    val relay = config.relay
    val processor =
        when {
            testMode ->
                DirectLogRecordProcessor(
                    inMemoryLogRecordExporter().also { testLogExporter = it },
                )
            relay != null ->
                batchLogRecordProcessor(
                    otlpHttpLogRecordExporter {
                        endpoint = relay.baseUrl
                        headers = relayHeaders(relay, diagnostics, "${relay.baseUrl}/v1/logs")
                        timeoutMs = config.timeoutMs
                        configureTlsIfNeeded(config)
                    },
                    maxQueueSize = config.batchMaxQueueSize,
                    scheduleDelay = config.batchScheduleDelayMs.milliseconds,
                    exportTimeout = config.timeoutMs.milliseconds,
                    maxExportBatchSize = relay.maxExportBatchSize,
                )
            logsEndpoint != null ->
                batchLogRecordProcessor(
                    otlpHttpLogRecordExporter {
                        endpoint = logsEndpoint
                        headers = {
                            buildMap {
                                config.bearerToken?.let { put("Authorization", "Bearer $it") }
                                putAll(config.headers)
                            }
                        }
                        timeoutMs = config.timeoutMs
                        configureTlsIfNeeded(config)
                    },
                    maxQueueSize = config.batchMaxQueueSize,
                    scheduleDelay = config.batchScheduleDelayMs.milliseconds,
                    exportTimeout = config.timeoutMs.milliseconds,
                    maxExportBatchSize = config.batchMaxExportBatchSize,
                )
            else -> simpleLogRecordProcessor(stdoutLogRecordExporter())
        }
    return LoggerExport(processor, testLogExporter)
}

/**
 * The relay-mode headers supplier: the library's only per-request
 * hook into the stock exporter. Asks the [TokenProvider] for the
 * current token and a fresh DPoP proof for this request, under one
 * 5-second bound shared by both calls, and returns the headers for
 * them. The SDK invokes it on every send attempt, including retries,
 * so a retried batch can pick up a rotated token and a new proof.
 *
 * [endpointUrl] is the exact URL the batch is being sent to
 * (`<baseUrl>/v1/traces` or `<baseUrl>/v1/logs`); it is passed to
 * [TokenProvider.provideDpopProof] as the proof's `htu` claim, with
 * `"POST"` as its `htm` claim. The proof is only asked for when a
 * token was returned — a proof without a token is useless. A missing
 * proof (null, timeout, or throw) means the request goes out with
 * `Authorization` only and the relay rejects it with 401; there is
 * no way for the library to hold the batch back, and no retry
 * without a proof. The missing proof is counted in diagnostics.
 *
 * Never throws except by rethrowing [CancellationException]: a
 * timeout is counted against whichever provider call was in flight
 * and degrades exactly like a null return, and a throwing provider
 * is counted and degrades the same way — a throwing supplier has
 * unverified retry behaviour in the SDK worker, so the lambda never
 * lets one escape. Note the catch order: [withTimeout] raises
 * [TimeoutCancellationException], a [CancellationException] subclass,
 * on timeout — it is caught first, so a timeout degrades instead of
 * being rethrown. Never logs a token or proof value, prefix, or
 * length.
 */
internal fun relayHeaders(
    relay: RelayConfig,
    diagnostics: Diagnostics,
    endpointUrl: String,
): suspend () -> Map<String, String> =
    {
        diagnostics.countTokenProviderCall()
        var token: String? = null
        var proof: String? = null
        // Which provider call was in flight when the shared timeout
        // fired, so the timeout is counted against the right one.
        var proofPhase = false
        try {
            withTimeout(TOKEN_PROVIDER_TIMEOUT_MS.milliseconds) {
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
            if (proofPhase) {
                diagnostics.countDpopProofTimeout()
                proof = null
            } else {
                diagnostics.countTokenProviderTimeout()
                token = null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (proofPhase) {
                diagnostics.countDpopProofThrow()
                proof = null
            } else {
                diagnostics.countTokenProviderThrow()
                token = null
            }
        }
        buildMap {
            token?.let { put("Authorization", "Bearer $it") }
            proof?.let { put("DPoP", it) }
        }
    }

private fun io.opentelemetry.kotlin.export.OtlpHttpExporterConfigDsl.configureTlsIfNeeded(config: SpectroConfig) {
    if (config.tlsCaFile != null || config.tlsClientKeyFile != null) {
        configureTls(
            certificateFile = config.tlsCaFile,
            clientKeyFile = config.tlsClientKeyFile,
            clientCertificateFile = config.tlsClientCertFile,
        )
    }
}

private fun SamplerConfigDsl.buildSampler(
    config: SpectroConfig,
    diagnostics: Diagnostics,
): Sampler {
    val rules = config.samplingRules
    val inner = toSampler(config.sampling)
    if (rules.isEmpty()) {
        return inner
    }
    val base: Sampler =
        if (rules.dropRoutes.isEmpty() && rules.dropSpanNames.isEmpty()) {
            inner
        } else {
            composite {
                composableRuleBased {
                    for (route in rules.dropRoutes) {
                        rule(dropRoutePredicate(route, diagnostics)) { composableAlwaysOff() }
                    }
                    for (name in rules.dropSpanNames) {
                        rule(dropNamePredicate(name, diagnostics)) { composableAlwaysOff() }
                    }
                    rule(SamplingPredicate { _, _, _, _, _ -> true }) {
                        toComposable(config.sampling)
                    }
                }
            }
        }
    // End-time keep rules need the span recorded even when the
    // sampler drops it, so the processor can rescue it at span end.
    return if (rules.hasEndTimeKeepRule) alwaysRecord(base) else base
}

private fun SamplerConfigDsl.toSampler(sampling: Sampling): Sampler =
    when (sampling) {
        Sampling.AlwaysOn -> alwaysOn()
        Sampling.AlwaysOff -> alwaysOff()
        is Sampling.TraceIdRatio -> probability(sampling.ratio)
        is Sampling.ParentBased -> parentBased(root = toSampler(sampling.root))
    }

private fun SamplerConfigDsl.toComposable(sampling: Sampling): ComposableSampler =
    when (sampling) {
        Sampling.AlwaysOn -> composableAlwaysOn()
        Sampling.AlwaysOff -> composableAlwaysOff()
        is Sampling.TraceIdRatio -> composableProbability(sampling.ratio)
        is Sampling.ParentBased -> composableParentThreshold(toComposable(sampling.root))
    }

private fun dropRoutePredicate(
    route: String,
    diagnostics: Diagnostics,
): SamplingPredicate =
    SamplingPredicate { _, _, _, attributes, _ ->
        val matches = (attributes.attributes["http.route"] as? String) == route
        if (matches) {
            diagnostics.countDropRuleHit()
        }
        matches
    }

private fun dropNamePredicate(
    name: String,
    diagnostics: Diagnostics,
): SamplingPredicate =
    SamplingPredicate { _, spanName, _, _, _ ->
        val matches = spanName == name
        if (matches) {
            diagnostics.countDropRuleHit()
        }
        matches
    }

private const val TAG: String = "spectro"
private const val SHUTDOWN_TIMEOUT_MS: Long = 10_000L

/**
 * Bound on the [TokenProvider] calls inside [relayHeaders] — the
 * token, then the proof — sharing one 5-second budget. A provider
 * that takes longer degrades to a send without the missing
 * credential exactly like a null return, leaving the rest of the
 * export timeout (`timeoutMs`, default 10,000 ms) for the HTTP
 * round trip.
 */
private const val TOKEN_PROVIDER_TIMEOUT_MS: Long = 5_000L
