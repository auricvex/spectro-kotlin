package tech.auricvex.spectro

import java.net.URI
import java.net.URISyntaxException

/**
 * Relay mode configuration: send traces and logs through the Family
 * Hub OTLP relay instead of directly to an OTLP endpoint, using the
 * stock OTLP exporter. The app's Family Hub device token
 * authenticates each request, with a fresh DPoP proof per request;
 * the Grafana token never leaves the server.
 *
 * Set from [ConfigBuilder] via [ConfigBuilder.relay]. Relay mode and
 * direct OTLP mode are mutually exclusive — setting both fails
 * [ConfigBuilder.build] with [SpectroError.InvalidConfig].
 */
public class RelayConfig internal constructor(
    /**
     * The relay base URL, e.g. `https://hub.auricvex.tech`, without
     * a trailing slash. The exporter appends `/v1/traces` and
     * `/v1/logs` itself, so a base URL already ending in either path
     * is rejected at build time.
     */
    public val baseUrl: String,
    /** Supplies the current device access token and a fresh DPoP proof per export attempt. */
    public val tokenProvider: TokenProvider,
    /**
     * Per-request span/log count cap in relay mode. Default 256: 512
     * fits the relay's 2,000-item cap but not its 1 MiB body cap for
     * attribute-heavy spans. There is no byte chunking — the stock
     * exporter sends the whole batch in one POST — so a 256-span
     * batch of unusually large spans can still exceed 1 MiB and be
     * dropped with a 413.
     */
    public val maxExportBatchSize: Int,
) {
    public companion object {
        /** Default per-request span/log count cap in relay mode. */
        public const val DEFAULT_MAX_EXPORT_BATCH_SIZE: Int = 256
    }
}

/**
 * Builds a [RelayConfig]. Set [baseUrl] and [tokenProvider] — both
 * are required. `baseUrl` may also come from a `[relay]` section in
 * a TOML config file; [tokenProvider] is always code-supplied, never
 * file-settable.
 */
public class RelayConfigBuilder {
    /** Relay base URL, e.g. `https://hub.auricvex.tech`. */
    public var baseUrl: String? = null

    /** Supplies the current device access token and a fresh DPoP proof per export attempt. Required. */
    public var tokenProvider: TokenProvider? = null

    /** Per-request span/log count cap in relay mode. Default 256, range 1..2000. */
    public var maxExportBatchSize: Int = RelayConfig.DEFAULT_MAX_EXPORT_BATCH_SIZE

    internal fun build(fileBaseUrl: String?): RelayConfig {
        val baseUrl = (baseUrl ?: fileBaseUrl)?.trimEnd('/')
        if (baseUrl.isNullOrBlank()) {
            failRelay("relay baseUrl must not be blank")
        }
        validateRelayBaseUrl(baseUrl)
        val tokenProvider =
            tokenProvider
                ?: failRelay("relay mode requires a tokenProvider; set one with relay { tokenProvider = ... }")
        if (maxExportBatchSize !in MIN_MAX_EXPORT_BATCH_SIZE..MAX_MAX_EXPORT_BATCH_SIZE) {
            failRelay(
                "relay maxExportBatchSize must be between " +
                    "$MIN_MAX_EXPORT_BATCH_SIZE and $MAX_MAX_EXPORT_BATCH_SIZE, got $maxExportBatchSize",
            )
        }
        return RelayConfig(baseUrl, tokenProvider, maxExportBatchSize)
    }
}

/** Minimum per-request span/log count in relay mode. */
private const val MIN_MAX_EXPORT_BATCH_SIZE: Int = 1

/** Maximum per-request span/log count: the relay's per-request count cap. */
private const val MAX_MAX_EXPORT_BATCH_SIZE: Int = 2000

private fun validateRelayBaseUrl(baseUrl: String) {
    val uri =
        try {
            URI(baseUrl)
        } catch (e: URISyntaxException) {
            // URI's constructor raises URISyntaxException, not
            // IllegalArgumentException, for an unparseable string.
            failRelay("relay baseUrl is not a valid URL: '$baseUrl' (${e.message})", e)
        }
    if (uri.scheme != "http" && uri.scheme != "https") {
        failRelay("relay baseUrl must be an http(s) URL, got '$baseUrl'")
    }
    if (uri.host.isNullOrBlank()) {
        failRelay("relay baseUrl must have a host, got '$baseUrl'")
    }
    if (baseUrl.endsWith("/v1/traces") || baseUrl.endsWith("/v1/logs")) {
        failRelay(
            "relay baseUrl must not end in /v1/traces or /v1/logs; " +
                "the exporter appends the signal path itself",
        )
    }
}

/** The single throw site for relay config validation errors. */
private fun failRelay(
    message: String,
    cause: Throwable? = null,
): Nothing = throw SpectroError.InvalidConfig(message, cause)
