package tech.auricvex.spectro.sample

import android.content.Intent
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tech.auricvex.spectro.Spectro
import tech.auricvex.spectro.TestTelemetry
import tech.auricvex.spectro.TokenProvider
import java.util.concurrent.TimeUnit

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

    @Test
    fun relayModeFlowsToFakeRelayOnDevice() {
        // Relay mode on a real Android runtime: the SDK's Ktor client
        // and the provider's suspend call run on real threads, and a
        // span and a log flow to the fake relay in the test APK.
        val server = MockWebServer()
        try {
            server.enqueue(MockResponse().setResponseCode(200))
            server.enqueue(MockResponse().setResponseCode(200))
            val guard =
                Spectro.init {
                    serviceName = "sample-relay"
                    relay {
                        baseUrl = server.url("/").toString()
                        tokenProvider = TokenProvider { "device-token-1" }
                    }
                }
            try {
                guard.tracer("sample").span("sample.work") {
                    guard.logger("sample").info("hello from device")
                }
                guard.flush()
                val first =
                    server.takeRequest(10, TimeUnit.SECONDS)
                        ?: error("no first relay request")
                val second =
                    server.takeRequest(10, TimeUnit.SECONDS)
                        ?: error("no second relay request")
                val requests = listOf(first, second)
                val traces = requests.single { it.path == "/v1/traces" }
                val logs = requests.single { it.path == "/v1/logs" }
                for (request in requests) {
                    assertEquals("POST", request.method)
                    assertEquals("application/x-protobuf", request.getHeader("Content-Type"))
                    assertEquals("gzip", request.getHeader("Content-Encoding"))
                    assertEquals("Bearer device-token-1", request.getHeader("Authorization"))
                    // Gzip magic bytes: the body is really gzipped.
                    val body = request.body.clone().readByteArray()
                    assertTrue(body.size > 2)
                    assertEquals(0x1f, body[0].toInt() and 0xFF)
                    assertEquals(0x8b, body[1].toInt() and 0xFF)
                }
                assertEquals(2, server.requestCount)
            } finally {
                guard.shutdown()
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun relayModeAutoFlushOnBackground() {
        // The sample activity inits relay mode against the fake relay
        // and registers autoFlushOnBackground; moving it to the
        // background must flush a span recorded after launch.
        val server = MockWebServer()
        try {
            server.enqueue(MockResponse().setResponseCode(200))
            server.enqueue(MockResponse().setResponseCode(200))
            val intent =
                Intent(
                    ApplicationProvider.getApplicationContext(),
                    MainActivity::class.java,
                ).putExtra("spectro_relay_url", server.url("/").toString())
            val scenario = ActivityScenario.launch<MainActivity>(intent)
            try {
                Spectro.tracer("sample").span("background.work") { }
                scenario.moveToState(Lifecycle.State.CREATED)
                val request =
                    server.takeRequest(15, TimeUnit.SECONDS)
                        ?: error("no relay request after backgrounding")
                assertEquals("/v1/traces", request.path)
                assertEquals("Bearer sample-smoke-token", request.getHeader("Authorization"))
                assertEquals("sample-smoke-proof", request.getHeader("DPoP"))
            } finally {
                scenario.close()
            }
        } finally {
            server.shutdown()
        }
    }
}
