package tech.auricvex.spectro

import android.content.Context
import java.net.URI
import java.net.URISyntaxException

/**
 * How context is propagated across process boundaries.
 * The default is W3C TraceContext + Baggage.
 */
public enum class Propagation {
    /** W3C `traceparent`/`tracestate` + W3C Baggage. */
    TRACE_CONTEXT_BAGGAGE,

    /** W3C TraceContext + Baggage, plus B3 single-header for legacy hops. */
    B3,
}

/**
 * The resolved spectro configuration. Build one with [ConfigBuilder]
 * (or [Spectro.init] with a builder lambda); precedence is
 * builder > config file > defaults.
 *
 * `OTEL_*` environment variables do not exist on Android, so they are
 * not read: the builder and an optional TOML config file are the
 * configuration surface. See [ConfigBuilder.fromFile].
 */
public class SpectroConfig internal constructor(
    /** Logical service name. Required, never hardcoded, never defaulted. */
    public val serviceName: String,
    /** Service version, e.g. `1.0.0`. Reported as `service.version`. */
    public val serviceVersion: String?,
    /** Deployment environment, e.g. `production`. Reported as `deployment.environment.name`. */
    public val environment: String?,
    /**
     * OTLP/HTTP base URL of the collector, e.g. `https://otel.example.com:4318`.
     * Null means console-only: telemetry prints to Logcat and is never
     * exported. spectro never silently sends to `localhost:4318`.
     */
    public val endpoint: String?,
    /**
     * Per-signal OTLP endpoint for traces. When set, traces export to
     * it even when no global [endpoint] is set; signals without their
     * own endpoint stay console-only.
     */
    public val tracesEndpoint: String?,
    /**
     * Per-signal OTLP endpoint for logs. Same rule as [tracesEndpoint].
     */
    public val logsEndpoint: String?,
    /**
     * Relay mode: send traces and logs through the Family Hub OTLP
     * relay at this base URL, authenticated per request by the token
     * provider (device token plus a fresh DPoP proof). Null means
     * direct OTLP mode. Mutually exclusive with [endpoint],
     * [tracesEndpoint], [logsEndpoint] and [bearerToken].
     */
    public val relay: RelayConfig?,
    /** Bearer token sent as `Authorization: Bearer …` on every export. Null means none. */
    public val bearerToken: String?,
    /** Extra headers sent on every export request. */
    public val headers: Map<String, String>,
    /** HTTP export request timeout, in milliseconds. Default 10,000. */
    public val timeoutMs: Long,
    /**
     * Custom CA certificate (PEM file path) for the OTLP exporter.
     * For a local collector with a self-signed certificate.
     */
    public val tlsCaFile: String?,
    /** Client private key (unencrypted PKCS#8 PEM file path) for mTLS. Set with [tlsClientCertFile]. */
    public val tlsClientKeyFile: String?,
    /** Client certificate (PEM file path) for mTLS. Set with [tlsClientKeyFile]. */
    public val tlsClientCertFile: String?,
    /** Sampling strategy. Default parent-based always-on. */
    public val sampling: Sampling,
    /** Rule-based sampling on top of [sampling]. Default: keep 100% of error spans. */
    public val samplingRules: SamplingRules,
    /** Propagation format. Default W3C TraceContext + Baggage. */
    public val propagation: Propagation,
    /** Redaction mode. Default [RedactionMode.STANDARD]. */
    public val redactionMode: RedactionMode,
    /** Field names that always pass through redaction, in every mode. */
    public val allowFields: Set<String>,
    /**
     * A custom redactor, run after the built-in one. Custom patterns
     * add to the built-in set — they can never un-redact a built-in
     * secret. Null means the built-in redactor alone.
     */
    public val customRedactor: Redactor?,
    /** Whether trace export is enabled. Default true. */
    public val tracesEnabled: Boolean,
    /** Whether log export is enabled. Default true. */
    public val logsEnabled: Boolean,
    /** Whether metrics are recorded. Default true. See [Metrics] for the 0.11.0 export gap. */
    public val metricsEnabled: Boolean,
    /** Extra resource attributes, e.g. `team = "eng"`. Explicit attributes win on conflicts. */
    public val resourceAttributes: Map<String, String>,
    /**
     * Application context, used best-effort to detect the app version
     * (`app.version`). Never fails init when unset or unreadable.
     */
    public val applicationContext: Context?,
    /** Batch span/log processor schedule delay, in milliseconds. Default 5,000. */
    public val batchScheduleDelayMs: Long,
    /** Batch span/log processor maximum queue size. Default 2,048. */
    public val batchMaxQueueSize: Int,
    /** Batch span/log processor maximum export batch size. Default 512. */
    public val batchMaxExportBatchSize: Int,
    /**
     * `service.instance.id`. A UUID is generated when unset.
     * Set it explicitly for stable instance identity across restarts.
     */
    public val serviceInstanceId: String?,
    /**
     * Called when an export or shutdown fails, with the error.
     * Telemetry must never destabilize the host app: the callback
     * must not throw.
     */
    public val onError: ((SpectroError) -> Unit)?,
)

/**
 * Builds a [SpectroConfig]. Set [serviceName] — everything else has
 * a sane default. Call [fromFile] to load a TOML config file as the
 * base; values set on the builder afterwards win over the file.
 *
 * ```kotlin
 * val config = ConfigBuilder()
 *     .apply {
 *         serviceName = "family-hub"
 *         serviceVersion = "1.0.0"
 *         environment = "production"
 *         endpoint = "https://otel.example.com:4318"
 *         bearerToken = "…"
 *     }
 *     .build()
 * ```
 */
public class ConfigBuilder {
    /** Logical service name. Required — [build] fails when blank. */
    public var serviceName: String? = null

    /** Service version, e.g. `1.0.0`. */
    public var serviceVersion: String? = null

    /** Deployment environment, e.g. `production`. */
    public var environment: String? = null

    /** OTLP/HTTP base URL. Null means console-only. */
    public var endpoint: String? = null

    /** Per-signal OTLP endpoint for traces. Null means use [endpoint]. */
    public var tracesEndpoint: String? = null

    /** Per-signal OTLP endpoint for logs. Null means use [endpoint]. */
    public var logsEndpoint: String? = null

    /** Bearer token for export requests. */
    public var bearerToken: String? = null

    private var relayBuilder: RelayConfigBuilder? = null

    /**
     * Relay base URL from a `[relay]` section in a config file, if
     * any. Set by [fromFile]; the token provider is always
     * code-supplied, never file-settable.
     */
    internal var fileRelayBaseUrl: String? = null

    /**
     * Configure relay mode: send traces and logs through the Family
     * Hub OTLP relay instead of directly to an OTLP endpoint.
     * Mutually exclusive with [endpoint], [tracesEndpoint],
     * [logsEndpoint] and [bearerToken] — setting both fails [build].
     *
     * ```kotlin
     * relay {
     *     baseUrl = "https://hub.auricvex.tech"
     *     tokenProvider = object : TokenProvider {
     *         override suspend fun provideToken(): String? =
     *             tokenRepository.currentToken()
     *
     *         override suspend fun provideDpopProof(method: String, url: String): String? =
     *             dpopSigner.proof(method, url)
     *     }
     * }
     * ```
     */
    public fun relay(block: RelayConfigBuilder.() -> Unit) {
        relayBuilder = RelayConfigBuilder().apply(block)
    }

    /** Extra headers for export requests. */
    public val headers: MutableMap<String, String> = mutableMapOf()

    /** HTTP export request timeout, in milliseconds. Default 10,000. */
    public var timeoutMs: Long = DEFAULT_TIMEOUT_MS

    /** Custom CA certificate (PEM file path) for the OTLP exporter. */
    public var tlsCaFile: String? = null

    /** Client private key (unencrypted PKCS#8 PEM file path) for mTLS. */
    public var tlsClientKeyFile: String? = null

    /** Client certificate (PEM file path) for mTLS. */
    public var tlsClientCertFile: String? = null

    /** Sampling strategy. Default parent-based always-on. */
    public var sampling: Sampling = Sampling.ParentBased(Sampling.AlwaysOn)

    /** Rule-based sampling. Default: keep 100% of error spans. */
    public var samplingRules: SamplingRules = SamplingRules.defaults()

    /** Propagation format. Default W3C TraceContext + Baggage. */
    public var propagation: Propagation = Propagation.TRACE_CONTEXT_BAGGAGE

    /** Redaction mode. Default [RedactionMode.STANDARD]. */
    public var redactionMode: RedactionMode = RedactionMode.STANDARD

    /** Field names that always pass through redaction. */
    public val allowFields: MutableSet<String> = mutableSetOf()

    /** A custom redactor, run after the built-in one. */
    public var customRedactor: Redactor? = null

    /** Whether trace export is enabled. Default true. */
    public var tracesEnabled: Boolean = true

    /** Whether log export is enabled. Default true. */
    public var logsEnabled: Boolean = true

    /** Whether metrics are recorded. Default true. */
    public var metricsEnabled: Boolean = true

    /** Extra resource attributes. */
    public val resourceAttributes: MutableMap<String, String> = mutableMapOf()

    /** Application context, used best-effort to detect the app version. */
    public var applicationContext: Context? = null

    /** Batch processor schedule delay, in milliseconds. Default 5,000. */
    public var batchScheduleDelayMs: Long = DEFAULT_BATCH_SCHEDULE_DELAY_MS

    /** Batch processor maximum queue size. Default 2,048. */
    public var batchMaxQueueSize: Int = DEFAULT_BATCH_MAX_QUEUE_SIZE

    /** Batch processor maximum export batch size. Default 512. */
    public var batchMaxExportBatchSize: Int = DEFAULT_BATCH_MAX_EXPORT_BATCH_SIZE

    /** `service.instance.id`. A UUID is generated when unset. */
    public var serviceInstanceId: String? = null

    /** Called when an export or shutdown fails. Must not throw. */
    public var onError: ((SpectroError) -> Unit)? = null

    private var fileConfig: SpectroConfig? = null

    /**
     * Load a TOML config file as the base for this builder. Values
     * set on the builder win over the file; the file wins over the
     * defaults. Only TOML is supported — a `.yaml` / `.yml` /
     * `.json` path fails outright. See the README for the supported
     * subset.
     *
     * @throws SpectroError.ConfigFile when the file is missing,
     * unparseable, or invalid.
     */
    @Throws(SpectroError.ConfigFile::class)
    public fun fromFile(path: String): ConfigBuilder {
        val loaded = loadConfigFile(path)
        fileConfig = loaded.config
        fileRelayBaseUrl = loaded.relayBaseUrl
        return this
    }

    /**
     * Build the resolved config. Precedence is
     * builder > config file > defaults.
     *
     * @throws SpectroError.InvalidConfig when [serviceName] is blank,
     * the endpoint is not an `http(s)` URL, a sampling ratio is out
     * of range, a sampling rule is invalid, the TLS key/cert pair
     * is half-set, or relay mode conflicts with a direct OTLP
     * endpoint / bearer token.
     */
    @Throws(SpectroError.InvalidConfig::class)
    public fun build(): SpectroConfig {
        val file = fileConfig
        val serviceName = resolveServiceName(file)
        val endpoint = resolveEndpoint(endpoint, file?.endpoint)
        val tracesEndpoint = resolveEndpoint(tracesEndpoint, file?.tracesEndpoint)
        val logsEndpoint = resolveEndpoint(logsEndpoint, file?.logsEndpoint)
        val bearerToken = bearerToken ?: file?.bearerToken
        val relay = resolveRelay(relayBuilder, fileRelayBaseUrl)
        val hasDirect =
            endpoint != null || tracesEndpoint != null || logsEndpoint != null || bearerToken != null
        if (relay != null && hasDirect) {
            fail("relay mode conflicts with direct OTLP endpoint/bearerToken")
        }
        val timeout = resolveTimeout(file)
        val sampling = resolveSampling(file)
        val rules = resolveRules(file)
        val batch = resolveBatch(file)
        val tls = resolveTls(file)
        return SpectroConfig(
            serviceName = serviceName,
            serviceVersion = serviceVersion ?: file?.serviceVersion,
            environment = environment ?: file?.environment,
            endpoint = endpoint,
            tracesEndpoint = tracesEndpoint,
            logsEndpoint = logsEndpoint,
            relay = relay,
            bearerToken = bearerToken,
            headers = mergedMap(file?.headers, headers),
            timeoutMs = timeout,
            tlsCaFile = tlsCaFile ?: file?.tlsCaFile,
            tlsClientKeyFile = tls.first,
            tlsClientCertFile = tls.second,
            sampling = sampling,
            samplingRules = rules,
            propagation = resolvePropagation(file),
            redactionMode = resolveRedactionMode(file),
            allowFields = mergedSet(file?.allowFields, allowFields),
            customRedactor = customRedactor ?: file?.customRedactor,
            tracesEnabled = enabledFlag(tracesEnabled, file?.tracesEnabled),
            logsEnabled = enabledFlag(logsEnabled, file?.logsEnabled),
            metricsEnabled = enabledFlag(metricsEnabled, file?.metricsEnabled),
            resourceAttributes = mergedMap(file?.resourceAttributes, resourceAttributes),
            applicationContext = applicationContext ?: file?.applicationContext,
            batchScheduleDelayMs = batch.first,
            batchMaxQueueSize = batch.second,
            batchMaxExportBatchSize = batch.third,
            serviceInstanceId = serviceInstanceId ?: file?.serviceInstanceId,
            onError = onError ?: file?.onError,
        )
    }

    private fun resolveServiceName(file: SpectroConfig?): String {
        val serviceName = serviceName ?: file?.serviceName
        if (serviceName.isNullOrBlank()) {
            fail("serviceName must not be blank")
        }
        return serviceName
    }

    private fun resolveEndpoint(
        value: String?,
        fileValue: String?,
    ): String? {
        val endpoint = (value ?: fileValue)?.trimEnd('/')
        if (endpoint != null) {
            validateEndpoint(endpoint)
        }
        return endpoint
    }

    private fun resolveTimeout(file: SpectroConfig?): Long {
        val timeout = if (timeoutMs != DEFAULT_TIMEOUT_MS) timeoutMs else file?.timeoutMs ?: timeoutMs
        if (timeout < 0) {
            fail("timeoutMs must be >= 0, got $timeout")
        }
        return timeout
    }

    private fun resolveSampling(file: SpectroConfig?): Sampling {
        val sampling =
            if (sampling != Sampling.ParentBased(Sampling.AlwaysOn)) {
                sampling
            } else {
                file?.sampling ?: sampling
            }
        validateSampling(sampling)
        return sampling
    }

    private fun resolveRules(file: SpectroConfig?): SamplingRules {
        val rules =
            if (samplingRules != SamplingRules.defaults()) {
                samplingRules
            } else {
                file?.samplingRules ?: samplingRules
            }
        rules.validate()
        return rules
    }

    private fun resolveBatch(file: SpectroConfig?): Triple<Long, Int, Int> {
        val scheduleDelay =
            if (batchScheduleDelayMs != DEFAULT_BATCH_SCHEDULE_DELAY_MS) {
                batchScheduleDelayMs
            } else {
                file?.batchScheduleDelayMs ?: batchScheduleDelayMs
            }
        val maxQueue =
            if (batchMaxQueueSize != DEFAULT_BATCH_MAX_QUEUE_SIZE) batchMaxQueueSize else file?.batchMaxQueueSize ?: batchMaxQueueSize
        val maxBatch =
            if (batchMaxExportBatchSize != DEFAULT_BATCH_MAX_EXPORT_BATCH_SIZE) {
                batchMaxExportBatchSize
            } else {
                file?.batchMaxExportBatchSize ?: batchMaxExportBatchSize
            }
        if (scheduleDelay <= 0 || maxQueue <= 0 || maxBatch <= 0) {
            fail(
                "batch settings must be positive, got delay=${scheduleDelay}ms " +
                    "queue=$maxQueue batch=$maxBatch",
            )
        }
        return Triple(scheduleDelay, maxQueue, maxBatch)
    }

    private fun resolveTls(file: SpectroConfig?): Pair<String?, String?> {
        val tlsKey = tlsClientKeyFile ?: file?.tlsClientKeyFile
        val tlsCert = tlsClientCertFile ?: file?.tlsClientCertFile
        if ((tlsKey == null) != (tlsCert == null)) {
            fail("tlsClientKeyFile and tlsClientCertFile must be set together")
        }
        return tlsKey to tlsCert
    }

    private fun resolvePropagation(file: SpectroConfig?): Propagation =
        if (propagation != Propagation.TRACE_CONTEXT_BAGGAGE) {
            propagation
        } else {
            file?.propagation ?: propagation
        }

    private fun resolveRedactionMode(file: SpectroConfig?): RedactionMode =
        if (redactionMode != RedactionMode.STANDARD) {
            redactionMode
        } else {
            file?.redactionMode ?: redactionMode
        }

    private fun validateEndpoint(endpoint: String) {
        val uri =
            try {
                URI(endpoint)
            } catch (e: URISyntaxException) {
                // URI's constructor raises URISyntaxException, not
                // IllegalArgumentException, for an unparseable string.
                fail("endpoint is not a valid URL: '$endpoint' (${e.message})", e)
            }
        if (uri.scheme != "http" && uri.scheme != "https") {
            fail("endpoint must be an http(s) URL, got '$endpoint'")
        }
        if (uri.host.isNullOrBlank()) {
            fail("endpoint must have a host, got '$endpoint'")
        }
    }

    private fun validateSampling(sampling: Sampling) {
        when (sampling) {
            is Sampling.TraceIdRatio -> {
                if (sampling.ratio < 0.0 || sampling.ratio > 1.0) {
                    fail("traceIdRatio must be between 0 and 1, got ${sampling.ratio}")
                }
            }
            is Sampling.ParentBased -> validateSampling(sampling.root)
            is Sampling.AlwaysOn -> Unit
            is Sampling.AlwaysOff -> Unit
        }
    }

    public companion object {
        public const val DEFAULT_TIMEOUT_MS: Long = 10_000L
        public const val DEFAULT_BATCH_SCHEDULE_DELAY_MS: Long = 5_000L
        public const val DEFAULT_BATCH_MAX_QUEUE_SIZE: Int = 2_048
        public const val DEFAULT_BATCH_MAX_EXPORT_BATCH_SIZE: Int = 512

        /**
         * A builder pre-populated from a TOML config file. Values set
         * on the returned builder afterwards win over the file.
         *
         * @throws SpectroError.ConfigFile when the file is missing,
         * unparseable, or invalid.
         */
        @Throws(SpectroError.ConfigFile::class)
        public fun fromFile(path: String): ConfigBuilder = ConfigBuilder().fromFile(path)
    }
}

/**
 * Build a [SpectroConfig] with a builder lambda.
 *
 * @throws SpectroError.InvalidConfig on an invalid value.
 * @throws SpectroError.ConfigFile when [ConfigBuilder.fromFile] is used with a bad file.
 */
@Throws(SpectroError.InvalidConfig::class, SpectroError.ConfigFile::class)
public fun spectroConfig(block: ConfigBuilder.() -> Unit): SpectroConfig = ConfigBuilder().apply(block).build()

private fun mergedMap(
    fileMap: Map<String, String>?,
    ownMap: Map<String, String>,
): Map<String, String> {
    val merged = LinkedHashMap<String, String>()
    fileMap?.let { merged.putAll(it) }
    merged.putAll(ownMap)
    return merged
}

private fun mergedSet(
    fileSet: Set<String>?,
    ownSet: Set<String>,
): Set<String> {
    val merged = LinkedHashSet<String>()
    fileSet?.let { merged.addAll(it) }
    merged.addAll(ownSet)
    return merged
}

/** A signal stays enabled only when both the builder and the file enable it. */
private fun enabledFlag(
    own: Boolean,
    fileValue: Boolean?,
): Boolean = own && (fileValue ?: true)

/** The single throw site for builder validation errors. */
private fun fail(
    message: String,
    cause: Throwable? = null,
): Nothing = throw SpectroError.InvalidConfig(message, cause)

/** What a TOML config file load returns: the resolved config plus the `[relay]` base URL, if any. */
internal class LoadedConfigFile(
    val config: SpectroConfig,
    /** Base URL from a `[relay]` section, if any. The provider is always code-supplied. */
    val relayBaseUrl: String?,
)

/**
 * Resolve relay mode: a `relay {}` block, with the base URL falling
 * back to a `[relay]` section in a config file. No block and no file
 * section means direct mode (null). A file section without a
 * code-supplied provider fails: a relay config without a provider is
 * a build-time error, not a runtime 401.
 *
 * The file's relay base URL travels on the builder (set by
 * [fromFile]), not on the file's [SpectroConfig]: the file mapper
 * never resolves a [RelayConfig] itself, because the provider is
 * always code-supplied and only exists at this build.
 */
private fun resolveRelay(
    relayBuilder: RelayConfigBuilder?,
    fileRelayBaseUrl: String?,
): RelayConfig? {
    val block = relayBuilder
    if (block == null) {
        if (fileRelayBaseUrl == null) {
            return null
        }
        fail("relay mode requires a tokenProvider; set one with relay { tokenProvider = ... }")
    }
    return block.build(fileRelayBaseUrl)
}
