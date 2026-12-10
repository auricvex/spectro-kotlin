package tech.auricvex.spectro

import io.opentelemetry.kotlin.proto.collector.logs.v1.ExportLogsServiceRequest
import io.opentelemetry.kotlin.proto.collector.trace.v1.ExportTraceServiceRequest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream

/**
 * The §11.2 fake-relay integration test: one guard against a fake
 * relay that gunzips and decodes every request, checks resource
 * attributes, span/log counts and trace/span ID correlation, checks
 * headers, and answers scripted responses per §7.
 *
 * This is the Kotlin twin of the Rust spec's fake-upstream
 * integration test: it asserts on what the client actually put on
 * the wire, including the gzip the relay now relies on. No live
 * Grafana or live Family Hub server is used.
 */
class RelayIntegrationTest {
    private var server: MockWebServer? = null

    @AfterEach
    fun tearDown() {
        Spectro.shutdown()
        server?.shutdown()
        server = null
    }

    private class RecordedRelayRequest(
        val path: String,
        val authorization: String?,
        val contentType: String?,
        val contentEncoding: String?,
        val traces: ExportTraceServiceRequest?,
        val logs: ExportLogsServiceRequest?,
    )

    private inner class FakeRelay : Dispatcher() {
        val requests = Collections.synchronizedList(mutableListOf<RecordedRelayRequest>())

        @Volatile
        var responder: (String) -> MockResponse = { MockResponse().setResponseCode(200) }

        override fun dispatch(request: RecordedRequest): MockResponse {
            val body =
                request.body.clone().readByteArray().let { bytes ->
                    if (request.getHeader("Content-Encoding") == "gzip") {
                        GZIPInputStream(bytes.inputStream()).readBytes()
                    } else {
                        bytes
                    }
                }
            val path = request.path ?: ""
            val traces =
                if (path == "/v1/traces") ExportTraceServiceRequest.ADAPTER.decode(body) else null
            val logs =
                if (path == "/v1/logs") ExportLogsServiceRequest.ADAPTER.decode(body) else null
            requests.add(
                RecordedRelayRequest(
                    path = path,
                    authorization = request.getHeader("Authorization"),
                    contentType = request.getHeader("Content-Type"),
                    contentEncoding = request.getHeader("Content-Encoding"),
                    traces = traces,
                    logs = logs,
                ),
            )
            return responder(path)
        }
    }

    private fun resourceAttributes(attributes: List<io.opentelemetry.kotlin.proto.common.v1.KeyValue>): Map<String, String> =
        attributes.associate { it.key to (it.value_?.string_value ?: "") }

    private fun waitForRequests(
        relay: FakeRelay,
        target: Int,
        timeoutSeconds: Long,
    ) {
        val deadline = System.currentTimeMillis() + timeoutSeconds * 1_000L
        while (relay.requests.size < target) {
            if (System.currentTimeMillis() > deadline) {
                error("only ${relay.requests.size} requests arrived, expected $target")
            }
            Thread.sleep(200)
        }
    }

    @Test
    @Tag("slow")
    fun `the fake relay receives decoded spans and logs and answers per script`() {
        val relay = FakeRelay()
        val server =
            MockWebServer().also {
                it.dispatcher = relay
                this.server = it
            }
        val token = AtomicReference("tok-1")
        val onErrorCalls = mutableListOf<SpectroError>()
        val guard =
            Spectro.init {
                serviceName = "relay-test"
                relay {
                    baseUrl = server.url("/").toString()
                    tokenProvider = TokenProvider { token.get() }
                }
                batchScheduleDelayMs = 60_000L
                this.onError = { onErrorCalls.add(it) }
            }

        phase0HappyPath(relay, guard)
        phase1RetryWithFreshToken(relay, guard, token)
        phase2Persistent401ThenRecovery(relay, guard, token)
        phase3ClientErrorsSilent(relay, guard, onErrorCalls)
    }

    /** Phase 0 — happy path: decoded bytes, headers, correlation. */
    private fun phase0HappyPath(
        relay: FakeRelay,
        guard: Guard,
    ) {
        guard.tracer("relay-test").span("relay.work") {
            guard.logger("relay-test").info("integration log", mapOf("item" to "7"))
        }
        guard.flush()
        waitForRequests(relay, 2, 10)
        val tracesRequest = relay.requests.single { it.path == "/v1/traces" }
        val logsRequest = relay.requests.single { it.path == "/v1/logs" }
        for (request in listOf(tracesRequest, logsRequest)) {
            assertEquals("Bearer tok-1", request.authorization)
            assertEquals("application/x-protobuf", request.contentType)
            assertEquals("gzip", request.contentEncoding)
        }
        val traces = tracesRequest.traces!!
        val traceResource =
            resourceAttributes(
                traces.resource_spans
                    .single()
                    .resource
                    ?.attributes ?: emptyList(),
            )
        assertEquals("relay-test", traceResource["service.name"])
        assertFalse(traceResource.containsKey("device.id"))
        val span =
            traces.resource_spans
                .single()
                .scope_spans
                .single()
                .spans
                .single()
        assertEquals("relay.work", span.name)
        val logs = logsRequest.logs!!
        val logResource =
            resourceAttributes(
                logs.resource_logs
                    .single()
                    .resource
                    ?.attributes ?: emptyList(),
            )
        assertEquals("relay-test", logResource["service.name"])
        assertFalse(logResource.containsKey("device.id"))
        val log =
            logs.resource_logs
                .single()
                .scope_logs
                .single()
                .log_records
                .single()
        assertEquals("integration log", log.body?.string_value)
        assertEquals(span.trace_id, log.trace_id)
        assertEquals(span.span_id, log.span_id)
    }

    /**
     * Phase 1 — 429 retried on the SDK schedule with a fresh token.
     * A bare 429, like the relay's count-cap rejection (no
     * Retry-After): the retry waits the SDK's 30 s initial delay.
     */
    private fun phase1RetryWithFreshToken(
        relay: FakeRelay,
        guard: Guard,
        token: AtomicReference<String>,
    ) {
        val traces429 = AtomicInteger(0)
        relay.responder = { path ->
            if (path == "/v1/traces" && traces429.incrementAndGet() == 1) {
                MockResponse().setResponseCode(429)
            } else {
                MockResponse().setResponseCode(200)
            }
        }
        guard.tracer("relay-test").span("retry.work") {
            guard.logger("relay-test").info("retry log")
        }
        guard.flush()
        waitForRequests(relay, 4, 10)
        // Rotate the token while the batch backs off: the retry must
        // pick the new token up, proving per-attempt resolution.
        token.set("tok-2")
        waitForRequests(relay, 5, 40)
        val firstAttempt = relay.requests.filter { it.path == "/v1/traces" }[1]
        val retryAttempt = relay.requests.filter { it.path == "/v1/traces" }[2]
        assertEquals("Bearer tok-1", firstAttempt.authorization)
        assertEquals("Bearer tok-2", retryAttempt.authorization)
        val firstSpan =
            firstAttempt.traces!!
                .resource_spans
                .single()
                .scope_spans
                .single()
                .spans
                .single()
        val retrySpan =
            retryAttempt.traces!!
                .resource_spans
                .single()
                .scope_spans
                .single()
                .spans
                .single()
        assertEquals(firstSpan.trace_id, retrySpan.trace_id)
        assertEquals("retry.work", retrySpan.name)
    }

    /** Phase 2 — persistent 401, once per batch, then automatic recovery. */
    private fun phase2Persistent401ThenRecovery(
        relay: FakeRelay,
        guard: Guard,
        token: AtomicReference<String>,
    ) {
        relay.responder = { MockResponse().setResponseCode(401) }
        token.set("bad-token")
        guard.tracer("relay-test").span("bad-one") {
            guard.logger("relay-test").info("bad-one log")
        }
        guard.flush()
        waitForRequests(relay, 7, 10)
        guard.tracer("relay-test").span("bad-two") {
            guard.logger("relay-test").info("bad-two log")
        }
        guard.flush()
        waitForRequests(relay, 9, 10)
        val badRequests = relay.requests.subList(5, 9)
        assertEquals(4, badRequests.size)
        assertTrue(badRequests.all { it.authorization == "Bearer bad-token" })
        assertEquals(2, badRequests.count { it.path == "/v1/traces" })
        assertEquals(2, badRequests.count { it.path == "/v1/logs" })
        token.set("good-token")
        relay.responder = { MockResponse().setResponseCode(200) }
        guard.tracer("relay-test").span("good-one") {
            guard.logger("relay-test").info("good-one log")
        }
        guard.flush()
        waitForRequests(relay, 11, 10)
        val goodRequests = relay.requests.subList(9, 11)
        assertTrue(goodRequests.all { it.authorization == "Bearer good-token" })
    }

    /** Phase 3 — 400 and 413, one request each, nothing reported. */
    private fun phase3ClientErrorsSilent(
        relay: FakeRelay,
        guard: Guard,
        onErrorCalls: MutableList<SpectroError>,
    ) {
        relay.responder = { path ->
            if (path == "/v1/traces") MockResponse().setResponseCode(400) else MockResponse().setResponseCode(413)
        }
        guard.tracer("relay-test").span("bad-batch") {
            guard.logger("relay-test").info("bad-batch log")
        }
        guard.flush()
        waitForRequests(relay, 13, 10)
        Thread.sleep(2_000)
        assertEquals(13, relay.requests.size)
        assertTrue(onErrorCalls.isEmpty())
        assertTrue(guard.diagnostics().exportErrors.isEmpty())
        assertTrue(guard.diagnostics().tokenProviderCalls > 0)
    }
}
