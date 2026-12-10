package tech.auricvex.spectro

import android.content.pm.PackageManager
import android.os.Build
import java.util.UUID

/**
 * Resource detection, mirroring spectro (Rust) `init::resource`.
 * Best-effort, never fails init; explicit attributes win on conflicts.
 *
 * `service.name` is required and comes from the builder or the config
 * file, never from a hardcoded default. `service.instance.id` is
 * generated (UUID) when unset. Cloud detectors (AWS/GCP/Azure) are
 * collector-side and deliberately absent.
 */
internal fun detectResourceAttributes(config: SpectroConfig): Map<String, Any> {
    val attributes = LinkedHashMap<String, Any>()
    attributes["service.name"] = config.serviceName
    config.serviceVersion?.let { attributes["service.version"] = it }
    attributes["service.instance.id"] = config.serviceInstanceId ?: UUID.randomUUID().toString()
    config.environment?.let { attributes["deployment.environment.name"] = it }
    attributes["os.name"] = "Android"
    runCatching { Build.VERSION.RELEASE }.getOrNull()?.let { attributes["os.version"] = it }
    runCatching { Build.MODEL }.getOrNull()?.let { attributes["device.model"] = it }
    runCatching { Build.VERSION.SDK_INT }.getOrNull()?.let { attributes["os.version"] = attributes["os.version"] ?: "API $it" }
    config.applicationContext?.let { context ->
        // Best-effort: a missing package or an unreadable version
        // never fails init.
        try {
            val info =
                if (Build.VERSION.SDK_INT >= 33) {
                    context.packageManager.getPackageInfo(
                        context.packageName,
                        PackageManager.PackageInfoFlags.of(0),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageInfo(context.packageName, 0)
                }
            info.versionName?.let { attributes["app.version"] = it }
        } catch (_: Exception) {
            // No app version; init continues without it.
        }
    }
    attributes.putAll(config.resourceAttributes)
    return attributes
}
