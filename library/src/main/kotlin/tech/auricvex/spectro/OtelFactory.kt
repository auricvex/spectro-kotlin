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
 */
internal fun buildSdk(
    config: SpectroConfig,
    redactor: BuiltInRedactor,
    diagnostics: Diagnostics,
    testMode: Boolean,
): SdkBuild {
    val tracesEndpoint = config.tracesEndpoint ?: config.endpoint
    val logsEndpoint = config.logsEndpoint ?: config.endpoint
    val willExportTraces = config.tracesEnabled && tracesEndpoint != null
    val willExportLogs = config.logsEnabled && logsEndpoint != null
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
                        val loggerExport = buildLoggerProcessor(config, testMode)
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
    val exporter: SpanExporter =
        when {
            testMode -> inMemorySpanExporter().also { testSpanExporter = it }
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
        } else if (tracesEndpoint != null) {
            batchSpanProcessor(
                exporter,
                maxQueueSize = config.batchMaxQueueSize,
                scheduleDelay = config.batchScheduleDelayMs.milliseconds,
                exportTimeout = config.timeoutMs.milliseconds,
                maxExportBatchSize = config.batchMaxExportBatchSize,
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
    testMode: Boolean,
): LoggerExport {
    val logsEndpoint = config.logsEndpoint ?: config.endpoint
    var testLogExporter: io.opentelemetry.kotlin.logging.export.InMemoryLogRecordExporter? = null
    val processor =
        when {
            testMode ->
                DirectLogRecordProcessor(
                    inMemoryLogRecordExporter().also { testLogExporter = it },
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
