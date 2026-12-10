package tech.auricvex.spectro

/**
 * How traces are sampled. Mirrors spectro (Rust) `Sampling`.
 *
 * The default is [ParentBased] over [AlwaysOn]: a root span is always
 * sampled, a child follows its parent's decision. `traceidratio` is
 * the probability sampler; `jaeger_remote` is rejected, like the Rust
 * side — it needs a collector round-trip the SDK cannot do.
 */
public sealed interface Sampling {
    /** Every span is sampled. */
    public data object AlwaysOn : Sampling

    /** No span is sampled. */
    public data object AlwaysOff : Sampling

    /**
     * Sample a span with probability [ratio], which must be between
     * 0 and 1. The decision is consistent per trace ID.
     */
    public data class TraceIdRatio(
        public val ratio: Double,
    ) : Sampling

    /**
     * A root span is decided by [root]; a child follows its parent.
     * [root] defaults to [AlwaysOn], which is the spectro default.
     */
    public data class ParentBased(
        public val root: Sampling = AlwaysOn,
    ) : Sampling
}

/**
 * One rule in [SamplingRules]. Drop rules are evaluated at span
 * start and win over the inner sampler; keep rules are evaluated at
 * span end and rescue spans the sampler dropped — a span dropped by
 * a drop rule is never rescued.
 *
 * Mirrors spectro (Rust) `Rule`, minus the parts the Kotlin SDK
 * cannot express at sampling time (see [SamplingRules]).
 */
public sealed interface SamplingRule {
    /**
     * Drop spans whose `http.route` attribute equals [route]
     * (a route pattern such as `/healthz`, never a concrete URL).
     */
    public data class DropRoute(
        public val route: String,
    ) : SamplingRule

    /** Drop spans with this exact span name. */
    public data class DropSpanName(
        public val name: String,
    ) : SamplingRule

    /**
     * Drop spans whose `http.response.status_code` falls in
     * [min]..[max] (inclusive). Evaluated at span end.
     */
    public data class DropStatusRange(
        public val min: Int,
        public val max: Int,
    ) : SamplingRule

    /**
     * Keep spans whose `http.response.status_code` falls in
     * [min]..[max] (inclusive), even when the sampler dropped them.
     * Evaluated at span end.
     */
    public data class KeepStatusRange(
        public val min: Int,
        public val max: Int,
    ) : SamplingRule

    /**
     * Keep spans slower than [thresholdMs] milliseconds, even when
     * the sampler dropped them. Evaluated at span end.
     */
    public data class KeepSlow(
        public val thresholdMs: Long,
    ) : SamplingRule

    /**
     * Keep 100% of error spans (status Error), even when the sampler
     * dropped them. Evaluated at span end. On by default — errors are
     * the spans you most want to see.
     */
    public data object KeepErrors : SamplingRule
}

/**
 * The ordered rule set wrapping the [Sampling] strategy.
 *
 * Rule-based sampling is experimental and non-spec, like the Rust
 * side (v1.1 S4). It is implemented with the OTel Kotlin SDK's
 * composable rule-based sampler for start-time rules, plus a span
 * processor for end-time rules (`KeepErrors`, `KeepSlow`,
 * `KeepStatusRange`, `DropStatusRange`) — the sampler alone cannot
 * see a span's status, duration, or response code, which only exist
 * at span end.
 */
public class SamplingRules public constructor(
    public val rules: List<SamplingRule>,
) {
    public constructor(vararg rules: SamplingRule) : this(rules.toList())

    /** True when no rule is configured. */
    public fun isEmpty(): Boolean = rules.isEmpty()

    /** Routes dropped at span start. */
    public val dropRoutes: Set<String>
        get() = rules.filterIsInstance<SamplingRule.DropRoute>().map { it.route }.toSet()

    /** Span names dropped at span start. */
    public val dropSpanNames: Set<String>
        get() = rules.filterIsInstance<SamplingRule.DropSpanName>().map { it.name }.toSet()

    /** True when any end-time keep rule is configured. */
    public val hasEndTimeKeepRule: Boolean
        get() =
            rules.any {
                it is SamplingRule.KeepErrors ||
                    it is SamplingRule.KeepSlow ||
                    it is SamplingRule.KeepStatusRange
            }

    /** True when any end-time drop rule is configured. */
    public val hasEndTimeDropRule: Boolean
        get() = rules.any { it is SamplingRule.DropStatusRange }

    /** True when [SamplingRule.KeepErrors] is configured. */
    public val keepErrors: Boolean
        get() = rules.any { it is SamplingRule.KeepErrors }

    /**
     * Validate the rules.
     *
     * @throws SpectroError.InvalidConfig on an empty route or name,
     * an inverted or out-of-range status range, or a non-positive
     * slow threshold.
     */
    @Throws(SpectroError.InvalidConfig::class)
    public fun validate() {
        for (rule in rules) {
            when (rule) {
                is SamplingRule.DropRoute -> {
                    if (rule.route.isBlank()) {
                        fail("drop_route must not be blank")
                    }
                }
                is SamplingRule.DropSpanName -> {
                    if (rule.name.isBlank()) {
                        fail("drop span name must not be blank")
                    }
                }
                is SamplingRule.DropStatusRange -> {
                    validateStatusRange(rule.min, rule.max, "drop_status_range")
                }
                is SamplingRule.KeepStatusRange -> {
                    validateStatusRange(rule.min, rule.max, "keep_status_range")
                }
                is SamplingRule.KeepSlow -> {
                    if (rule.thresholdMs <= 0) {
                        fail(
                            "keep_slow threshold must be positive, got ${rule.thresholdMs}ms",
                        )
                    }
                }
                is SamplingRule.KeepErrors -> Unit
            }
        }
    }

    private fun validateStatusRange(
        min: Int,
        max: Int,
        name: String,
    ) {
        if (min < 100 || max > 599 || min > max) {
            fail("$name must be a range inside 100..599 with min <= max, got $min..$max")
        }
    }

    /** The single throw site for rule validation errors. */
    private fun fail(message: String): Nothing = throw SpectroError.InvalidConfig(message)

    public companion object {
        /** No rules: sampling is decided by the [Sampling] strategy alone. */
        public fun empty(): SamplingRules = SamplingRules(emptyList())

        /**
         * The default rule set: keep 100% of error spans.
         * Everything else follows the [Sampling] strategy.
         */
        public fun defaults(): SamplingRules = SamplingRules(SamplingRule.KeepErrors)
    }
}
