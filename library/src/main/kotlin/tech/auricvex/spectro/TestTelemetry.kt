package tech.auricvex.spectro

import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.InMemoryLogRecordExporter
import io.opentelemetry.kotlin.tracing.StatusCode
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.InMemorySpanExporter

/** One span captured by [TestTelemetry], mapped off the SDK's [SpanData]. */
public data class CapturedSpan(
    public val name: String,
    public val traceId: String,
    public val spanId: String,
    /** The parent span ID, or null for a root span. */
    public val parentSpanId: String?,
    public val kind: String,
    /** `UNSET`, `OK`, or `ERROR`. */
    public val status: String,
    public val statusDescription: String?,
    public val attributes: Map<String, Any>,
    public val events: List<CapturedEvent>,
    /** Start time, nanoseconds since the Unix epoch. */
    public val startTimestampNanos: Long,
    /** End time, nanoseconds since the Unix epoch, or null for an unended span. */
    public val endTimestampNanos: Long?,
    /** Whole milliseconds from start to end, or null for an unended span. */
    public val durationMs: Long?,
)

/** One span event captured by [TestTelemetry]. */
public data class CapturedEvent(
    public val name: String,
    public val attributes: Map<String, Any>,
)

/** One log record captured by [TestTelemetry]. */
public data class CapturedLog(
    public val body: String?,
    public val severity: String?,
    public val traceId: String?,
    public val spanId: String?,
    public val attributes: Map<String, Any>,
)

/**
 * In-memory telemetry for downstream tests: assert on emitted spans,
 * logs, and metrics with no network endpoint. Mirrors spectro (Rust)
 * `TestTelemetry`.
 *
 * ```kotlin
 * val telemetry = TestTelemetry.init {
 *     serviceName = "my-service"
 * }
 * SpectroTracer… // use telemetry.tracer("test") / telemetry.logger("test")
 * val spans = telemetry.spans()
 * assertEquals(1, spans.size)
 * telemetry.shutdown()
 * ```
 *
 * Assert *before* shutting down: shutdown wipes the captured spans
 * and logs. For per-test isolation, build one [TestTelemetry] per
 * test and shut it down in the test's teardown. A [TestTelemetry]
 * never touches the [Spectro] singleton, so production init state
 * is unaffected — but two live SDK instances share one process-wide
 * context storage, so do not mix them in one test.
 */
public class TestTelemetry private constructor(
    internal val guard: Guard,
    private val spanExporter: InMemorySpanExporter,
    private val logExporter: InMemoryLogRecordExporter,
) {
    /** A tracer wired to the in-memory exporters. */
    public fun tracer(name: String): SpectroTracer = guard.tracer(name)

    /** A logger wired to the in-memory exporters. */
    public fun logger(name: String): SpectroLogger = guard.logger(name)

    /** The metrics handle; read with [metricsSnapshot]. */
    public fun metrics(): Metrics = guard.metrics()

    /** A snapshot of spans exported since the last [reset]. */
    public fun spans(): List<CapturedSpan> = spanExporter.exportedSpans.map { it.toCaptured() }

    /** A snapshot of log records exported since the last [reset]. */
    public fun logs(): List<CapturedLog> = logExporter.exportedLogRecords.map { it.toCaptured() }

    /** A snapshot of recorded metric series. */
    public fun metricsSnapshot(): List<MetricPoint> = guard.metrics().snapshot()

    /** Diagnostics: export errors, rule drops, rescues, redactions. */
    public fun diagnostics(): DiagnosticsSnapshot = guard.diagnostics()

    /** Flush the harness: exports everything buffered so far. Call before asserting. */
    public fun flush(): FlushReport = guard.flush()

    /** Clear captured spans, logs, and metrics. The harness keeps running. */
    public fun reset() {
        spanExporter.reset()
        logExporter.reset()
        guard.metrics().reset()
    }

    /** Flush, then stop the harness. Assert before calling this. */
    public fun shutdown(): FlushReport = guard.shutdown()

    public companion object {
        /**
         * Build a harness from a builder lambda. Sampling, redaction,
         * and propagation all apply exactly as in production — a
         * rule-based sampling test asserts on real behaviour.
         */
        public fun init(block: ConfigBuilder.() -> Unit = {}): TestTelemetry = init(ConfigBuilder().apply(block).build())

        /** Build a harness from a resolved [SpectroConfig]. */
        public fun init(config: SpectroConfig): TestTelemetry {
            val redactor = BuiltInRedactor(config.redactionMode, config.allowFields)
            val diagnostics = Diagnostics(config.onError)
            val store = MetricStore()
            val sdkBuild = buildSdk(config, redactor, diagnostics, testMode = true)
            val metrics =
                Metrics(
                    meterProvider = sdkBuild.sdk.meterProvider,
                    redactor = redactor,
                    customRedactor = config.customRedactor,
                    store = store,
                    enabled = config.metricsEnabled,
                )
            val guard =
                Guard(
                    sdk = sdkBuild.sdk,
                    sdkBuild = sdkBuild,
                    config = config,
                    metricsHandle = metrics,
                    diagnostics = diagnostics,
                )
            val spanExporter =
                sdkBuild.spanExporter
                    ?: throw SpectroError.InvalidConfig("test harness could not capture spans")
            val logExporter =
                sdkBuild.logExporter
                    ?: throw SpectroError.InvalidConfig("test harness could not capture logs")
            return TestTelemetry(guard, spanExporter, logExporter)
        }
    }
}

private fun SpanData.toCaptured(): CapturedSpan {
    val end = endTimestamp
    return CapturedSpan(
        name = name,
        traceId = spanContext.traceId,
        spanId = spanContext.spanId,
        parentSpanId = if (parent.isValid) parent.spanId else null,
        kind = spanKind.name,
        status =
            when (status.statusCode) {
                StatusCode.UNSET -> "UNSET"
                StatusCode.OK -> "OK"
                StatusCode.ERROR -> "ERROR"
            },
        statusDescription = status.description,
        attributes = attributes,
        events = events.map { CapturedEvent(it.name, it.attributes) },
        startTimestampNanos = startTimestamp,
        endTimestampNanos = end,
        durationMs = end?.let { (it - startTimestamp) / 1_000_000L },
    )
}

private fun LogRecordData.toCaptured(): CapturedLog =
    CapturedLog(
        body = body?.toString(),
        severity = severityNumber?.name,
        traceId = if (spanContext.isValid) spanContext.traceId else null,
        spanId = if (spanContext.isValid) spanContext.spanId else null,
        attributes = attributes,
    )
