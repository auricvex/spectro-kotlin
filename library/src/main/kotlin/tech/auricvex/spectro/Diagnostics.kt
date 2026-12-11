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
 *
 * Relay mode adds token- and proof-supply counters only — the stock
 * exporter gives the library no per-request numbers, so there are no
 * counters for requests sent, batches accepted, or batches dropped by
 * status. A relay that answers 401/429/413 is silent on the client.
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
     * newest record and never backpressures the request path: the
     * SDK's bounded channel drops on `trySend` when full, so a full
     * queue loses the newest span, not the oldest — a deviation from
     * the relay contract, accepted in relay v1 (see the README).
     */
    public val droppedByBatchQueue: Long = 0,
    /** Relay mode: times the token provider was asked for a token. */
    public val tokenProviderCalls: Long = 0,
    /** Relay mode: times the provider returned null (no token right now). */
    public val tokenProviderNulls: Long = 0,
    /** Relay mode: times the provider call timed out (5-second bound). */
    public val tokenProviderTimeouts: Long = 0,
    /** Relay mode: times the provider threw (caught; degraded to an unauthenticated send). */
    public val tokenProviderThrows: Long = 0,
    /** Relay mode: times the provider was asked for a DPoP proof (only when a token was returned). */
    public val dpopProofCalls: Long = 0,
    /** Relay mode: times the provider returned null for a proof (batch sent with Bearer only, relay 401s it). */
    public val dpopProofNulls: Long = 0,
    /** Relay mode: times the proof call timed out (5-second bound, shared with the token call). */
    public val dpopProofTimeouts: Long = 0,
    /** Relay mode: times the proof call threw (caught; batch sent with Bearer only). */
    public val dpopProofThrows: Long = 0,
)

internal class Diagnostics(
    private val onError: ((SpectroError) -> Unit)?,
) {
    private val lock = Any()
    private val errors: ArrayDeque<String> = ArrayDeque()
    private val droppedByDropRule = AtomicLong(0)
    private val rescuedSpans = AtomicLong(0)
    private val redactedAttributes = AtomicLong(0)
    private val tokenProviderCalls = AtomicLong(0)
    private val tokenProviderNulls = AtomicLong(0)
    private val tokenProviderTimeouts = AtomicLong(0)
    private val tokenProviderThrows = AtomicLong(0)
    private val dpopProofCalls = AtomicLong(0)
    private val dpopProofNulls = AtomicLong(0)
    private val dpopProofTimeouts = AtomicLong(0)
    private val dpopProofThrows = AtomicLong(0)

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

    /** Relay mode: the headers supplier asked the provider for a token. */
    fun countTokenProviderCall() {
        tokenProviderCalls.incrementAndGet()
    }

    /** Relay mode: the provider returned null — no token right now. */
    fun countTokenProviderNull() {
        tokenProviderNulls.incrementAndGet()
    }

    /** Relay mode: the provider call hit the 5-second bound. */
    fun countTokenProviderTimeout() {
        tokenProviderTimeouts.incrementAndGet()
    }

    /** Relay mode: the provider threw — caught, degraded to an unauthenticated send. */
    fun countTokenProviderThrow() {
        tokenProviderThrows.incrementAndGet()
    }

    /** Relay mode: the headers supplier asked the provider for a DPoP proof. */
    fun countDpopProofCall() {
        dpopProofCalls.incrementAndGet()
    }

    /** Relay mode: the provider returned null for a proof — no DPoP header on this request. */
    fun countDpopProofNull() {
        dpopProofNulls.incrementAndGet()
    }

    /** Relay mode: the proof call hit the 5-second bound. */
    fun countDpopProofTimeout() {
        dpopProofTimeouts.incrementAndGet()
    }

    /** Relay mode: the proof call threw — caught, no DPoP header on this request. */
    fun countDpopProofThrow() {
        dpopProofThrows.incrementAndGet()
    }

    fun snapshot(): DiagnosticsSnapshot =
        synchronized(lock) {
            DiagnosticsSnapshot(
                exportErrors = errors.toList(),
                droppedByDropRule = droppedByDropRule.get(),
                rescuedSpans = rescuedSpans.get(),
                redactedAttributes = redactedAttributes.get(),
                tokenProviderCalls = tokenProviderCalls.get(),
                tokenProviderNulls = tokenProviderNulls.get(),
                tokenProviderTimeouts = tokenProviderTimeouts.get(),
                tokenProviderThrows = tokenProviderThrows.get(),
                dpopProofCalls = dpopProofCalls.get(),
                dpopProofNulls = dpopProofNulls.get(),
                dpopProofTimeouts = dpopProofTimeouts.get(),
                dpopProofThrows = dpopProofThrows.get(),
            )
        }

    private companion object {
        const val MAX_ERRORS: Int = 100
    }
}
