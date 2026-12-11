package tech.auricvex.spectro

/**
 * Supplies the current Family Hub device access token — and the fresh
 * DPoP proof that must accompany it — for relay mode. The app owns
 * the token flow and holds the device signing key; the library only
 * asks for the current token and a proof for the request being made,
 * once per export attempt.
 *
 * ```kotlin
 * Spectro.init {
 *     serviceName = "family-hub"
 *     relay {
 *         baseUrl = "https://hub.auricvex.tech"
 *         tokenProvider = object : TokenProvider {
 *             override suspend fun provideToken(): String? =
 *                 tokenRepository.currentToken()
 *
 *             override suspend fun provideDpopProof(method: String, url: String): String? =
 *                 dpopSigner.proof(method, url)
 *         }
 *     }
 * }
 * ```
 *
 * The provider must complete quickly: the headers supplier calls it
 * under a 5-second timeout shared by the token and the proof, and a
 * timeout degrades to a send without the missing credential exactly
 * like a `null` return. It must never return a refresh token or any
 * long-lived credential — refresh is the app's job, on its own
 * schedule; the next export attempt picks the rotated token up
 * automatically. There is no force-refresh call: with the stock OTLP
 * exporter the library cannot see a 401, so it has no trigger to ask
 * for one.
 *
 * The provider must never throw: the headers supplier catches every
 * exception (except `CancellationException`, which is rethrown) and
 * degrades to a send without the missing credential. A token or proof
 * value, prefix, or length is never logged.
 *
 * DPoP is required by the relay, not optional: a DPoP-bound token
 * presented without a valid proof is rejected with 401, exactly like
 * a bad token. A proof that is missing — null return, timeout, or
 * throw — means the batch goes out with `Authorization` only and is
 * dropped by the relay. There is no fallback that strips DPoP, no
 * retry without a proof, and no way for the library to hold a batch
 * back: the stock exporter sends whatever the headers supplier
 * returns, so a missing proof is always a lost batch, visible only
 * in the proof diagnostics (`Guard.diagnostics()`) and in the
 * server-side relay stats. An implementation that leaves the default
 * `provideDpopProof` in place sends no proof at all and gets every
 * batch rejected — override it.
 */
public fun interface TokenProvider {
    /**
     * Returns the current Family Hub device access token, or null when
     * no token is available (e.g. the user is logged out). Called once
     * per export attempt by the SDK's headers supplier, including on
     * retries — a retried batch can pick up a rotated token.
     */
    public suspend fun provideToken(): String?

    /**
     * Returns a fresh DPoP proof (RFC 9449) for the request being
     * made, or null when no proof can be produced. Called once per
     * export attempt, after [provideToken], only when a token was
     * returned — a proof without a token is useless, so it is never
     * asked for.
     *
     * [method] is always `"POST"` for OTLP export; [url] is the exact
     * URL the batch is being sent to (`<baseUrl>/v1/traces` or
     * `<baseUrl>/v1/logs`, with no query string), so it can be used
     * as the proof's `htu` claim verbatim and [method] as its `htm`
     * claim. The proof must be fresh per call: the relay rejects a
     * replayed proof, and the supplier calls this once per send
     * attempt, including on retries, so a retried batch gets a new
     * proof for the same method and URL.
     *
     * The default implementation returns null. That is a seam default,
     * not a fallback: with it, every batch is sent with `Authorization`
     * only and rejected by the relay with 401. Override this whenever
     * relay mode is used against the Family Hub relay.
     */
    public suspend fun provideDpopProof(
        method: String,
        url: String,
    ): String? = null
}
