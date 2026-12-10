package tech.auricvex.spectro

import io.opentelemetry.kotlin.OpenTelemetrySdk
import io.opentelemetry.kotlin.attributes.setAttributes
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.currentContext
import io.opentelemetry.kotlin.propagation.TextMapGetter
import io.opentelemetry.kotlin.tracing.StatusData
import io.opentelemetry.kotlin.tracing.Span as OtelSpan
import io.opentelemetry.kotlin.tracing.SpanKind as OtelSpanKind
import io.opentelemetry.kotlin.tracing.Tracer as OtelTracer

/** The kind of a span. Mirrors the OTel span kinds. */
public enum class SpanKind {
    INTERNAL,
    SERVER,
    CLIENT,
    PRODUCER,
    CONSUMER,
}

private fun SpanKind.toOtel(): OtelSpanKind =
    when (this) {
        SpanKind.INTERNAL -> OtelSpanKind.INTERNAL
        SpanKind.SERVER -> OtelSpanKind.SERVER
        SpanKind.CLIENT -> OtelSpanKind.CLIENT
        SpanKind.PRODUCER -> OtelSpanKind.PRODUCER
        SpanKind.CONSUMER -> OtelSpanKind.CONSUMER
    }

/**
 * A tracer for one instrumentation scope. Spans are created through
 * here so attributes are redacted and errors recorded the spectro
 * way; the raw OTel tracer is never exposed.
 */
public class SpectroTracer internal constructor(
    private val tracer: OtelTracer,
    private val redactor: BuiltInRedactor,
    private val customRedactor: Redactor?,
    private val sdk: OpenTelemetrySdk,
) {
    /**
     * Start a span. The span is current only if you make it so —
     * use [span] for the common case, or [SpectroSpan.makeCurrent].
     * The parent is the current span when one exists, or [parent]
     * when given.
     */
    public fun startSpan(
        name: String,
        kind: SpanKind = SpanKind.INTERNAL,
        attributes: Map<String, Any> = emptyMap(),
        parent: SpectroSpan? = null,
    ): SpectroSpan {
        val parentContext = parent?.contextWithSpan()
        val otelSpan =
            tracer.startSpan(
                name = name,
                parentContext = parentContext,
                spanKind = kind.toOtel(),
            ) {
                setAttributes(redactAttributeMap(attributes, redactor, customRedactor))
            }
        return SpectroSpan(otelSpan, redactor, customRedactor)
    }

    /**
     * Start a span whose parent is extracted from [parentHeaders]
     * (W3C `traceparent`/`tracestate` + Baggage, or B3 when the
     * config enables it). For work that continues a trace from
     * another process — a push notification, a deep link, a queued
     * job — where the headers travel with the work.
     */
    public fun startSpan(
        name: String,
        kind: SpanKind = SpanKind.INTERNAL,
        attributes: Map<String, Any> = emptyMap(),
        parentHeaders: Map<String, String>,
    ): SpectroSpan {
        val parentContext = sdk.propagator.extract(currentContext(), parentHeaders, MAP_GETTER)
        val otelSpan =
            tracer.startSpan(
                name = name,
                parentContext = parentContext,
                spanKind = kind.toOtel(),
            ) {
                setAttributes(redactAttributeMap(attributes, redactor, customRedactor))
            }
        return SpectroSpan(otelSpan, redactor, customRedactor)
    }

    /**
     * Run [block] inside a span named [name], ending the span when
     * the block returns. The span is current for the block, so nested
     * spans parent to it and logs inside it carry its trace ID. If
     * the block throws an [Exception], it is recorded on the span,
     * the status is set to Error, and the exception is rethrown.
     * (JVM `Error`s propagate unrecorded.)
     */
    public fun <T> span(
        name: String,
        kind: SpanKind = SpanKind.INTERNAL,
        attributes: Map<String, Any> = emptyMap(),
        block: (SpectroSpan) -> T,
    ): T {
        val span = startSpan(name, kind, attributes)
        val scope = span.makeCurrent()
        try {
            val result = block(span)
            // Only mark success when the block did not already record
            // an error: the SDK lets a later Ok overwrite an Error.
            if (!span.errorRecorded) {
                span.setStatusOk()
            }
            return result
        } catch (e: Exception) {
            span.recordError(e)
            throw e
        } finally {
            scope.close()
            span.end()
        }
    }

    private companion object {
        val MAP_GETTER: TextMapGetter<Map<String, String>> =
            object : TextMapGetter<Map<String, String>> {
                override fun get(
                    carrier: Map<String, String>,
                    key: String,
                ): String? = carrier[key]

                override fun getAll(
                    carrier: Map<String, String>,
                    key: String,
                ): List<String> = carrier[key]?.let { listOf(it) } ?: emptyList()

                override fun keys(carrier: Map<String, String>): Collection<String> = carrier.keys
            }
    }
}

/**
 * A span. Attributes set here are redacted before they reach the
 * SDK; [recordError] sets the status to Error and adds a real OTel
 * `exception` event.
 */
public class SpectroSpan internal constructor(
    internal val otelSpan: OtelSpan,
    private val redactor: BuiltInRedactor,
    private val customRedactor: Redactor?,
) : AutoCloseable {
    /** The trace ID (hex), shared by every span in the trace. */
    public val traceId: String get() = otelSpan.spanContext.traceId

    /** The span ID (hex). */
    public val spanId: String get() = otelSpan.spanContext.spanId

    /** True while the span is recording. */
    public val isRecording: Boolean get() = otelSpan.isRecording()

    /** True once [recordError] or [setStatusError] has marked this span failed. */
    internal var errorRecorded: Boolean = false
        private set

    /** Set a string attribute, redacted first. */
    public fun setAttribute(
        key: String,
        value: String,
    ) {
        val redacted =
            customRedactor?.redact(key, redactor.redact(key, value))
                ?: redactor.redact(key, value)
        otelSpan.setStringAttribute(key, redacted)
    }

    /** Set a long attribute. A card-like value is destroyed, not recorded. */
    public fun setAttribute(
        key: String,
        value: Long,
    ) {
        if (redactor.redactLong(key, value) != null) {
            otelSpan.setLongAttribute(key, value)
        }
    }

    /** Set a double attribute. */
    public fun setAttribute(
        key: String,
        value: Double,
    ) {
        otelSpan.setDoubleAttribute(key, value)
    }

    /** Set a boolean attribute. */
    public fun setAttribute(
        key: String,
        value: Boolean,
    ) {
        otelSpan.setBooleanAttribute(key, value)
    }

    /** Set several attributes at once, redacted first. */
    public fun setAttributes(attributes: Map<String, Any>) {
        otelSpan.setAttributes(redactAttributeMap(attributes, redactor, customRedactor))
    }

    /** Add an event with redacted attributes. */
    public fun addEvent(
        name: String,
        attributes: Map<String, Any> = emptyMap(),
    ) {
        val redacted = redactAttributeMap(attributes, redactor, customRedactor)
        otelSpan.addEvent(name) {
            setAttributes(redacted)
        }
    }

    /**
     * Record [error] on the span: status Error, a real OTel
     * `exception` event (`exception.message`, `exception.type`,
     * `exception.stacktrace`), and the `error.type` attribute.
     * Recording is span-only: log the error at the call site if it
     * belongs in logs.
     */
    public fun recordError(
        error: Throwable,
        attributes: Map<String, Any> = emptyMap(),
    ) {
        val redacted = redactAttributeMap(attributes, redactor, customRedactor)
        val stacktrace = error.stackTraceToString().take(MAX_STACKTRACE_CHARS)
        otelSpan.addEvent("exception") {
            setStringAttribute("exception.type", error.javaClass.name)
            error.message?.let { setStringAttribute("exception.message", redactor.scrubText(it)) }
            setStringAttribute("exception.stacktrace", redactor.scrubText(stacktrace))
            setAttributes(redacted)
        }
        otelSpan.setStringAttribute("error.type", error.javaClass.name)
        otelSpan.setStatus(StatusData.Error(error.message))
        errorRecorded = true
    }

    /** Mark the span successful. */
    public fun setStatusOk() {
        otelSpan.setStatus(StatusData.Ok)
    }

    /** Mark the span failed, with an optional description. */
    public fun setStatusError(message: String?) {
        otelSpan.setStatus(StatusData.Error(message))
        errorRecorded = true
    }

    /**
     * Make this span current until the returned scope is closed.
     * Spans started while it is current parent to it, and logs
     * emitted while it is current carry its trace and span IDs.
     * Always close the scope — use `use { }` or a `try/finally`.
     */
    public fun makeCurrent(): AutoCloseable {
        val scope = currentContext().storeSpan(otelSpan).attach()
        CurrentSpanTracker.push(this)
        var closed = false
        return AutoCloseable {
            if (!closed) {
                closed = true
                scope.detach()
                CurrentSpanTracker.pop(this)
            }
        }
    }

    /** End the span. */
    public fun end() {
        otelSpan.end()
    }

    /** [end]. */
    public override fun close() {
        end()
    }

    internal fun contextWithSpan(): Context = currentContext().storeSpan(otelSpan)

    private companion object {
        const val MAX_STACKTRACE_CHARS: Int = 4_000
    }
}

/**
 * The span current on this thread, for log correlation. The OTel
 * SDK's context storage is process-wide and has no public "current
 * span" read, so spectro tracks what it made current itself.
 * Best-effort: only spans made current through [SpectroSpan.makeCurrent]
 * or [SpectroTracer.span] appear here.
 */
internal object CurrentSpanTracker {
    private val current = ThreadLocal<ArrayDeque<SpectroSpan>>()

    fun push(span: SpectroSpan) {
        val stack = current.get() ?: ArrayDeque<SpectroSpan>().also { current.set(it) }
        stack.addLast(span)
    }

    fun pop(span: SpectroSpan) {
        val stack = current.get() ?: return
        // Normally the span is on top; remove it wherever it is so a
        // leaked scope cannot wedge the stack.
        stack.remove(span)
        if (stack.isEmpty()) {
            current.remove()
        }
    }

    fun current(): SpectroSpan? = current.get()?.lastOrNull()
}
