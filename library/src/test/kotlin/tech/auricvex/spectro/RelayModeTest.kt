package tech.auricvex.spectro

import io.opentelemetry.kotlin.proto.collector.logs.v1.ExportLogsServiceRequest
import io.opentelemetry.kotlin.proto.collector.trace.v1.ExportTracePartialSuccess
import io.opentelemetry.kotlin.proto.collector.trace.v1.ExportTraceServiceRequest
import io.opentelemetry.kotlin.proto.collector.trace.v1.ExportTraceServiceResponse
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream

/**
 * Relay mode against a fake relay (MockWebServer): what the stock
 * OTLP exporter actually puts on the wire, and what the library can
 * (and cannot) observe about it. Every test asserts on the requests
 * the exporter made — method, path, headers, body bytes — never on
 * [TestTelemetry], which captures spans before export and cannot see
 * relay behaviour.
 *
 * The batch schedule delay is 60 s in these tests, so exports happen
 * only on [Guard.flush]; a flush is one batch per signal. Logs are
 * disabled unless a test needs them, so one flush is one request.
 */
class RelayModeTest {
    private var server: MockWebServer? = null

    @AfterEach
    fun tearDown() {
        Spectro.shutdown()
        server?.shutdown()
        server = null
    }

    private fun newServer(): MockWebServer = MockWebServer().also { server = it }

    /**
     * A relay-mode guard against [server], with a long schedule delay
     * so exports happen only on flush. [logs] enables the log signal
     * (off by default: one flush is then exactly one request).
     */
    private fun relayGuard(
        server: MockWebServer,
        provider: TokenProvider,
        logs: Boolean = false,
        timeoutMs: Long = 10_000L,
        onError: ((SpectroError) -> Unit)? = null,
    ): Guard =
        Spectro.init {
            serviceName = "relay-test"
            relay {
                baseUrl = server.url("/").toString()
                tokenProvider = provider
            }
            logsEnabled = logs
            batchScheduleDelayMs = 60_000L
            this.timeoutMs = timeoutMs
            this.onError = onError
        }

    private fun recordSpan(
        guard: Guard,
        name: String = "relay.work",
    ) {
        guard.tracer("relay-test").span(name) { }
    }

    private fun takeRequest(timeoutSeconds: Long = 10): RecordedRequest =
        server!!.takeRequest(timeoutSeconds, TimeUnit.SECONDS)
            ?: error("no request arrived within ${timeoutSeconds}s")

    /** The request body, gunzipped when the exporter gzipped it. */
    private fun decodedBody(request: RecordedRequest): ByteArray {
        // Clone: reading the buffer consumes it, and the dispatcher's
        // copy is the same instance takeRequest returns later.
        val bytes = request.body.clone().readByteArray()
        return if (request.getHeader("Content-Encoding") == "gzip") {
            GZIPInputStream(bytes.inputStream()).readBytes()
        } else {
            bytes
        }
    }

    private fun decodeTraces(request: RecordedRequest): ExportTraceServiceRequest =
        ExportTraceServiceRequest.ADAPTER.decode(decodedBody(request))

    private fun decodeLogs(request: RecordedRequest): ExportLogsServiceRequest =
        ExportLogsServiceRequest.ADAPTER.decode(decodedBody(request))

    private fun resourceAttributes(request: ExportTraceServiceRequest): Map<String, String> =
        request.resource_spans
            .flatMap { it.resource?.attributes ?: emptyList() }
            .associate { it.key to (it.value_?.string_value ?: "") }

    private fun spanNames(request: ExportTraceServiceRequest): List<String> =
        request.resource_spans.flatMap { resourceSpans ->
            resourceSpans.scope_spans.flatMap { scopeSpans ->
                scopeSpans.spans.map { it.name }
            }
        }

    @Test
    fun `the token is resolved per request, not per init`() {
        val server = newServer()
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(MockResponse().setResponseCode(200))
        val calls = AtomicInteger(0)
        val guard = relayGuard(server, TokenProvider { "tok-${calls.incrementAndGet()}" })
        assertTrue(guard.exporting)

        recordSpan(guard)
        guard.flush()
        val first = takeRequest()
        assertEquals("Bearer tok-1", first.getHeader("Authorization"))

        recordSpan(guard)
        guard.flush()
        val second = takeRequest()
        assertEquals("Bearer tok-2", second.getHeader("Authorization"))

        assertEquals(2, server.requestCount)
        assertEquals(2, guard.diagnostics().tokenProviderCalls)
    }

    @Test
    fun `a null provider still sends, unauthenticated, and the 401 drops the batch`() {
        val server = newServer()
        server.enqueue(MockResponse().setResponseCode(401))
        val guard = relayGuard(server, TokenProvider { null })

        recordSpan(guard)
        guard.flush()
        val request = takeRequest()
        assertNull(request.getHeader("Authorization"))

        // No retry follows: the batch is dropped as a ClientError.
        assertNull(server.takeRequest(2, TimeUnit.SECONDS))
        assertEquals(1, server.requestCount)

        val diagnostics = guard.diagnostics()
        assertEquals(1, diagnostics.tokenProviderCalls)
        assertEquals(1, diagnostics.tokenProviderNulls)
        assertEquals(0, diagnostics.tokenProviderTimeouts)
        assertEquals(0, diagnostics.tokenProviderThrows)
        assertTrue(diagnostics.exportErrors.isEmpty())
    }

    @Test
    fun `a provider that never returns fails open within about five seconds`() {
        val server = newServer()
        server.enqueue(MockResponse().setResponseCode(401))
        val guard =
            relayGuard(server, TokenProvider { suspendCancellableCoroutine<String?> { } })

        recordSpan(guard)
        val started = System.currentTimeMillis()
        guard.flush()
        val elapsed = System.currentTimeMillis() - started
        // The headers lambda gives up at the 5 s bound; the request
        // then goes out without a token instead of stalling the worker.
        assertTrue(elapsed >= 4_000, "flush took ${elapsed}ms, expected the ~5 s provider bound")
        assertTrue(elapsed < 20_000, "flush took ${elapsed}ms")

        val request = takeRequest()
        assertNull(request.getHeader("Authorization"))
        assertNull(server.takeRequest(2, TimeUnit.SECONDS))
        assertEquals(1, server.requestCount)

        val diagnostics = guard.diagnostics()
        assertEquals(1, diagnostics.tokenProviderCalls)
        assertEquals(1, diagnostics.tokenProviderTimeouts)
        assertEquals(0, diagnostics.tokenProviderNulls)
        assertEquals(0, diagnostics.tokenProviderThrows)
    }

    @Test
    fun `a throwing provider still sends, unauthenticated, and nothing escapes`() {
        val server = newServer()
        server.enqueue(MockResponse().setResponseCode(401))
        val guard =
            relayGuard(server, TokenProvider { throw IllegalStateException("boom") })

        recordSpan(guard)
        // The provider throw must not escape into the caller: flush
        // returns normally and the request still goes out.
        guard.flush()
        val request = takeRequest()
        assertNull(request.getHeader("Authorization"))
        assertNull(server.takeRequest(2, TimeUnit.SECONDS))
        assertEquals(1, server.requestCount)

        val diagnostics = guard.diagnostics()
        assertEquals(1, diagnostics.tokenProviderCalls)
        assertEquals(1, diagnostics.tokenProviderThrows)
        assertEquals(0, diagnostics.tokenProviderNulls)
        assertTrue(diagnostics.exportErrors.isEmpty())
    }

    @Test
    fun `relay requests are gzipped protobuf with the service name and no device id`() {
        val server = newServer()
        server.enqueue(MockResponse().setResponseCode(200))
        val guard = relayGuard(server, TokenProvider { "tok-1" })

        guard.tracer("relay-test").span("relay.work") { span ->
            span.setAttribute("work.item", "42")
        }
        guard.flush()
        val request = takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/v1/traces", request.path)
        assertEquals("application/x-protobuf", request.getHeader("Content-Type"))
        assertEquals("gzip", request.getHeader("Content-Encoding"))
        assertEquals("Bearer tok-1", request.getHeader("Authorization"))

        val decoded = decodeTraces(request)
        assertEquals(listOf("relay.work"), spanNames(decoded))
        val attributes = resourceAttributes(decoded)
        assertEquals("relay-test", attributes["service.name"])
        assertFalse(attributes.containsKey("device.id"))
        val span =
            decoded.resource_spans
                .single()
                .scope_spans
                .single()
                .spans
                .single()
        val spanAttributes =
            span.attributes.associate { it.key to (it.value_?.string_value ?: "") }
        assertEquals("42", spanAttributes["work.item"])
    }

    @Test
    fun `traces and logs go to their own paths with protobuf content type`() {
        val server = newServer()
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(MockResponse().setResponseCode(200))
        val guard = relayGuard(server, TokenProvider { "tok-1" }, logs = true)

        guard.tracer("relay-test").span("relay.work") {
            guard.logger("relay-test").info("relay log", mapOf("item" to "7"))
        }
        guard.flush()
        // The two signals export on separate workers: take both and
        // tell them apart by path, not arrival order.
        val requests = listOf(takeRequest(), takeRequest())
        assertEquals(2, server.requestCount)
        val traces = requests.single { it.path == "/v1/traces" }
        val logs = requests.single { it.path == "/v1/logs" }
        // The base URL had a trailing slash; the path still has
        // exactly one slash before v1.
        assertEquals("/v1/traces", traces.path)
        assertEquals("/v1/logs", logs.path)
        for (request in requests) {
            assertEquals("POST", request.method)
            assertEquals("application/x-protobuf", request.getHeader("Content-Type"))
            assertEquals("gzip", request.getHeader("Content-Encoding"))
            assertEquals("Bearer tok-1", request.getHeader("Authorization"))
        }
        // The log carries the span's trace and span ids.
        val traceRequest = decodeTraces(traces)
        val logRequest = decodeLogs(logs)
        val span =
            traceRequest.resource_spans
                .single()
                .scope_spans
                .single()
                .spans
                .single()
        val log =
            logRequest.resource_logs
                .single()
                .scope_logs
                .single()
                .log_records
                .single()
        assertEquals(span.trace_id, log.trace_id)
        assertEquals(span.span_id, log.span_id)
        assertEquals("relay log", log.body?.string_value)
    }

    @Test
    fun `a 200 with partial success is invisible to the client`() {
        val server = newServer()
        val partialSuccessBody =
            ExportTraceServiceResponse.ADAPTER.encode(
                ExportTraceServiceResponse(
                    partial_success =
                        ExportTracePartialSuccess(
                            rejected_spans = 2,
                            error_message = "sampling dropped 2 spans",
                        ),
                ),
            )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(Buffer().write(partialSuccessBody)),
        )
        val onErrorCalls = mutableListOf<SpectroError>()
        val guard =
            relayGuard(server, TokenProvider { "tok-1" }, onError = { onErrorCalls.add(it) })

        recordSpan(guard)
        val report = guard.flush()
        takeRequest()
        assertEquals(1, server.requestCount)
        // The export "succeeded": a partially-dropped batch looks
        // fully accepted to the client by design — no diagnostic, no
        // onError, nothing records the 2 rejected spans.
        assertTrue(report.success)
        assertTrue(onErrorCalls.isEmpty())
        assertTrue(guard.diagnostics().exportErrors.isEmpty())
    }

    @Test
    @Tag("slow")
    fun `a 429 is retried on the SDK schedule with a fresh token`() {
        val server = newServer()
        // A bare 429, like the relay's count-cap rejection (no
        // Retry-After header): the first retry then waits the SDK's
        // fixed 30 s initial delay, not the relay's 60 s backoff.
        server.enqueue(MockResponse().setResponseCode(429))
        server.enqueue(MockResponse().setResponseCode(200))
        val calls = AtomicInteger(0)
        val guard = relayGuard(server, TokenProvider { "tok-${calls.incrementAndGet()}" })

        recordSpan(guard)
        guard.flush()
        val first = takeRequest()
        assertEquals("Bearer tok-1", first.getHeader("Authorization"))

        // The retry arrives ~30 s later, carrying a fresh token: the
        // headers lambda runs again on every attempt.
        val retry = takeRequest(timeoutSeconds = 40)
        assertEquals("Bearer tok-2", retry.getHeader("Authorization"))
        assertEquals(2, server.requestCount)
        // The same batch, retried — not a second batch.
        val firstSpan =
            decodeTraces(first)
                .resource_spans
                .single()
                .scope_spans
                .single()
                .spans
                .single()
        val retrySpan =
            decodeTraces(retry)
                .resource_spans
                .single()
                .scope_spans
                .single()
                .spans
                .single()
        assertEquals(firstSpan.trace_id, retrySpan.trace_id)
    }

    @Test
    fun `a persistent 401 sends once per batch and recovers automatically`() {
        val server = newServer()
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(200))
        val token = AtomicReference("bad-token")
        val guard = relayGuard(server, TokenProvider { token.get() })

        recordSpan(guard, "batch-one")
        guard.flush()
        val first = takeRequest()
        assertEquals("Bearer bad-token", first.getHeader("Authorization"))

        recordSpan(guard, "batch-two")
        guard.flush()
        val second = takeRequest()
        assertEquals("Bearer bad-token", second.getHeader("Authorization"))

        // No stop, no probe, no resume call: when the app's token
        // flow rotates the token, the next batch just succeeds.
        token.set("good-token")
        recordSpan(guard, "batch-three")
        guard.flush()
        val third = takeRequest()
        assertEquals("Bearer good-token", third.getHeader("Authorization"))

        assertEquals(3, server.requestCount)
        assertEquals(listOf("batch-one"), spanNames(decodeTraces(first)))
        assertEquals(listOf("batch-two"), spanNames(decodeTraces(second)))
        assertEquals(listOf("batch-three"), spanNames(decodeTraces(third)))
        // A 401 is silent on the client: no error, no diagnostic.
        assertTrue(guard.diagnostics().exportErrors.isEmpty())
    }

    @Test
    fun `a 403 behaves like a 401 - one request, dropped, no stop`() {
        val server = newServer()
        server.enqueue(MockResponse().setResponseCode(403))
        val guard = relayGuard(server, TokenProvider { "tok-1" })

        recordSpan(guard)
        guard.flush()
        takeRequest()
        assertNull(server.takeRequest(2, TimeUnit.SECONDS))
        assertEquals(1, server.requestCount)
        assertTrue(guard.diagnostics().exportErrors.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(ints = [400, 413, 415, 404, 405])
    fun `a client error is dropped silently with exactly one request`(status: Int) {
        val server = newServer()
        server.enqueue(MockResponse().setResponseCode(status))
        val onErrorCalls = mutableListOf<SpectroError>()
        val guard =
            relayGuard(server, TokenProvider { "tok-1" }, onError = { onErrorCalls.add(it) })

        recordSpan(guard)
        guard.flush()
        takeRequest()
        assertNull(server.takeRequest(2, TimeUnit.SECONDS))
        assertEquals(1, server.requestCount)
        assertTrue(onErrorCalls.isEmpty(), "status $status must not report anything")
        assertTrue(guard.diagnostics().exportErrors.isEmpty())
    }

    @Test
    fun `a network failure is the transport error path only`() {
        val server = newServer()
        val guard = relayGuard(server, TokenProvider { "tok-1" })
        server.shutdown()
        this.server = null

        recordSpan(guard)
        // The call that produced the span never threw, and flush
        // returns (with failure) instead of throwing.
        val report = guard.flush()
        assertFalse(report.success)
        // The headers lambda still ran once before the HTTP attempt
        // threw; the transport error is the only signal.
        assertEquals(1, guard.diagnostics().tokenProviderCalls)
        val errors = guard.diagnostics().exportErrors
        assertEquals(1, errors.size)
        assertTrue(errors.single().contains("OTLP export failed"))
    }

    @Test
    @Tag("slow")
    fun `a thrown export action is retried on the SDK schedule`() {
        // Gate (a), proved live: when the export action throws
        // (transport failure), the SDK worker retries it like a 429 —
        // it is not dropped immediately. Bring the fake relay back on
        // the same port and the retried attempt arrives ~30 s later.
        val server = newServer()
        val port = server.port
        val guard = relayGuard(server, TokenProvider { "tok-1" })
        server.shutdown()

        recordSpan(guard)
        guard.flush()
        assertTrue(guard.diagnostics().exportErrors.isNotEmpty())

        val restarted = MockWebServer()
        restarted.start(port)
        this.server = restarted
        restarted.enqueue(MockResponse().setResponseCode(200))
        val retried = takeRequest(timeoutSeconds = 40)
        assertEquals("Bearer tok-1", retried.getHeader("Authorization"))
        assertEquals(listOf("relay.work"), spanNames(decodeTraces(retried)))
    }

    @Test
    fun `an oversize batch is answered 413 once, with no split`() {
        val server = newServer()
        // The fake relay enforces the 1 MiB cap on the decompressed
        // body, like the real relay: over the cap answers 413.
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val decompressed = decodedBody(request).size
                    return if (decompressed > 1_048_576) {
                        MockResponse().setResponseCode(413)
                    } else {
                        MockResponse().setResponseCode(200)
                    }
                }
            }
        val guard = relayGuard(server, TokenProvider { "tok-1" })

        val payload = "lorem ipsum dolor sit amet ".repeat(200)
        repeat(256) { index ->
            guard.tracer("relay-test").span("big-span") { span ->
                span.setAttribute("payload", "$payload$index")
            }
        }
        guard.flush()
        val request = takeRequest()
        assertEquals(256, spanNames(decodeTraces(request)).size)
        assertTrue(decodedBody(request).size > 1_048_576)
        // No retry, no split: one POST, dropped.
        assertNull(server.takeRequest(3, TimeUnit.SECONDS))
        assertEquals(1, server.requestCount)
        assertTrue(guard.diagnostics().exportErrors.isEmpty())
    }

    @Test
    fun `recording never blocks the caller while the relay hangs`() {
        val server = newServer()
        server.enqueue(
            MockResponse().setResponseCode(200).setHeadersDelay(20, TimeUnit.SECONDS),
        )
        val guard = relayGuard(server, TokenProvider { "tok-1" }, timeoutMs = 2_000L)

        val started = System.currentTimeMillis()
        recordSpan(guard)
        guard.logger("relay-test").info("relay log")
        val elapsed = System.currentTimeMillis() - started
        // Recording only enqueues: it returns promptly even though
        // the export will hang past the 2 s timeout.
        assertTrue(elapsed < 2_000, "recording took ${elapsed}ms")
        // Flush times out on the export instead of blocking forever.
        guard.flush()
    }

    @Test
    fun `relay mode with no endpoint and no bearer token builds`() {
        val config =
            spectroConfig {
                serviceName = "s"
                relay {
                    baseUrl = "https://hub.auricvex.tech"
                    tokenProvider = TokenProvider { "tok-1" }
                }
            }
        assertEquals("https://hub.auricvex.tech", config.relay?.baseUrl)
        assertEquals(256, config.relay?.maxExportBatchSize)
        assertEquals(RelayConfig.DEFAULT_MAX_EXPORT_BATCH_SIZE, config.relay?.maxExportBatchSize)
        assertNull(config.endpoint)
    }

    @Test
    fun `a trailing slash is trimmed from the relay base URL`() {
        val config =
            spectroConfig {
                serviceName = "s"
                relay {
                    baseUrl = "https://hub.auricvex.tech/"
                    tokenProvider = TokenProvider { "tok-1" }
                }
            }
        assertEquals("https://hub.auricvex.tech", config.relay?.baseUrl)
    }

    @Test
    fun `relay plus a direct endpoint fails`() {
        val error =
            assertThrows(SpectroError.InvalidConfig::class.java) {
                spectroConfig {
                    serviceName = "s"
                    endpoint = "https://otel.example.com:4318"
                    relay {
                        baseUrl = "https://hub.auricvex.tech"
                        tokenProvider = TokenProvider { "tok-1" }
                    }
                }
            }
        assertTrue(error.detail.contains("relay"))
    }

    @Test
    fun `relay plus a per-signal endpoint fails`() {
        assertThrows(SpectroError.InvalidConfig::class.java) {
            spectroConfig {
                serviceName = "s"
                tracesEndpoint = "https://otel.example.com:4318"
                relay {
                    baseUrl = "https://hub.auricvex.tech"
                    tokenProvider = TokenProvider { "tok-1" }
                }
            }
        }
    }

    @Test
    fun `relay plus a bearer token fails`() {
        assertThrows(SpectroError.InvalidConfig::class.java) {
            spectroConfig {
                serviceName = "s"
                bearerToken = "direct-token"
                relay {
                    baseUrl = "https://hub.auricvex.tech"
                    tokenProvider = TokenProvider { "tok-1" }
                }
            }
        }
    }

    @Test
    fun `relay without a provider fails`() {
        val error =
            assertThrows(SpectroError.InvalidConfig::class.java) {
                spectroConfig {
                    serviceName = "s"
                    relay {
                        baseUrl = "https://hub.auricvex.tech"
                    }
                }
            }
        assertTrue(error.detail.contains("tokenProvider"))
    }

    @Test
    fun `relay without a base URL fails`() {
        assertThrows(SpectroError.InvalidConfig::class.java) {
            spectroConfig {
                serviceName = "s"
                relay {
                    tokenProvider = TokenProvider { "tok-1" }
                }
            }
        }
    }

    @Test
    fun `a blank relay base URL fails`() {
        assertThrows(SpectroError.InvalidConfig::class.java) {
            spectroConfig {
                serviceName = "s"
                relay {
                    baseUrl = "   "
                    tokenProvider = TokenProvider { "tok-1" }
                }
            }
        }
    }

    @Test
    fun `an unparseable relay base URL fails`() {
        assertThrows(SpectroError.InvalidConfig::class.java) {
            spectroConfig {
                serviceName = "s"
                relay {
                    baseUrl = "::::"
                    tokenProvider = TokenProvider { "tok-1" }
                }
            }
        }
    }

    @Test
    fun `a relay base URL without a host fails`() {
        assertThrows(SpectroError.InvalidConfig::class.java) {
            spectroConfig {
                serviceName = "s"
                relay {
                    baseUrl = "http:///v1/traces"
                    tokenProvider = TokenProvider { "tok-1" }
                }
            }
        }
    }

    @Test
    fun `a non-http relay base URL fails`() {
        assertThrows(SpectroError.InvalidConfig::class.java) {
            spectroConfig {
                serviceName = "s"
                relay {
                    baseUrl = "ftp://hub.auricvex.tech"
                    tokenProvider = TokenProvider { "tok-1" }
                }
            }
        }
    }

    @Test
    fun `a relay base URL ending in a signal path fails`() {
        for (suffix in listOf("/v1/traces", "/v1/logs")) {
            val error =
                assertThrows(SpectroError.InvalidConfig::class.java) {
                    spectroConfig {
                        serviceName = "s"
                        relay {
                            baseUrl = "https://hub.auricvex.tech$suffix"
                            tokenProvider = TokenProvider { "tok-1" }
                        }
                    }
                }
            assertTrue(error.detail.contains(suffix))
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 2001])
    fun `a relay batch size outside 1 to 2000 fails`(size: Int) {
        assertThrows(SpectroError.InvalidConfig::class.java) {
            spectroConfig {
                serviceName = "s"
                relay {
                    baseUrl = "https://hub.auricvex.tech"
                    tokenProvider = TokenProvider { "tok-1" }
                    maxExportBatchSize = size
                }
            }
        }
    }

    @Test
    fun `a relay batch size at the bounds builds`() {
        for (size in listOf(1, 2000)) {
            val config =
                spectroConfig {
                    serviceName = "s"
                    relay {
                        baseUrl = "https://hub.auricvex.tech"
                        tokenProvider = TokenProvider { "tok-1" }
                        maxExportBatchSize = size
                    }
                }
            assertEquals(size, config.relay?.maxExportBatchSize)
        }
    }
}
