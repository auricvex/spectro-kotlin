package tech.auricvex.spectro

/**
 * Typed errors from spectro-kotlin. Every failure is one of these —
 * no stringly errors, no silent fallbacks.
 *
 * Mirrors spectro (Rust) `Error`: a second `init()` is an error, a bad
 * value fails `build()` naming the value, a bad config file fails
 * naming the file and the field.
 */
public sealed class SpectroError(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    /**
     * `Spectro.init()` was called while a [Guard] is already live.
     * Shut the existing guard down first, or reuse it.
     */
    public class AlreadyInitialized : SpectroError("Spectro is already initialized; shut the existing Guard down first")

    /** A spectro API was used before `Spectro.init()`. */
    public class NotInitialized : SpectroError("Spectro is not initialized; call Spectro.init() first")

    /**
     * A config value is invalid. [detail] names the value and why it
     * was rejected, e.g. `serviceName must not be blank`.
     */
    public class InvalidConfig(
        public val detail: String,
        cause: Throwable? = null,
    ) : SpectroError("invalid spectro config: $detail", cause)

    /**
     * A config file could not be loaded. [path] is the file,
     * [detail] names the field and the problem.
     */
    public class ConfigFile(
        public val path: String,
        public val detail: String,
        cause: Throwable? = null,
    ) : SpectroError("invalid config file $path: $detail", cause)

    /**
     * Telemetry export or shutdown failed. [detail] carries the first
     * error the SDK reported; see [Guard.diagnostics] for the full list.
     */
    public class Export(
        public val detail: String,
    ) : SpectroError("telemetry export failed: $detail")
}
