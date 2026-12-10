package tech.auricvex.spectro

import io.opentelemetry.kotlin.attributes.setAttributes
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.logging.Logger as OtelLogger

/** Log severity. Maps 1:1 to OTel severity numbers. */
public enum class LogLevel {
    TRACE,
    DEBUG,
    INFO,
    WARN,
    ERROR,
}

private fun LogLevel.toSeverity(): SeverityNumber =
    when (this) {
        LogLevel.TRACE -> SeverityNumber.TRACE
        LogLevel.DEBUG -> SeverityNumber.DEBUG
        LogLevel.INFO -> SeverityNumber.INFO
        LogLevel.WARN -> SeverityNumber.WARN
        LogLevel.ERROR -> SeverityNumber.ERROR
    }

/**
 * A logger for one scope. Every record goes two places:
 *
 * 1. **Logcat**, with `trace_id`/`span_id` when emitted inside a
 *    span — the bridge that makes `adb logcat` useful during a
 *    distributed trace.
 * 2. **OTel logs**, exported to the collector when an endpoint is
 *    configured (and the logs signal is enabled). Bodies and
 *    attributes are scrubbed before the record is built.
 *
 * Logcat always happens, even with no endpoint: on Android the
 * console is Logcat, and a logger that silently drops is worse than
 * a noisy one.
 */
public class SpectroLogger internal constructor(
    private val logger: OtelLogger,
    private val tag: String,
    private val redactor: BuiltInRedactor,
    private val customRedactor: Redactor?,
) {
    /** Emit a trace-level record. */
    public fun trace(
        message: String,
        attributes: Map<String, Any> = emptyMap(),
    ) {
        log(LogLevel.TRACE, message, null, attributes)
    }

    /** Emit a debug-level record. */
    public fun debug(
        message: String,
        attributes: Map<String, Any> = emptyMap(),
    ) {
        log(LogLevel.DEBUG, message, null, attributes)
    }

    /** Emit an info-level record. */
    public fun info(
        message: String,
        attributes: Map<String, Any> = emptyMap(),
    ) {
        log(LogLevel.INFO, message, null, attributes)
    }

    /** Emit a warning-level record, optionally with an exception. */
    public fun warn(
        message: String,
        error: Throwable? = null,
        attributes: Map<String, Any> = emptyMap(),
    ) {
        log(LogLevel.WARN, message, error, attributes)
    }

    /** Emit an error-level record, optionally with an exception. */
    public fun error(
        message: String,
        error: Throwable? = null,
        attributes: Map<String, Any> = emptyMap(),
    ) {
        log(LogLevel.ERROR, message, error, attributes)
    }

    /**
     * Emit a record at [level]. The body is scrubbed for secret-like
     * spans, attributes are redacted, and the current span's trace
     * and span IDs ride along in both outputs when inside a span.
     */
    public fun log(
        level: LogLevel,
        message: String,
        error: Throwable? = null,
        attributes: Map<String, Any> = emptyMap(),
    ) {
        val body = scrubBody(message)
        val redactedAttributes = redactAttributeMap(attributes, redactor, customRedactor)
        val span = CurrentSpanTracker.current()
        val correlation = span?.let { "[trace_id=${it.traceId} span_id=${it.spanId}] " } ?: ""
        val suffix = error?.let { " ${it.javaClass.simpleName}: ${redactor.scrubText(it.message ?: "")}" } ?: ""
        when (level) {
            LogLevel.TRACE, LogLevel.DEBUG -> PlatformLog.debug(logTag, "$correlation$body$suffix")
            LogLevel.INFO -> PlatformLog.info(logTag, "$correlation$body$suffix")
            LogLevel.WARN -> PlatformLog.warn(logTag, "$correlation$body$suffix")
            LogLevel.ERROR -> PlatformLog.error(logTag, "$correlation$body$suffix", error)
        }
        logger.emit(
            body = body,
            severityNumber = level.toSeverity(),
            severityText = level.name,
            exception = error,
        ) {
            setAttributes(redactedAttributes)
        }
    }

    private fun scrubBody(message: String): String {
        val scrubbed = redactor.scrubText(message)
        return customRedactor?.redact("log.body", scrubbed) ?: scrubbed
    }

    // Logcat tags are 23 characters on older Android; truncate.
    private val logTag: String get() = tag.take(MAX_TAG_LENGTH)

    private companion object {
        const val MAX_TAG_LENGTH: Int = 23
    }
}
