package tech.auricvex.spectro

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Behaviour tests against the real OTel Kotlin SDK, through
 * [TestTelemetry]'s in-memory exporters. No network, no collector.
 */
class TestTelemetryTest {
    private var telemetry: TestTelemetry? = null

    @AfterEach
    fun tearDown() {
        telemetry?.shutdown()
        telemetry = null
    }

    @Test
    fun `a span is captured with its trace and span ids`() {
        telemetry = TestTelemetry.init { serviceName = "test-service" }
        val tracer = telemetry!!.tracer("test")
        tracer.span("do-work") { span ->
            span.setAttribute("work.item", "42")
        }
        telemetry!!.flush()
        val spans = telemetry!!.spans()
        assertEquals(1, spans.size)
        val span = spans[0]
        assertEquals("do-work", span.name)
        assertEquals(32, span.traceId.length)
        assertEquals(16, span.spanId.length)
        assertNull(span.parentSpanId)
        assertEquals("OK", span.status)
        assertEquals("42", span.attributes["work.item"])
    }

    @Test
    fun `nested spans parent correctly`() {
        telemetry = TestTelemetry.init { serviceName = "test-service" }
        val tracer = telemetry!!.tracer("test")
        tracer.span("parent") {
            tracer.span("child") { }
        }
        telemetry!!.flush()
        val spans = telemetry!!.spans()
        assertEquals(2, spans.size)
        val parent = spans.single { it.name == "parent" }
        val child = spans.single { it.name == "child" }
        assertEquals(parent.traceId, child.traceId)
        assertEquals(parent.spanId, child.parentSpanId)
    }

    @Test
    fun `recordError sets error status and an exception event`() {
        telemetry = TestTelemetry.init { serviceName = "test-service" }
        val tracer = telemetry!!.tracer("test")
        val error = IllegalStateException("boom")
        tracer.span("risky") { span ->
            span.recordError(error)
        }
        telemetry!!.flush()
        val span = telemetry!!.spans().single()
        // recordError marks the span failed, and the span{} success
        // path must not overwrite that Error with Ok.
        assertEquals("ERROR", span.status)
        assertEquals(1, span.events.size)
        assertEquals("exception", span.events[0].name)
        assertEquals("java.lang.IllegalStateException", span.events[0].attributes["exception.type"])
        assertEquals("boom", span.events[0].attributes["exception.message"])
        assertEquals("java.lang.IllegalStateException", span.attributes["error.type"])
    }

    @Test
    fun `a throwing block records the error and rethrows`() {
        telemetry = TestTelemetry.init { serviceName = "test-service" }
        val tracer = telemetry!!.tracer("test")
        try {
            tracer.span("risky") { throw IllegalArgumentException("bad input") }
            error("expected the block to throw")
        } catch (e: IllegalArgumentException) {
            assertEquals("bad input", e.message)
        }
        telemetry!!.flush()
        val span = telemetry!!.spans().single()
        assertEquals("ERROR", span.status)
        assertEquals("bad input", span.statusDescription)
        assertEquals("exception", span.events.single().name)
    }

    @Test
    fun `a log inside a span carries its trace and span ids`() {
        telemetry = TestTelemetry.init { serviceName = "test-service" }
        val tracer = telemetry!!.tracer("test")
        val logger = telemetry!!.logger("test")
        tracer.span("work") { span ->
            logger.info("hello from inside", mapOf("item" to "7"))
        }
        telemetry!!.flush()
        val span = telemetry!!.spans().single()
        val log = telemetry!!.logs().single()
        assertEquals("hello from inside", log.body)
        assertEquals("INFO", log.severity)
        assertEquals(span.traceId, log.traceId)
        assertEquals(span.spanId, log.spanId)
        assertEquals("7", log.attributes["item"])
    }

    @Test
    fun `a log outside a span has no trace id`() {
        telemetry = TestTelemetry.init { serviceName = "test-service" }
        telemetry!!.logger("test").info("hello")
        telemetry!!.flush()
        val log = telemetry!!.logs().single()
        assertNull(log.traceId)
        assertNull(log.spanId)
    }

    @Test
    fun `span attributes are redacted at span end`() {
        telemetry = TestTelemetry.init { serviceName = "test-service" }
        val tracer = telemetry!!.tracer("test")
        tracer.span("work") { span ->
            span.setAttribute("authorization", "Bearer secret-token")
            span.setAttribute("user.email", "ade@example.com")
            span.setAttribute("note", "plain text")
            span.setAttribute("card", 4242424242424242L)
            span.setAttribute("count", 42L)
        }
        telemetry!!.flush()
        val span = telemetry!!.spans().single()
        assertEquals(REDACTED, span.attributes["authorization"])
        assertEquals(REDACTED, span.attributes["user.email"])
        assertEquals("plain text", span.attributes["note"])
        assertNotEquals(4242424242424242L, span.attributes["card"])
        assertEquals(42L, span.attributes["count"])
    }

    @Test
    fun `log bodies and attributes are scrubbed`() {
        telemetry = TestTelemetry.init { serviceName = "test-service" }
        val logger = telemetry!!.logger("test")
        logger.info("contact ade@example.com", mapOf("password" to "hunter2", "item" to "ok"))
        telemetry!!.flush()
        val log = telemetry!!.logs().single()
        assertEquals("contact $REDACTED", log.body)
        assertEquals(REDACTED, log.attributes["password"])
        assertEquals("ok", log.attributes["item"])
    }

    @Test
    fun `a drop-route rule drops the span`() {
        telemetry =
            TestTelemetry.init {
                serviceName = "test-service"
                samplingRules =
                    SamplingRules(
                        SamplingRule.DropRoute("/healthz"),
                        SamplingRule.KeepErrors,
                    )
            }
        val tracer = telemetry!!.tracer("test")
        tracer
            .startSpan(
                "GET /healthz",
                SpanKind.SERVER,
                mapOf("http.route" to "/healthz"),
            ).end()
        tracer
            .startSpan(
                "GET /users",
                SpanKind.SERVER,
                mapOf("http.route" to "/users"),
            ).end()
        telemetry!!.flush()
        val spans = telemetry!!.spans()
        assertEquals(1, spans.size)
        assertEquals("GET /users", spans[0].name)
        assertEquals(1L, telemetry!!.diagnostics().droppedByDropRule)
    }

    @Test
    fun `keep-errors rescues an error span the sampler dropped`() {
        telemetry =
            TestTelemetry.init {
                serviceName = "test-service"
                sampling = Sampling.TraceIdRatio(0.0)
                samplingRules = SamplingRules(SamplingRule.KeepErrors)
            }
        val tracer = telemetry!!.tracer("test")
        tracer.span("healthy") { }
        try {
            tracer.span("broken") { throw IllegalStateException("kaboom") }
        } catch (_: IllegalStateException) {
            // Expected; the span is recorded before rethrowing.
        }
        telemetry!!.flush()
        val spans = telemetry!!.spans()
        assertEquals(1, spans.size)
        assertEquals("broken", spans[0].name)
        assertEquals("ERROR", spans[0].status)
        assertEquals(1L, telemetry!!.diagnostics().rescuedSpans)
    }

    @Test
    fun `keep-slow rescues a slow span the sampler dropped`() {
        telemetry =
            TestTelemetry.init {
                serviceName = "test-service"
                sampling = Sampling.TraceIdRatio(0.0)
                samplingRules = SamplingRules(SamplingRule.KeepSlow(5))
            }
        val tracer = telemetry!!.tracer("test")
        tracer.span("slow") { Thread.sleep(30) }
        tracer.span("fast") { }
        telemetry!!.flush()
        val spans = telemetry!!.spans()
        assertEquals(1, spans.size)
        assertEquals("slow", spans[0].name)
        assertTrue((spans[0].durationMs ?: 0) >= 5)
    }

    @Test
    fun `a ratio of zero samples nothing without keep rules`() {
        telemetry =
            TestTelemetry.init {
                serviceName = "test-service"
                sampling = Sampling.TraceIdRatio(0.0)
                samplingRules = SamplingRules.empty()
            }
        val tracer = telemetry!!.tracer("test")
        tracer.span("work") { }
        telemetry!!.flush()
        assertEquals(0, telemetry!!.spans().size)
    }

    @Test
    fun `metrics record counters gauges histograms and up-down counters`() {
        telemetry = TestTelemetry.init { serviceName = "test-service" }
        val metrics = telemetry!!.metrics()
        val requests = metrics.longCounter("requests_total")
        requests.add(3, mapOf("route" to "/users"))
        requests.add(2, mapOf("route" to "/users"))
        requests.add(1, mapOf("route" to "/healthz"))
        val gauge = metrics.longGauge("queue_depth")
        gauge.record(7)
        gauge.record(4)
        val histogram = metrics.longHistogram("request_duration_ms")
        histogram.record(120)
        histogram.record(80)
        val upDown = metrics.longUpDownCounter("active_requests")
        upDown.add(5)
        upDown.add(-2)
        val points = telemetry!!.metricsSnapshot()

        fun point(
            name: String,
            route: String? = null,
        ): MetricPoint = points.single { it.name == name && (route == null || it.attributes["route"] == route) }
        assertEquals(5.0, point("requests_total", "/users").value)
        assertEquals(2L, point("requests_total", "/users").count)
        assertEquals(1.0, point("requests_total", "/healthz").value)
        assertEquals(4.0, point("queue_depth").value)
        assertEquals(200.0, point("request_duration_ms").value)
        assertEquals(2L, point("request_duration_ms").count)
        assertEquals(3.0, point("active_requests").value)
    }

    @Test
    fun `metric labels are redacted`() {
        telemetry = TestTelemetry.init { serviceName = "test-service" }
        val metrics = telemetry!!.metrics()
        metrics.longCounter("events").add(1, mapOf("user.email" to "ade@example.com", "route" to "/ok"))
        val point = telemetry!!.metricsSnapshot().single()
        assertEquals(REDACTED, point.attributes["user.email"])
        assertEquals("/ok", point.attributes["route"])
    }

    @Test
    fun `a negative counter add fails`() {
        telemetry = TestTelemetry.init { serviceName = "test-service" }
        try {
            telemetry!!.metrics().longCounter("c").add(-1)
            error("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("negative"))
        }
    }

    @Test
    fun `a parent traceparent is continued`() {
        telemetry = TestTelemetry.init { serviceName = "test-service" }
        val tracer = telemetry!!.tracer("test")
        val headers =
            mapOf(
                "traceparent" to "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
            )
        tracer.startSpan("child", SpanKind.SERVER, emptyMap(), parentHeaders = headers).end()
        telemetry!!.flush()
        val span = telemetry!!.spans().single()
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", span.traceId)
        assertEquals("00f067aa0ba902b7", span.parentSpanId)
    }

    @Test
    fun `the okhttp interceptor injects traceparent and records the exchange`() {
        telemetry = TestTelemetry.init { serviceName = "test-service" }
        val server = MockWebServer()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor(
                        SpectroOkHttpInterceptor(telemetry!!.guard) { request ->
                            if (request.url.encodedPath == "/users/123") "/users/{id}" else null
                        },
                    ).build()
            val response =
                client
                    .newCall(
                        Request.Builder().url(server.url("/users/123")).build(),
                    ).execute()
            response.close()
            val recorded = server.takeRequest()
            val traceparent = recorded.getHeader("traceparent")
            assertNotNull(traceparent)
            val parts = traceparent!!.split("-")
            assertEquals("00", parts[0])
            assertEquals(32, parts[1].length)
            assertEquals(16, parts[2].length)
            // Flags 01 (sampled) or 03 (sampled + random trace id):
            // the SDK marks randomly generated trace ids with the
            // random bit, so assert the sampled bit, not the byte.
            assertEquals(1, parts[3].toInt(16) and 0x01)
            telemetry!!.flush()
            val span = telemetry!!.spans().single()
            assertEquals("GET /users/{id}", span.name)
            assertEquals(parts[1], span.traceId)
            assertEquals(parts[2], span.spanId)
            assertEquals("CLIENT", span.kind)
            assertEquals("GET", span.attributes["http.request.method"])
            assertEquals("/users/{id}", span.attributes["http.route"])
            assertEquals(200L, span.attributes["http.response.status_code"])
            assertEquals("OK", span.status)
            // The concrete path never becomes a label.
            assertTrue(span.attributes.values.none { it == "/users/123" })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `the okhttp interceptor marks a 500 as an error`() {
        telemetry = TestTelemetry.init { serviceName = "test-service" }
        val server = MockWebServer()
        try {
            server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor(SpectroOkHttpInterceptor(telemetry!!.guard))
                    .build()
            val response = client.newCall(Request.Builder().url(server.url("/x")).build()).execute()
            response.close()
            telemetry!!.flush()
            val span = telemetry!!.spans().single()
            assertEquals("HTTP GET", span.name)
            assertEquals(500L, span.attributes["http.response.status_code"])
            assertEquals("ERROR", span.status)
            assertNull(span.attributes["http.route"])
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `flush reports success and shutdown is idempotent`() {
        telemetry = TestTelemetry.init { serviceName = "test-service" }
        telemetry!!.tracer("test").span("work") { }
        val flush = telemetry!!.flush()
        assertTrue(flush.success)
        assertNull(flush.firstError)
        val first = telemetry!!.shutdown()
        assertTrue(first.success)
        val second = telemetry!!.shutdown()
        assertTrue(second.success)
    }

    @Test
    fun `reset clears captured spans logs and metrics`() {
        telemetry = TestTelemetry.init { serviceName = "test-service" }
        telemetry!!.tracer("test").span("work") { }
        telemetry!!.logger("test").info("hi")
        telemetry!!.metrics().longCounter("c").add(1)
        telemetry!!.flush()
        assertEquals(1, telemetry!!.spans().size)
        assertEquals(1, telemetry!!.logs().size)
        assertEquals(1, telemetry!!.metricsSnapshot().size)
        telemetry!!.reset()
        assertEquals(0, telemetry!!.spans().size)
        assertEquals(0, telemetry!!.logs().size)
        assertEquals(0, telemetry!!.metricsSnapshot().size)
    }
}

class SpectroInitTest {
    @AfterEach
    fun tearDown() {
        Spectro.shutdown()
    }

    @Test
    fun `a second init fails cleanly instead of crashing`() {
        val first = Spectro.init { serviceName = "init-test" }
        try {
            try {
                Spectro.init { serviceName = "init-test" }
                error("expected AlreadyInitialized")
            } catch (e: SpectroError.AlreadyInitialized) {
                assertTrue(e.message!!.contains("already initialized"))
            }
            assertTrue(Spectro.isInitialized())
            assertEquals("init-test", Spectro.current()!!.serviceName)
            // The live guard still works after the failed second init.
            Spectro.tracer("test").span("work") { }
        } finally {
            first.shutdown()
        }
        assertEquals(false, Spectro.isInitialized())
        // And init works again after shutdown.
        Spectro.init { serviceName = "init-test-2" }.shutdown()
    }

    @Test
    fun `using spectro before init fails with NotInitialized`() {
        try {
            Spectro.tracer("test")
            error("expected NotInitialized")
        } catch (e: SpectroError.NotInitialized) {
            assertTrue(e.message!!.contains("not initialized"))
        }
    }

    @Test
    fun `flush on a live guard works with no endpoint`() {
        val guard = Spectro.init { serviceName = "console-only" }
        try {
            assertEquals(false, guard.exporting)
            val report = runBlocking { guard.flushAsync() }
            assertTrue(report.success)
        } finally {
            guard.shutdown()
        }
    }
}
