package tech.auricvex.spectro

/**
 * Supplies the current Family Hub device access token for relay mode.
 * The app owns the token flow; the library only asks for the current
 * token, once per export attempt.
 *
 * ```kotlin
 * Spectro.init {
 *     serviceName = "family-hub"
 *     relay {
 *         baseUrl = "https://hub.auricvex.tech"
 *         tokenProvider = TokenProvider { tokenRepository.currentToken() }
 *     }
 * }
 * ```
 *
 * The provider must complete quickly: the headers supplier calls it
 * under a 5-second timeout, and a timeout degrades to an
 * unauthenticated send exactly like a `null` return. It must never
 * return a refresh token or any long-lived credential — refresh is
 * the app's job, on its own schedule; the next export attempt picks
 * the rotated token up automatically. There is no force-refresh call:
 * with the stock OTLP exporter the library cannot see a 401, so it
 * has no trigger to ask for one.
 *
 * The provider must never throw: the headers supplier catches every
 * exception (except `CancellationException`, which is rethrown) and
 * degrades to an unauthenticated send. A token value, prefix, or
 * length is never logged.
 */
public fun interface TokenProvider {
    /**
     * Returns the current Family Hub device access token, or null when
     * no token is available (e.g. the user is logged out). Called once
     * per export attempt by the SDK's headers supplier, including on
     * retries — a retried batch can pick up a rotated token.
     */
    public suspend fun provideToken(): String?
}
