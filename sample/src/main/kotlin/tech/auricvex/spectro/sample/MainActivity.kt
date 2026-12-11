package tech.auricvex.spectro.sample

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import tech.auricvex.spectro.Spectro
import tech.auricvex.spectro.SpectroOkHttpInterceptor
import tech.auricvex.spectro.TokenProvider

/**
 * Sample app: initialises spectro console-only (no endpoint, so
 * spans and logs print to Logcat), then demonstrates a traced unit
 * of work and a traced HTTP fetch. Watch Logcat for the span and
 * log output — the trace ID shown here is the one to grep for.
 *
 * Smoke-test hook (not production config): launch with
 * `--es spectro_relay_url http://10.0.2.2:PORT` to init relay mode
 * against a fake relay on the dev machine (the emulator reaches the
 * host at 10.0.2.2), and `--ez spectro_auto_work true` to run one
 * traced unit of work on launch instead of waiting for a tap. The
 * token is a fixed smoke-test value, never a real credential.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val relayUrl = intent.getStringExtra("spectro_relay_url")
        val autoWork = intent.getBooleanExtra("spectro_auto_work", false)
        if (relayUrl != null) {
            Spectro.init {
                serviceName = "spectro-sample"
                serviceVersion = "0.1.0"
                environment = "development"
                relay {
                    baseUrl = relayUrl
                    // Fixed smoke-test values, never real credentials:
                    // the fake relay asserts on both headers.
                    tokenProvider =
                        object : TokenProvider {
                            override suspend fun provideToken(): String? = "sample-smoke-token"

                            override suspend fun provideDpopProof(
                                method: String,
                                url: String,
                            ): String? = "sample-smoke-proof"
                        }
                }
            }
        } else {
            Spectro.init {
                serviceName = "spectro-sample"
                serviceVersion = "0.1.0"
                environment = "development"
            }
        }
        Spectro.autoFlushOnBackground()
        if (autoWork) {
            lifecycleScope.launch(Dispatchers.IO) {
                runTracedWork { _, _ -> }
            }
        }
        setContent {
            MaterialTheme {
                SampleScreen()
            }
        }
    }

    override fun onDestroy() {
        Spectro.shutdown()
        super.onDestroy()
    }
}

// @Composable functions use PascalCase by Compose convention; ktlint 1.5's
// function-naming flags them, so this one is suppressed, not renamed.
@Suppress("ktlint:standard:function-naming")
@Composable
fun SampleScreen() {
    var status by remember { mutableStateOf("Initialised, console-only (no endpoint)") }
    var lastTraceId by remember { mutableStateOf("-") }
    var lastResult by remember { mutableStateOf("-") }
    val scope = rememberCoroutineScope()
    val client =
        remember {
            OkHttpClient
                .Builder()
                .addInterceptor(SpectroOkHttpInterceptor())
                .build()
        }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Spectro sample", style = MaterialTheme.typography.headlineSmall)
        Text(status, style = MaterialTheme.typography.bodyMedium)
        Text("Last trace ID: $lastTraceId", style = MaterialTheme.typography.bodyMedium)
        Text("Last result: $lastResult", style = MaterialTheme.typography.bodyMedium)

        Button(onClick = {
            scope.launch(Dispatchers.IO) {
                runTracedWork { traceId, result ->
                    lastTraceId = traceId
                    lastResult = result
                }
            }
        }) {
            Text("Run traced work")
        }

        Button(onClick = {
            scope.launch(Dispatchers.IO) {
                fetchWithTracing(client) { result ->
                    lastResult = result
                    status = "Fetch done — the CLIENT span is in Logcat"
                }
            }
        }) {
            Text("Fetch with tracing")
        }

        Button(
            onClick = {
                scope.launch(Dispatchers.IO) {
                    flushNow { result -> lastResult = result }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Flush")
        }
    }
}

/** A traced unit of work: a span, a child span, a log, and a counter. */
private suspend fun runTracedWork(update: (traceId: String, result: String) -> Unit) {
    val tracer = Spectro.tracer("sample")
    val logger = Spectro.logger("sample")
    val metrics = Spectro.metrics()
    var traceId = "-"
    tracer.span("sample.work") { span ->
        traceId = span.traceId
        span.setAttribute("work.item", "demo")
        // A secret-looking attribute: redaction must replace it
        // before export (check Logcat).
        span.setAttribute("authorization", "Bearer not-a-real-token")
        logger.info("working inside the span")
        tracer.span("sample.child") {
            Thread.sleep(50)
        }
    }
    metrics.longCounter("sample_work_total").add(1)
    val report = Spectro.current()?.flush()
    withContext(Dispatchers.Main) {
        update(traceId, "traced work done, flush success=${report?.success}")
    }
}

/** A traced HTTP fetch through the interceptor. */
private suspend fun fetchWithTracing(
    client: OkHttpClient,
    update: (result: String) -> Unit,
) {
    val result =
        try {
            val response =
                client
                    .newCall(
                        Request.Builder().url("https://example.com").build(),
                    ).execute()
            response.use { "HTTP ${it.code}" }
        } catch (e: Exception) {
            "fetch failed: ${e.message}"
        }
    withContext(Dispatchers.Main) {
        update(result)
    }
}

private suspend fun flushNow(update: (result: String) -> Unit) {
    val report = Spectro.current()?.flush()
    withContext(Dispatchers.Main) {
        update(
            "flush success=${report?.success}, " +
                "errors=${report?.diagnostics?.exportErrors?.size ?: 0}",
        )
    }
}
