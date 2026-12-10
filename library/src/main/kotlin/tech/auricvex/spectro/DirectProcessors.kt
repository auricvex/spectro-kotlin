package tech.auricvex.spectro

import io.opentelemetry.kotlin.InstrumentationScopeInfo
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import io.opentelemetry.kotlin.tracing.export.SpanExporter
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Synchronous span/log processors, used only in test mode
 * ([TestTelemetry]).
 *
 * The SDK's simple processors export on a launched coroutine that
 * `forceFlush()` does not join, so a span is not guaranteed to be
 * in the in-memory exporter when `flush()` returns — tests would
 * race. These export inline on `onEnd`/`onEmit` instead, so
 * captured telemetry is visible the moment the span ends or the
 * log is emitted. Production keeps the SDK's async processors.
 * Failures propagate to the SDK's own processor guard, which
 * reports them through the error handler like any other
 * processor failure.
 */
internal class DirectSpanProcessor(
    private val exporter: SpanExporter,
) : SpanProcessor {
    private val exportMutex = Mutex()

    override fun onStart(
        span: ReadWriteSpan,
        parentContext: Context,
    ) = Unit

    override fun onEnding(span: ReadWriteSpan) = Unit

    override fun onEnd(span: ReadableSpan) {
        if (!span.spanContext.traceFlags.isSampled) {
            return
        }
        runBlocking(Dispatchers.IO) {
            exportMutex.withLock {
                exporter.export(listOf(span))
            }
        }
    }

    override suspend fun forceFlush(): OperationResultCode = exporter.forceFlush()

    override suspend fun shutdown(): OperationResultCode = exporter.shutdown()
}

internal class DirectLogRecordProcessor(
    private val exporter: LogRecordExporter,
) : LogRecordProcessor {
    private val exportMutex = Mutex()

    override fun onEmit(
        log: ReadWriteLogRecord,
        context: Context,
    ) {
        val data = log.toLogRecordData()
        runBlocking(Dispatchers.IO) {
            exportMutex.withLock {
                exporter.export(listOf(data))
            }
        }
    }

    override fun enabled(
        context: Context,
        instrumentationScopeInfo: InstrumentationScopeInfo,
        severityNumber: SeverityNumber?,
        eventName: String?,
    ): Boolean = true

    override suspend fun forceFlush(): OperationResultCode = exporter.forceFlush()

    override suspend fun shutdown(): OperationResultCode = exporter.shutdown()
}
