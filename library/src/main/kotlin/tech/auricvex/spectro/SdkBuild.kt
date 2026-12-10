package tech.auricvex.spectro

import io.opentelemetry.kotlin.OpenTelemetrySdk

/**
 * What [buildSdk] built. The in-memory exporters are only set in
 * test mode ([TestTelemetry]); production builds leave them null.
 */
internal class SdkBuild(
    val sdk: OpenTelemetrySdk,
    val spanExporter: io.opentelemetry.kotlin.tracing.export.InMemorySpanExporter?,
    val logExporter: io.opentelemetry.kotlin.logging.export.InMemoryLogRecordExporter?,
)
