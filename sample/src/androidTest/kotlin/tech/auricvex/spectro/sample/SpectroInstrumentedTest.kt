package tech.auricvex.spectro.sample

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tech.auricvex.spectro.Spectro
import tech.auricvex.spectro.TestTelemetry

/**
 * Exercises the library on device. Runs on the x86_64 emulator,
 * locally only — never in CI (see README.md).
 */
@RunWith(AndroidJUnit4::class)
class SpectroInstrumentedTest {
    @Test
    fun sampleAppIsInstalled() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("tech.auricvex.spectro.sample", context.packageName)
    }

    @Test
    fun initAndTracedWorkOnDevice() {
        // The real SDK on a real Android runtime: spans end, logs
        // emit, and flush succeeds with the in-memory exporters.
        val telemetry = TestTelemetry.init { serviceName = "sample-instrumented" }
        try {
            val tracer = telemetry.tracer("sample")
            val logger = telemetry.logger("sample")
            var traceId: String? = null
            tracer.span("sample.work") { span ->
                traceId = span.traceId
                span.setAttribute("authorization", "Bearer secret")
                logger.info("hello from device")
            }
            telemetry.metrics().longCounter("sample_work_total").add(1)
            val report = telemetry.flush()
            assertTrue(report.success)
            val span = telemetry.spans().single()
            assertNotNull(traceId)
            assertEquals(traceId, span.traceId)
            assertEquals("[redacted]", span.attributes["authorization"])
            assertEquals(1, telemetry.logs().size)
            assertEquals(traceId, telemetry.logs().single().traceId)
            assertEquals(1.0, telemetry.metricsSnapshot().single().value, 0.0)
        } finally {
            telemetry.shutdown()
        }
    }

    @Test
    fun secondInitFailsCleanlyOnDevice() {
        val guard = Spectro.init { serviceName = "sample-second-init" }
        try {
            try {
                Spectro.init { serviceName = "sample-second-init" }
                error("expected AlreadyInitialized")
            } catch (e: tech.auricvex.spectro.SpectroError.AlreadyInitialized) {
                assertTrue(e.message!!.contains("already initialized"))
            }
        } finally {
            guard.shutdown()
        }
    }
}
