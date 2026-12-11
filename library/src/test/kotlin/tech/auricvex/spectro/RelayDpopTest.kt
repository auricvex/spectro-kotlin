package tech.auricvex.spectro

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * DPoP proofs in relay mode, against a fake relay (MockWebServer).
 * Split out of [RelayModeTest] so neither class trips detekt's
 * LargeClass rule: this file owns the proof behaviour, RelayModeTest
 * owns the token, transport, and response-code behaviour. Same
 * helpers, same shape — every test asserts on the requests the
 * exporter actually made.
 *
 * The batch schedule delay is 60 s in these tests, so exports happen
 * only on [Guard.flush]; a flush is one batch per signal.
 */
class RelayDpopTest {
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

    @Test
    fun `the DPoP proof is sent on traces and logs, bound to method and URL`() {
        val server = newServer()
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(MockResponse().setResponseCode(200))
        val proofCalls = mutableListOf<Pair<String, String>>()
        val provider =
            object : TokenProvider {
                override suspend fun provideToken(): String? = "tok-1"

                override suspend fun provideDpopProof(
                    method: String,
                    url: String,
                ): String? {
                    proofCalls.add(method to url)
                    return "proof-for-$url"
                }
            }
        val guard = relayGuard(server, provider, logs = true)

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
        val base = server.url("/").toString().trimEnd('/')
        assertEquals("proof-for-$base/v1/traces", traces.getHeader("DPoP"))
        assertEquals("proof-for-$base/v1/logs", logs.getHeader("DPoP"))
        assertEquals("Bearer tok-1", traces.getHeader("Authorization"))
        assertEquals("Bearer tok-1", logs.getHeader("Authorization"))
        // Each proof was bound to the exact request it accompanied.
        // Sorted order is alphabetical: /v1/logs sorts before /v1/traces.
        assertEquals(
            listOf("POST" to "$base/v1/logs", "POST" to "$base/v1/traces"),
            proofCalls.sortedBy { it.second },
        )
        val diagnostics = guard.diagnostics()
        assertEquals(2, diagnostics.dpopProofCalls)
        assertEquals(0, diagnostics.dpopProofNulls)
        assertEquals(0, diagnostics.dpopProofTimeouts)
        assertEquals(0, diagnostics.dpopProofThrows)
    }

    @Test
    fun `the DPoP proof is fresh per request`() {
        val server = newServer()
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(MockResponse().setResponseCode(200))
        val proofCalls = mutableListOf<Pair<String, String>>()
        val calls = AtomicInteger(0)
        val provider =
            object : TokenProvider {
                override suspend fun provideToken(): String? = "tok-1"

                override suspend fun provideDpopProof(
                    method: String,
                    url: String,
                ): String? {
                    proofCalls.add(method to url)
                    return "proof-${calls.incrementAndGet()}"
                }
            }
        val guard = relayGuard(server, provider)
        val base = server.url("/").toString().trimEnd('/')

        recordSpan(guard)
        guard.flush()
        val first = takeRequest()
        assertEquals("proof-1", first.getHeader("DPoP"))

        recordSpan(guard)
        guard.flush()
        val second = takeRequest()
        assertEquals("proof-2", second.getHeader("DPoP"))

        // Same method and URL both times, a new proof each time: the
        // proof is per send attempt, not cached across requests.
        assertEquals(
            listOf("POST" to "$base/v1/traces", "POST" to "$base/v1/traces"),
            proofCalls,
        )
        assertEquals(2, guard.diagnostics().dpopProofCalls)
    }

    @Test
    fun `a null proof sends Bearer only, no DPoP header`() {
        val server = newServer()
        server.enqueue(MockResponse().setResponseCode(401))
        val provider =
            object : TokenProvider {
                override suspend fun provideToken(): String? = "tok-1"

                override suspend fun provideDpopProof(
                    method: String,
                    url: String,
                ): String? = null
            }
        val guard = relayGuard(server, provider)

        recordSpan(guard)
        guard.flush()
        val request = takeRequest()
        assertEquals("Bearer tok-1", request.getHeader("Authorization"))
        assertNull(request.getHeader("DPoP"))

        // No retry follows: the relay 401s a token without its proof.
        assertNull(server.takeRequest(2, TimeUnit.SECONDS))
        assertEquals(1, server.requestCount)

        val diagnostics = guard.diagnostics()
        assertEquals(1, diagnostics.dpopProofCalls)
        assertEquals(1, diagnostics.dpopProofNulls)
        assertEquals(0, diagnostics.dpopProofTimeouts)
        assertEquals(0, diagnostics.dpopProofThrows)
        assertTrue(diagnostics.exportErrors.isEmpty())
    }

    @Test
    fun `a proof that never returns fails open within about five seconds`() {
        val server = newServer()
        server.enqueue(MockResponse().setResponseCode(401))
        val provider =
            object : TokenProvider {
                override suspend fun provideToken(): String? = "tok-1"

                override suspend fun provideDpopProof(
                    method: String,
                    url: String,
                ): String? = suspendCancellableCoroutine { }
            }
        val guard = relayGuard(server, provider)

        recordSpan(guard)
        val started = System.currentTimeMillis()
        guard.flush()
        val elapsed = System.currentTimeMillis() - started
        // The headers lambda gives up at the shared 5 s bound; the
        // request then goes out with the token but no proof.
        assertTrue(elapsed >= 4_000, "flush took ${elapsed}ms, expected the ~5 s provider bound")
        assertTrue(elapsed < 20_000, "flush took ${elapsed}ms")

        val request = takeRequest()
        assertEquals("Bearer tok-1", request.getHeader("Authorization"))
        assertNull(request.getHeader("DPoP"))
        assertNull(server.takeRequest(2, TimeUnit.SECONDS))
        assertEquals(1, server.requestCount)

        val diagnostics = guard.diagnostics()
        assertEquals(1, diagnostics.dpopProofCalls)
        assertEquals(1, diagnostics.dpopProofTimeouts)
        assertEquals(0, diagnostics.dpopProofNulls)
        assertEquals(0, diagnostics.dpopProofThrows)
        assertEquals(0, diagnostics.tokenProviderTimeouts)
    }

    @Test
    fun `a throwing proof sends Bearer only and nothing escapes`() {
        val server = newServer()
        server.enqueue(MockResponse().setResponseCode(401))
        val provider =
            object : TokenProvider {
                override suspend fun provideToken(): String? = "tok-1"

                override suspend fun provideDpopProof(
                    method: String,
                    url: String,
                ): String? = error("boom")
            }
        val guard = relayGuard(server, provider)

        recordSpan(guard)
        // The provider throw must not escape into the caller: flush
        // returns normally and the request still goes out.
        guard.flush()
        val request = takeRequest()
        assertEquals("Bearer tok-1", request.getHeader("Authorization"))
        assertNull(request.getHeader("DPoP"))
        assertNull(server.takeRequest(2, TimeUnit.SECONDS))
        assertEquals(1, server.requestCount)

        val diagnostics = guard.diagnostics()
        assertEquals(1, diagnostics.dpopProofCalls)
        assertEquals(1, diagnostics.dpopProofThrows)
        assertEquals(0, diagnostics.dpopProofNulls)
        assertEquals(0, diagnostics.dpopProofTimeouts)
        assertEquals(0, diagnostics.tokenProviderThrows)
        assertTrue(diagnostics.exportErrors.isEmpty())
    }

    @Test
    fun `no token means the proof provider is never called`() {
        val server = newServer()
        server.enqueue(MockResponse().setResponseCode(401))
        val proofCalls = AtomicInteger(0)
        val provider =
            object : TokenProvider {
                override suspend fun provideToken(): String? = null

                override suspend fun provideDpopProof(
                    method: String,
                    url: String,
                ): String? {
                    proofCalls.incrementAndGet()
                    return "proof-1"
                }
            }
        val guard = relayGuard(server, provider)

        recordSpan(guard)
        guard.flush()
        val request = takeRequest()
        assertNull(request.getHeader("Authorization"))
        assertNull(request.getHeader("DPoP"))
        assertEquals(0, proofCalls.get())

        val diagnostics = guard.diagnostics()
        assertEquals(1, diagnostics.tokenProviderCalls)
        assertEquals(1, diagnostics.tokenProviderNulls)
        assertEquals(0, diagnostics.dpopProofCalls)
    }
}
