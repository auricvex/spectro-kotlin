package tech.auricvex.spectro

import io.opentelemetry.kotlin.attributes.setAttributes
import io.opentelemetry.kotlin.metrics.Meter as OtelMeter

/**
 * The metrics handle, from [Guard.metrics].
 *
 * Instruments record into the OTel SDK's meter *and* into an
 * in-process store ([snapshot]) that [TestTelemetry] reads.
 *
 * **Known gap — OTel Kotlin SDK 0.11.0 has no metric export.**
 * There is no metric reader, no periodic reader, and no OTLP metric
 * exporter in the SDK, and its public `Meter` API has no synchronous
 * counter or histogram factory at all. So in 0.1.0 no metric can
 * leave the process: gauges and up-down counters are recorded in
 * the SDK's storage, counters and histograms are recorded in
 * spectro's own store, and everything is visible in [snapshot] and
 * in tests. When the SDK ships a reader, these instruments will
 * export without an API change — the names, units, and descriptions
 * are already the OTel ones.
 */
public class Metrics internal constructor(
    private val meterProvider: io.opentelemetry.kotlin.metrics.MeterProvider?,
    private val redactor: BuiltInRedactor,
    private val customRedactor: Redactor?,
    private val store: MetricStore,
    private val enabled: Boolean,
) {
    /** A named instrumentation scope. Measurements from different meters are separate series. */
    public fun meter(name: String): MeterHandle {
        require(name.isNotBlank()) { "meter name must not be blank" }
        return MeterHandle(
            otelMeter = meterProvider?.getMeter(name, Spectro.VERSION),
            redactor = redactor,
            customRedactor = customRedactor,
            store = store,
            enabled = enabled,
        )
    }

    /** A monotonically increasing sum. Recorded in-process only in 0.1.0 (see [Metrics]). */
    public fun longCounter(
        name: String,
        unit: String? = null,
        description: String? = null,
    ): LongCounter = meter(DEFAULT_METER_NAME).longCounter(name, unit, description)

    /** A monotonically increasing sum. Recorded in-process only in 0.1.0 (see [Metrics]). */
    public fun doubleCounter(
        name: String,
        unit: String? = null,
        description: String? = null,
    ): DoubleCounter = meter(DEFAULT_METER_NAME).doubleCounter(name, unit, description)

    /** A current value. Recorded in the SDK meter and in-process. */
    public fun longGauge(
        name: String,
        unit: String? = null,
        description: String? = null,
    ): LongGauge = meter(DEFAULT_METER_NAME).longGauge(name, unit, description)

    /** A current value. Recorded in the SDK meter and in-process. */
    public fun doubleGauge(
        name: String,
        unit: String? = null,
        description: String? = null,
    ): DoubleGauge = meter(DEFAULT_METER_NAME).doubleGauge(name, unit, description)

    /** An additive value that goes up and down. Recorded in the SDK meter and in-process. */
    public fun longUpDownCounter(
        name: String,
        unit: String? = null,
        description: String? = null,
    ): LongUpDownCounter = meter(DEFAULT_METER_NAME).longUpDownCounter(name, unit, description)

    /** An additive value that goes up and down. Recorded in the SDK meter and in-process. */
    public fun doubleUpDownCounter(
        name: String,
        unit: String? = null,
        description: String? = null,
    ): DoubleUpDownCounter = meter(DEFAULT_METER_NAME).doubleUpDownCounter(name, unit, description)

    /** A distribution of values. Recorded in-process only in 0.1.0 (see [Metrics]). */
    public fun longHistogram(
        name: String,
        unit: String? = null,
        description: String? = null,
    ): LongHistogram = meter(DEFAULT_METER_NAME).longHistogram(name, unit, description)

    /** A distribution of values. Recorded in-process only in 0.1.0 (see [Metrics]). */
    public fun doubleHistogram(
        name: String,
        unit: String? = null,
        description: String? = null,
    ): DoubleHistogram = meter(DEFAULT_METER_NAME).doubleHistogram(name, unit, description)

    /**
     * A snapshot of every recorded series: one point per
     * (instrument, attributes) combination. Counters and histograms
     * report the sum, gauges the last value, up-down counters the
     * running total; [MetricPoint.count] is the observation count.
     */
    public fun snapshot(): List<MetricPoint> = store.snapshot()

    /** Series dropped because the store hit its cardinality cap. */
    public val droppedSeries: Long get() = store.droppedSeries

    /** Clear the in-process store. Test support; production code rarely needs it. */
    public fun reset() {
        store.reset()
    }

    private companion object {
        const val DEFAULT_METER_NAME: String = "tech.auricvex.spectro"
    }
}

/** A named meter: the same eight factories as [Metrics], under one instrumentation scope. */
public class MeterHandle internal constructor(
    private val otelMeter: OtelMeter?,
    private val redactor: BuiltInRedactor,
    private val customRedactor: Redactor?,
    private val store: MetricStore,
    private val enabled: Boolean,
) {
    public fun longCounter(
        name: String,
        unit: String? = null,
        description: String? = null,
    ): LongCounter {
        requireName(name)
        if (!enabled) {
            return NoOpLongCounter
        }
        return StoreLongCounter(name, unit, description, store, redactor, customRedactor)
    }

    public fun doubleCounter(
        name: String,
        unit: String? = null,
        description: String? = null,
    ): DoubleCounter {
        requireName(name)
        if (!enabled) {
            return NoOpDoubleCounter
        }
        return StoreDoubleCounter(name, unit, description, store, redactor, customRedactor)
    }

    public fun longGauge(
        name: String,
        unit: String? = null,
        description: String? = null,
    ): LongGauge {
        requireName(name)
        if (!enabled) {
            return NoOpLongGauge
        }
        val sdkGauge = otelMeter?.createLongGauge(name, unit, description)
        return SdkLongGauge(name, unit, description, sdkGauge, store, redactor, customRedactor)
    }

    public fun doubleGauge(
        name: String,
        unit: String? = null,
        description: String? = null,
    ): DoubleGauge {
        requireName(name)
        if (!enabled) {
            return NoOpDoubleGauge
        }
        val sdkGauge = otelMeter?.createDoubleGauge(name, unit, description)
        return SdkDoubleGauge(name, unit, description, sdkGauge, store, redactor, customRedactor)
    }

    public fun longUpDownCounter(
        name: String,
        unit: String? = null,
        description: String? = null,
    ): LongUpDownCounter {
        requireName(name)
        if (!enabled) {
            return NoOpLongUpDownCounter
        }
        val sdkCounter = otelMeter?.createLongUpDownCounter(name, unit, description)
        return SdkLongUpDownCounter(name, unit, description, sdkCounter, store, redactor, customRedactor)
    }

    public fun doubleUpDownCounter(
        name: String,
        unit: String? = null,
        description: String? = null,
    ): DoubleUpDownCounter {
        requireName(name)
        if (!enabled) {
            return NoOpDoubleUpDownCounter
        }
        val sdkCounter = otelMeter?.createDoubleUpDownCounter(name, unit, description)
        return SdkDoubleUpDownCounter(name, unit, description, sdkCounter, store, redactor, customRedactor)
    }

    public fun longHistogram(
        name: String,
        unit: String? = null,
        description: String? = null,
    ): LongHistogram {
        requireName(name)
        if (!enabled) {
            return NoOpLongHistogram
        }
        return StoreLongHistogram(name, unit, description, store, redactor, customRedactor)
    }

    public fun doubleHistogram(
        name: String,
        unit: String? = null,
        description: String? = null,
    ): DoubleHistogram {
        requireName(name)
        if (!enabled) {
            return NoOpDoubleHistogram
        }
        return StoreDoubleHistogram(name, unit, description, store, redactor, customRedactor)
    }

    private fun requireName(name: String) {
        require(name.isNotBlank()) { "instrument name must not be blank" }
    }
}

/** What kind of instrument a [MetricPoint] came from. */
public enum class MetricKind {
    COUNTER,
    GAUGE,
    UP_DOWN_COUNTER,
    HISTOGRAM,
}

/**
 * One recorded series. [value] is the sum for counters, histograms,
 * and up-down counters, and the last recorded value for gauges.
 * [count] is the observation count.
 */
public data class MetricPoint(
    public val name: String,
    public val kind: MetricKind,
    public val attributes: Map<String, String>,
    public val value: Double,
    public val count: Long,
    public val unit: String? = null,
    public val description: String? = null,
)

/** A monotonically increasing sum. [add] rejects negative values. */
public interface LongCounter {
    public fun add(
        value: Long,
        attributes: Map<String, Any> = emptyMap(),
    )
}

/** A monotonically increasing sum. [add] rejects negative values. */
public interface DoubleCounter {
    public fun add(
        value: Double,
        attributes: Map<String, Any> = emptyMap(),
    )
}

/** A current value. */
public interface LongGauge {
    public fun record(
        value: Long,
        attributes: Map<String, Any> = emptyMap(),
    )
}

/** A current value. */
public interface DoubleGauge {
    public fun record(
        value: Double,
        attributes: Map<String, Any> = emptyMap(),
    )
}

/** An additive value that goes up and down. */
public interface LongUpDownCounter {
    public fun add(
        value: Long,
        attributes: Map<String, Any> = emptyMap(),
    )
}

/** An additive value that goes up and down. */
public interface DoubleUpDownCounter {
    public fun add(
        value: Double,
        attributes: Map<String, Any> = emptyMap(),
    )
}

/** A distribution of values. [record] rejects negative values. */
public interface LongHistogram {
    public fun record(
        value: Long,
        attributes: Map<String, Any> = emptyMap(),
    )
}

/** A distribution of values. [record] rejects negative values. */
public interface DoubleHistogram {
    public fun record(
        value: Double,
        attributes: Map<String, Any> = emptyMap(),
    )
}

internal fun stringifyAttributes(
    attributes: Map<String, Any>,
    redactor: BuiltInRedactor,
    customRedactor: Redactor?,
): Map<String, String> {
    val redacted = redactAttributeMap(attributes, redactor, customRedactor)
    return redacted.mapValues { (_, value) -> value.toString() }
}

private class StoreLongCounter(
    private val name: String,
    private val unit: String?,
    private val description: String?,
    private val store: MetricStore,
    private val redactor: BuiltInRedactor,
    private val customRedactor: Redactor?,
) : LongCounter {
    override fun add(
        value: Long,
        attributes: Map<String, Any>,
    ) {
        require(value >= 0) { "counter add must not be negative, got $value" }
        store.record(
            SeriesKey(MetricKind.COUNTER, name, stringifyAttributes(attributes, redactor, customRedactor), unit, description),
            value.toDouble(),
        )
    }
}

private class StoreDoubleCounter(
    private val name: String,
    private val unit: String?,
    private val description: String?,
    private val store: MetricStore,
    private val redactor: BuiltInRedactor,
    private val customRedactor: Redactor?,
) : DoubleCounter {
    override fun add(
        value: Double,
        attributes: Map<String, Any>,
    ) {
        require(value >= 0) { "counter add must not be negative, got $value" }
        store.record(
            SeriesKey(MetricKind.COUNTER, name, stringifyAttributes(attributes, redactor, customRedactor), unit, description),
            value,
        )
    }
}

private class SdkLongGauge(
    private val name: String,
    private val unit: String?,
    private val description: String?,
    private val sdkGauge: io.opentelemetry.kotlin.metrics.LongGauge?,
    private val store: MetricStore,
    private val redactor: BuiltInRedactor,
    private val customRedactor: Redactor?,
) : LongGauge {
    override fun record(
        value: Long,
        attributes: Map<String, Any>,
    ) {
        val redacted = redactAttributeMap(attributes, redactor, customRedactor)
        sdkGauge?.record(value) { setAttributes(redacted) }
        store.record(
            SeriesKey(MetricKind.GAUGE, name, stringifyAttributes(attributes, redactor, customRedactor), unit, description),
            value.toDouble(),
        )
    }
}

private class SdkDoubleGauge(
    private val name: String,
    private val unit: String?,
    private val description: String?,
    private val sdkGauge: io.opentelemetry.kotlin.metrics.DoubleGauge?,
    private val store: MetricStore,
    private val redactor: BuiltInRedactor,
    private val customRedactor: Redactor?,
) : DoubleGauge {
    override fun record(
        value: Double,
        attributes: Map<String, Any>,
    ) {
        val redacted = redactAttributeMap(attributes, redactor, customRedactor)
        sdkGauge?.record(value) { setAttributes(redacted) }
        store.record(
            SeriesKey(MetricKind.GAUGE, name, stringifyAttributes(attributes, redactor, customRedactor), unit, description),
            value,
        )
    }
}

private class SdkLongUpDownCounter(
    private val name: String,
    private val unit: String?,
    private val description: String?,
    private val sdkCounter: io.opentelemetry.kotlin.metrics.LongUpDownCounter?,
    private val store: MetricStore,
    private val redactor: BuiltInRedactor,
    private val customRedactor: Redactor?,
) : LongUpDownCounter {
    override fun add(
        value: Long,
        attributes: Map<String, Any>,
    ) {
        val redacted = redactAttributeMap(attributes, redactor, customRedactor)
        sdkCounter?.add(value) { setAttributes(redacted) }
        store.record(
            SeriesKey(MetricKind.UP_DOWN_COUNTER, name, stringifyAttributes(attributes, redactor, customRedactor), unit, description),
            value.toDouble(),
        )
    }
}

private class SdkDoubleUpDownCounter(
    private val name: String,
    private val unit: String?,
    private val description: String?,
    private val sdkCounter: io.opentelemetry.kotlin.metrics.DoubleUpDownCounter?,
    private val store: MetricStore,
    private val redactor: BuiltInRedactor,
    private val customRedactor: Redactor?,
) : DoubleUpDownCounter {
    override fun add(
        value: Double,
        attributes: Map<String, Any>,
    ) {
        val redacted = redactAttributeMap(attributes, redactor, customRedactor)
        sdkCounter?.add(value) { setAttributes(redacted) }
        store.record(
            SeriesKey(MetricKind.UP_DOWN_COUNTER, name, stringifyAttributes(attributes, redactor, customRedactor), unit, description),
            value,
        )
    }
}

private class StoreLongHistogram(
    private val name: String,
    private val unit: String?,
    private val description: String?,
    private val store: MetricStore,
    private val redactor: BuiltInRedactor,
    private val customRedactor: Redactor?,
) : LongHistogram {
    override fun record(
        value: Long,
        attributes: Map<String, Any>,
    ) {
        require(value >= 0) { "histogram record must not be negative, got $value" }
        store.record(
            SeriesKey(MetricKind.HISTOGRAM, name, stringifyAttributes(attributes, redactor, customRedactor), unit, description),
            value.toDouble(),
        )
    }
}

private class StoreDoubleHistogram(
    private val name: String,
    private val unit: String?,
    private val description: String?,
    private val store: MetricStore,
    private val redactor: BuiltInRedactor,
    private val customRedactor: Redactor?,
) : DoubleHistogram {
    override fun record(
        value: Double,
        attributes: Map<String, Any>,
    ) {
        require(value >= 0) { "histogram record must not be negative, got $value" }
        store.record(
            SeriesKey(MetricKind.HISTOGRAM, name, stringifyAttributes(attributes, redactor, customRedactor), unit, description),
            value,
        )
    }
}

private object NoOpLongCounter : LongCounter {
    override fun add(
        value: Long,
        attributes: Map<String, Any>,
    ) = Unit
}

private object NoOpDoubleCounter : DoubleCounter {
    override fun add(
        value: Double,
        attributes: Map<String, Any>,
    ) = Unit
}

private object NoOpLongGauge : LongGauge {
    override fun record(
        value: Long,
        attributes: Map<String, Any>,
    ) = Unit
}

private object NoOpDoubleGauge : DoubleGauge {
    override fun record(
        value: Double,
        attributes: Map<String, Any>,
    ) = Unit
}

private object NoOpLongUpDownCounter : LongUpDownCounter {
    override fun add(
        value: Long,
        attributes: Map<String, Any>,
    ) = Unit
}

private object NoOpDoubleUpDownCounter : DoubleUpDownCounter {
    override fun add(
        value: Double,
        attributes: Map<String, Any>,
    ) = Unit
}

private object NoOpLongHistogram : LongHistogram {
    override fun record(
        value: Long,
        attributes: Map<String, Any>,
    ) = Unit
}

private object NoOpDoubleHistogram : DoubleHistogram {
    override fun record(
        value: Double,
        attributes: Map<String, Any>,
    ) = Unit
}

/** One recorded series, keyed by instrument, labels, unit, and description. */
internal data class SeriesKey(
    val kind: MetricKind,
    val name: String,
    val attributes: Map<String, String>,
    val unit: String?,
    val description: String?,
)

/**
 * The in-process metric store. Bounded: at most [MAX_SERIES]
 * distinct (instrument, attributes) series — the same cardinality
 * cap spectro (Rust) applies per metric stream (2000); overflow
 * folds into [droppedSeries] instead of growing without bound.
 */
internal class MetricStore {
    private val lock = Any()
    private val series = LinkedHashMap<SeriesKey, Aggregate>()
    private var overflow: Long = 0

    fun record(
        key: SeriesKey,
        value: Double,
    ) {
        synchronized(lock) {
            val aggregate = series[key]
            if (aggregate == null) {
                if (series.size >= MAX_SERIES) {
                    overflow++
                    return
                }
                series[key] = Aggregate(sum = value, count = 1)
                return
            }
            when (key.kind) {
                MetricKind.GAUGE -> {
                    aggregate.sum = value
                    aggregate.count++
                }
                else -> {
                    aggregate.sum += value
                    aggregate.count++
                }
            }
        }
    }

    fun snapshot(): List<MetricPoint> =
        synchronized(lock) {
            series.map { (key, aggregate) ->
                MetricPoint(
                    key.name,
                    key.kind,
                    key.attributes,
                    aggregate.sum,
                    aggregate.count,
                    key.unit,
                    key.description,
                )
            }
        }

    fun reset() {
        synchronized(lock) {
            series.clear()
            overflow = 0
        }
    }

    val droppedSeries: Long
        get() = synchronized(lock) { overflow }

    private class Aggregate(
        var sum: Double,
        var count: Long,
    )

    private companion object {
        const val MAX_SERIES: Int = 2_000
    }
}
