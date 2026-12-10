package tech.auricvex.spectro

import io.opentelemetry.kotlin.OpenTelemetrySdk
import io.opentelemetry.kotlin.export.OperationResultCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What [Guard.flush] / [Guard.shutdown] report: whether the flush
 * succeeded, the first error the SDK reported (if any), and the
 * diagnostics snapshot at that moment.
 */
public data class FlushReport(
    /** True when every provider flushed without error. */
    public val success: Boolean,
    /** The first export/shutdown error reported, if any. */
    public val firstError: String?,
    /** Diagnostics at the time of the flush. */
    public val diagnostics: DiagnosticsSnapshot,
)

/**
 * A live spectro installation. Owns the OpenTelemetry SDK instance
 * and its providers; [shutdown] flushes all three signals and
 * reports the first export error, like spectro (Rust)
 * `Guard::shutdown`.
 *
 * Android has no process shutdown, so also flush on app background
 * — see [Spectro.autoFlushOnBackground] — or call [flush] yourself
 * at a natural boundary (e.g. before uploading a file).
 */
public class Guard internal constructor(
    internal val sdk: OpenTelemetrySdk,
    internal val sdkBuild: SdkBuild,
    /** The resolved config this guard was built from. */
    public val config: SpectroConfig,
    private val metricsHandle: Metrics,
    private val diagnostics: Diagnostics,
    private val onShutdown: ((Guard) -> Unit)? = null,
) : AutoCloseable {
    private val shutdownState = AtomicBoolean(false)

    /** The service name this guard reports as. */
    public val serviceName: String get() = config.serviceName

    /** True when at least one signal exports to an OTLP endpoint or through the relay. */
    public val exporting: Boolean
        get() =
            (config.tracesEnabled && ((config.tracesEndpoint ?: config.endpoint) != null || config.relay != null)) ||
                (config.logsEnabled && ((config.logsEndpoint ?: config.endpoint) != null || config.relay != null))

    /** True after [shutdown] has run. Telemetry recorded afterwards is dropped. */
    public val isShutdown: Boolean get() = shutdownState.get()

    /** A tracer for the instrumentation scope [name]. */
    public fun tracer(name: String): SpectroTracer =
        SpectroTracer(
            sdk.tracerProvider.getTracer(name, Spectro.VERSION),
            redactor = redactor,
            customRedactor = config.customRedactor,
            sdk = sdk,
        )

    /** A logger for the scope [name]. Writes to Logcat and emits OTel log records. */
    public fun logger(name: String): SpectroLogger =
        SpectroLogger(
            sdk.loggerProvider.getLogger(name, Spectro.VERSION),
            tag = name,
            redactor = redactor,
            customRedactor = config.customRedactor,
        )

    /** The metrics handle: counters, gauges, histograms, up-down counters. */
    public fun metrics(): Metrics = metricsHandle

    /** Diagnostics: export errors, rule drops, rescues, redactions. */
    public fun diagnostics(): DiagnosticsSnapshot = diagnostics.snapshot()

    /**
     * Flush all three signals (traces, logs, and metrics) and report
     * the first export error. The SDK keeps running.
     *
     * Blocking: call [flushAsync] from a coroutine instead.
     */
    public fun flush(): FlushReport = runBlocking(Dispatchers.IO) { flushAsync() }

    /** [flush], as a suspend function. */
    public suspend fun flushAsync(): FlushReport {
        if (isShutdown) {
            return FlushReport(
                success = false,
                firstError = "guard is shut down",
                diagnostics = diagnostics.snapshot(),
            )
        }
        val result =
            try {
                sdk.forceFlush()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                diagnostics.reportError("flush failed: ${e.message}")
                OperationResultCode.Failure
            }
        val snapshot = diagnostics.snapshot()
        return FlushReport(
            success = result == OperationResultCode.Success,
            firstError =
                snapshot.exportErrors.firstOrNull()
                    ?: if (result != OperationResultCode.Success) "flush returned $result" else null,
            diagnostics = snapshot,
        )
    }

    /**
     * Flush, then stop the SDK. Idempotent. Telemetry recorded
     * afterwards is dropped.
     *
     * Blocking: call [shutdownAsync] from a coroutine instead.
     */
    public fun shutdown(): FlushReport = runBlocking(Dispatchers.IO) { shutdownAsync() }

    /** [shutdown], as a suspend function. */
    public suspend fun shutdownAsync(): FlushReport {
        if (!shutdownState.compareAndSet(false, true)) {
            return FlushReport(
                success = true,
                firstError = null,
                diagnostics = diagnostics.snapshot(),
            )
        }
        val result =
            try {
                sdk.shutdown()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                diagnostics.reportError("shutdown failed: ${e.message}")
                OperationResultCode.Failure
            }
        onShutdown?.invoke(this)
        val snapshot = diagnostics.snapshot()
        return FlushReport(
            success = result == OperationResultCode.Success,
            firstError =
                snapshot.exportErrors.firstOrNull()
                    ?: if (result != OperationResultCode.Success) "shutdown returned $result" else null,
            diagnostics = snapshot,
        )
    }

    /** [shutdown]. */
    public override fun close() {
        shutdown()
    }

    internal val redactor: BuiltInRedactor = BuiltInRedactor(config.redactionMode, config.allowFields)
}
