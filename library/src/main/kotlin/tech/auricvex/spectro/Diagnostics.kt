package tech.auricvex.spectro

import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong

/**
 * What the SDK reported while running, plus what spectro itself
 * counted. Mirrors spectro (Rust) `Guard::stats()` and the
 * `on_error` callback.
 *
 * Known gap (SDK 0.11.0): batch-processor queue drops are not
 * programmatically readable — the SDK exposes no counter for them,
 * so [DiagnosticsSnapshot.droppedByBatchQueue] is always 0. What is
 * counted here is real: export errors the SDK reported, spans
 * dropped by spectro's own drop rules, spans rescued by end-time
 * keep rules, and attributes redacted at span end.
 */
public data class DiagnosticsSnapshot(
    /** Export/shutdown errors the SDK reported, oldest first, capped at 100. */
    public val exportErrors: List<String>,
    /** Spans dropped by a spectro drop rule (`DropRoute` / `DropSpanName`). */
    public val droppedByDropRule: Long,
    /** Non-sampled spans rescued at span end by a keep rule (`KeepErrors` et al). */
    public val rescuedSpans: Long,
    /** Span attributes redacted at span end before export. */
    public val redactedAttributes: Long,
    /**
     * Spans the batch processor's queue dropped. Always 0 on SDK
     * 0.11.0 — the SDK exposes no counter. A full queue drops the
     * record and never backpressures the request path.
     */
    public val droppedByBatchQueue: Long = 0,
)

internal class Diagnostics(
    private val onError: ((SpectroError) -> Unit)?,
) {
    private val lock = Any()
    private val errors: ArrayDeque<String> = ArrayDeque()
    private val droppedByDropRule = AtomicLong(0)
    private val rescuedSpans = AtomicLong(0)
    private val redactedAttributes = AtomicLong(0)

    fun reportError(message: String) {
        synchronized(lock) {
            if (errors.size >= MAX_ERRORS) {
                errors.removeFirst()
            }
            errors.addLast(message)
        }
        try {
            onError?.invoke(SpectroError.Export(message))
        } catch (_: Exception) {
            // The callback must not throw; telemetry never destabilizes the host app.
        }
    }

    fun countDropRuleHit() {
        droppedByDropRule.incrementAndGet()
    }

    fun countRescuedSpan() {
        rescuedSpans.incrementAndGet()
    }

    fun countRedactedAttribute() {
        redactedAttributes.incrementAndGet()
    }

    fun snapshot(): DiagnosticsSnapshot =
        synchronized(lock) {
            DiagnosticsSnapshot(
                exportErrors = errors.toList(),
                droppedByDropRule = droppedByDropRule.get(),
                rescuedSpans = rescuedSpans.get(),
                redactedAttributes = redactedAttributes.get(),
            )
        }

    private companion object {
        const val MAX_ERRORS: Int = 100
    }
}
