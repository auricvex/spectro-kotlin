package tech.auricvex.spectro

import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.StatusCode
import io.opentelemetry.kotlin.tracing.export.SpanExporter
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

/**
 * The processor between the SDK and the real (batch/simple) processor.
 * Two jobs, both invisible to the caller:
 *
 * 1. **Redaction at span end.** [onEnding] scrubs string attributes
 *    (and destroys card-like long values) before the SDK snapshots
 *    the span, so nothing secret reaches the exporter — including
 *    attributes set by code that bypassed [SpectroSpan]. Span-event
 *    and link attributes cannot be rewritten here (they are immutable
 *    once added), so those are redacted at creation time instead.
 * 2. **End-time sampling rules.** The sampler can only see a span at
 *    creation, when its status, duration, and response code do not
 *    exist yet. Spans the sampler dropped arrive here as
 *    record-only; [onEnd] rescues the ones a keep rule
 *    (`KeepErrors`, `KeepSlow`, `KeepStatusRange`) claims, by
 *    exporting them directly, and drops the rest. A span dropped by
 *    a start-time drop rule is never rescued.
 */
internal class SpectroSpanProcessor(
    private val delegate: SpanProcessor,
    private val rescueExporter: SpanExporter?,
    private val redactor: BuiltInRedactor,
    private val customRedactor: Redactor?,
    private val rules: SamplingRules,
    private val diagnostics: Diagnostics,
) : SpanProcessor {
    override fun onStart(
        span: ReadWriteSpan,
        parentContext: Context,
    ) {
        delegate.onStart(span, parentContext)
    }

    override fun onEnding(span: ReadWriteSpan) {
        redactAttributes(span)
        delegate.onEnding(span)
    }

    override fun onEnd(span: ReadableSpan) {
        if (span.spanContext.traceFlags.isSampled) {
            delegate.onEnd(span)
            return
        }
        if (rescueExporter != null && shouldRescue(span)) {
            rescue(span)
            return
        }
        // Not sampled and not rescued: dropped. (The sampler counts
        // drop-rule hits itself; ordinary ratio drops are not errors.)
    }

    override suspend fun forceFlush(): OperationResultCode = delegate.forceFlush()

    override suspend fun shutdown(): OperationResultCode = delegate.shutdown()

    private fun redactAttributes(span: ReadWriteSpan) {
        for ((key, value) in span.attributes) {
            when (value) {
                is String -> {
                    val redacted = redact(key, value)
                    if (redacted != value) {
                        span.setStringAttribute(key, redacted)
                        diagnostics.countRedactedAttribute()
                    }
                }
                is Long -> {
                    if (redactor.redactLong(key, value) == null) {
                        // Attributes cannot be removed; destroy the value.
                        span.setLongAttribute(key, 0L)
                        diagnostics.countRedactedAttribute()
                    }
                }
            }
        }
    }

    private fun redact(
        field: String,
        value: String,
    ): String {
        val builtIn = redactor.redact(field, value)
        return customRedactor?.redact(field, builtIn) ?: builtIn
    }

    private fun shouldRescue(span: ReadableSpan): Boolean {
        // Drop rules win, even over keep rules.
        if (blockedByDropRule(span)) {
            return false
        }
        return keptByError(span) || keptBySlow(span) || keptByStatus(span)
    }

    private fun blockedByDropRule(span: ReadableSpan): Boolean {
        val code = statusCode(span) ?: return false
        return rules.rules.any { rule ->
            rule is SamplingRule.DropStatusRange && code in rule.min..rule.max
        }
    }

    private fun keptByError(span: ReadableSpan): Boolean = rules.keepErrors && span.status.statusCode == StatusCode.ERROR

    private fun keptBySlow(span: ReadableSpan): Boolean {
        val end = span.endTimestamp ?: return false
        return rules.rules.any { rule ->
            rule is SamplingRule.KeepSlow &&
                end - span.startTimestamp >= rule.thresholdMs * 1_000_000L
        }
    }

    private fun keptByStatus(span: ReadableSpan): Boolean {
        val code = statusCode(span) ?: return false
        return rules.rules.any { rule ->
            rule is SamplingRule.KeepStatusRange && code in rule.min..rule.max
        }
    }

    private fun statusCode(span: ReadableSpan): Int? =
        (span.attributes["http.response.status_code"] as? Long)?.toInt()
            ?: (span.attributes["http.response.status_code"] as? Int)

    private fun rescue(span: ReadableSpan) {
        val exporter = rescueExporter ?: return
        val result =
            try {
                runBlocking(Dispatchers.IO) {
                    withTimeoutOrNull(RESCUE_TIMEOUT_MS.milliseconds) {
                        exporter.export(listOf(span.toSpanData()))
                    }
                }
            } catch (e: Exception) {
                diagnostics.reportError("failed to export rescued span '${span.name}': ${e.message}")
                return
            }
        when {
            result == null -> {
                diagnostics.reportError("timed out exporting rescued span '${span.name}'")
            }
            result != OperationResultCode.Success -> {
                diagnostics.reportError("failed to export rescued span '${span.name}': $result")
            }
            else -> diagnostics.countRescuedSpan()
        }
    }

    private companion object {
        const val RESCUE_TIMEOUT_MS: Long = 5_000L
    }
}
