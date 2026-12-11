package tech.auricvex.spectro

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The entry point. One call sets up all three signals with sane
 * defaults a beginner cannot get wrong, mirroring spectro (Rust)
 * `Config::init`.
 *
 * ```kotlin
 * val guard = Spectro.init {
 *     serviceName = "example-app"
 *     serviceVersion = "1.0.0"
 *     environment = "production"
 *     endpoint = "https://otel.example.com:4318"
 * }
 * // … later, or via Spectro.autoFlushOnBackground() + Spectro.shutdown()
 * guard.shutdown()
 * ```
 *
 * With no endpoint configured, init still succeeds with Logcat-only
 * output and logs one clear line saying telemetry is not being
 * exported — spectro never sends anything to the spec's
 * `localhost:4318` default silently. A second `init()` throws
 * [SpectroError.AlreadyInitialized] instead of crashing.
 */
public object Spectro {
    /** The spectro-kotlin version. */
    public const val VERSION: String = "0.2.0"

    private val currentGuard = AtomicReference<Guard?>(null)
    private val lifecycleInstalled = AtomicBoolean(false)
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Initialize spectro with a resolved [SpectroConfig].
     *
     * @throws SpectroError.AlreadyInitialized when a [Guard] is
     * already live.
     */
    @Throws(SpectroError.AlreadyInitialized::class)
    public fun init(config: SpectroConfig): Guard {
        if (currentGuard.get() != null) {
            throw SpectroError.AlreadyInitialized()
        }
        val guard =
            buildGuard(config) { guard ->
                currentGuard.compareAndSet(guard, null)
            }
        if (!currentGuard.compareAndSet(null, guard)) {
            guard.shutdown()
            throw SpectroError.AlreadyInitialized()
        }
        return guard
    }

    /**
     * Initialize spectro with a builder lambda.
     *
     * @throws SpectroError.AlreadyInitialized when a [Guard] is
     * already live.
     * @throws SpectroError.InvalidConfig on an invalid value.
     * @throws SpectroError.ConfigFile when [ConfigBuilder.fromFile]
     * is used with a bad file.
     */
    @Throws(
        SpectroError.AlreadyInitialized::class,
        SpectroError.InvalidConfig::class,
        SpectroError.ConfigFile::class,
    )
    public fun init(block: ConfigBuilder.() -> Unit): Guard = init(ConfigBuilder().apply(block).build())

    /** The live guard, or null when spectro is not initialized. */
    public fun current(): Guard? = currentGuard.get()

    /** True when spectro is initialized. */
    public fun isInitialized(): Boolean = currentGuard.get() != null

    /** A tracer for the scope [name]. @throws SpectroError.NotInitialized when not initialized. */
    @Throws(SpectroError.NotInitialized::class)
    public fun tracer(name: String): SpectroTracer = currentGuard.get()?.tracer(name) ?: throw SpectroError.NotInitialized()

    /** A logger for the scope [name]. @throws SpectroError.NotInitialized when not initialized. */
    @Throws(SpectroError.NotInitialized::class)
    public fun logger(name: String): SpectroLogger = currentGuard.get()?.logger(name) ?: throw SpectroError.NotInitialized()

    /** The metrics handle. @throws SpectroError.NotInitialized when not initialized. */
    @Throws(SpectroError.NotInitialized::class)
    public fun metrics(): Metrics = currentGuard.get()?.metrics() ?: throw SpectroError.NotInitialized()

    /**
     * Shut the live guard down (flush + stop) and clear it, so a
     * later [init] succeeds. Returns the shutdown report, or null
     * when spectro was not initialized.
     */
    public fun shutdown(): FlushReport? {
        val guard = currentGuard.getAndSet(null) ?: return null
        return guard.shutdown()
    }

    /**
     * Flush on app background: registers a `ProcessLifecycleOwner`
     * observer that flushes the live guard on `ON_STOP`, on a
     * background thread. Android has no process shutdown, so this is
     * how the final batch gets out when the user leaves the app.
     * Safe to call more than once; safe to call before [init] (the
     * observer flushes whatever guard is live at the time).
     *
     * Call from `Application.onCreate`. In an environment without a
     * `ProcessLifecycleOwner` (plain JVM tests) it logs a warning
     * and does nothing.
     */
    public fun autoFlushOnBackground() {
        if (!lifecycleInstalled.compareAndSet(false, true)) {
            return
        }
        try {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                object : DefaultLifecycleObserver {
                    override fun onStop(owner: LifecycleOwner) {
                        backgroundScope.launch {
                            currentGuard.get()?.flushAsync()
                        }
                    }
                },
            )
        } catch (e: Exception) {
            lifecycleInstalled.set(false)
            PlatformLog.warn(
                "spectro",
                "autoFlushOnBackground: no ProcessLifecycleOwner available (${e.message}); " +
                    "call Guard.flush() yourself",
            )
        }
    }
}

internal fun buildGuard(
    config: SpectroConfig,
    onShutdown: ((Guard) -> Unit)? = null,
): Guard {
    val redactor = BuiltInRedactor(config.redactionMode, config.allowFields)
    val diagnostics = Diagnostics(config.onError)
    val store = MetricStore()
    val sdkBuild = buildSdk(config, redactor, diagnostics, testMode = false)
    val metrics =
        Metrics(
            meterProvider = sdkBuild.sdk.meterProvider,
            redactor = redactor,
            customRedactor = config.customRedactor,
            store = store,
            enabled = config.metricsEnabled,
        )
    return Guard(
        sdk = sdkBuild.sdk,
        sdkBuild = sdkBuild,
        config = config,
        metricsHandle = metrics,
        diagnostics = diagnostics,
        onShutdown = onShutdown,
    )
}
