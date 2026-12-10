package tech.auricvex.spectro

import android.util.Log

/**
 * Logcat output, safe to call from JVM unit tests: `android.util.Log`
 * throws on the host JVM (stubbed `android.jar`), so fall back to
 * stdout there. On a device `Log` never throws and the fallback never
 * runs.
 */
internal object PlatformLog {
    fun info(
        tag: String,
        message: String,
    ) {
        try {
            Log.i(tag, message)
        } catch (_: RuntimeException) {
            println("I/$tag: $message")
        }
    }

    fun debug(
        tag: String,
        message: String,
    ) {
        try {
            Log.d(tag, message)
        } catch (_: RuntimeException) {
            println("D/$tag: $message")
        }
    }

    fun warn(
        tag: String,
        message: String,
    ) {
        try {
            Log.w(tag, message)
        } catch (_: RuntimeException) {
            println("W/$tag: $message")
        }
    }

    fun error(
        tag: String,
        message: String,
        throwable: Throwable? = null,
    ) {
        try {
            Log.e(tag, message, throwable)
        } catch (_: RuntimeException) {
            println("E/$tag: $message ${throwable?.message ?: ""}")
        }
    }
}
