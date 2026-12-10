package tech.auricvex.spectro

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ConfigTest {
    @Test
    fun `defaults are parent-based always-on with keep-errors rules`() {
        val config = spectroConfig { serviceName = "my-service" }
        assertEquals("my-service", config.serviceName)
        assertEquals(Sampling.ParentBased(Sampling.AlwaysOn), config.sampling)
        assertEquals(SamplingRules.defaults().rules, config.samplingRules.rules)
        assertEquals(RedactionMode.STANDARD, config.redactionMode)
        assertEquals(Propagation.TRACE_CONTEXT_BAGGAGE, config.propagation)
        assertTrue(config.tracesEnabled)
        assertTrue(config.logsEnabled)
        assertTrue(config.metricsEnabled)
        assertEquals(null, config.endpoint)
        assertEquals(10_000L, config.timeoutMs)
    }

    @Test
    fun `a blank service name fails naming the value`() {
        val error =
            assertThrows(SpectroError.InvalidConfig::class.java) {
                spectroConfig { serviceName = "   " }
            }
        assertTrue(error.detail.contains("serviceName"))
    }

    @Test
    fun `a missing service name fails`() {
        assertThrows(SpectroError.InvalidConfig::class.java) {
            spectroConfig { }
        }
    }

    @Test
    fun `a non-http endpoint fails`() {
        val error =
            assertThrows(SpectroError.InvalidConfig::class.java) {
                spectroConfig {
                    serviceName = "s"
                    endpoint = "ftp://example.com:4318"
                }
            }
        assertTrue(error.detail.contains("http"))
    }

    @Test
    fun `an unparseable endpoint fails as invalid config`() {
        val error =
            assertThrows(SpectroError.InvalidConfig::class.java) {
                spectroConfig {
                    serviceName = "s"
                    endpoint = "::::"
                }
            }
        assertTrue(error.detail.contains("endpoint"))
    }

    @Test
    fun `an endpoint without a host fails`() {
        assertThrows(SpectroError.InvalidConfig::class.java) {
            spectroConfig {
                serviceName = "s"
                endpoint = "http:///v1/traces"
            }
        }
    }

    @Test
    fun `a trailing slash is trimmed from the endpoint`() {
        val config =
            spectroConfig {
                serviceName = "s"
                endpoint = "https://otel.example.com:4318/"
            }
        assertEquals("https://otel.example.com:4318", config.endpoint)
    }

    @Test
    fun `a ratio outside 0-1 fails`() {
        val error =
            assertThrows(SpectroError.InvalidConfig::class.java) {
                spectroConfig {
                    serviceName = "s"
                    sampling = Sampling.TraceIdRatio(1.5)
                }
            }
        assertTrue(error.detail.contains("1.5"))
    }

    @Test
    fun `a half-set tls key-cert pair fails`() {
        assertThrows(SpectroError.InvalidConfig::class.java) {
            spectroConfig {
                serviceName = "s"
                tlsClientKeyFile = "/tmp/key.pem"
            }
        }
    }

    @Test
    fun `sampling rules validate`() {
        assertThrows(SpectroError.InvalidConfig::class.java) {
            spectroConfig {
                serviceName = "s"
                samplingRules = SamplingRules(SamplingRule.DropRoute("  "))
            }
        }
        assertThrows(SpectroError.InvalidConfig::class.java) {
            spectroConfig {
                serviceName = "s"
                samplingRules = SamplingRules(SamplingRule.DropStatusRange(500, 400))
            }
        }
        assertThrows(SpectroError.InvalidConfig::class.java) {
            spectroConfig {
                serviceName = "s"
                samplingRules = SamplingRules(SamplingRule.KeepSlow(0))
            }
        }
    }

    @Test
    fun `a toml file loads and the builder wins over it`(
        @TempDir dir: File,
    ) {
        val file = File(dir, "spectro.toml")
        file.writeText(
            """
            [service]
            name = "from-file"
            version = "1.0.0"
            environment = "staging"

            [exporter]
            endpoint = "http://localhost:4318"
            timeout_ms = 3000
            headers = { "x-api-key" = "file-key" }

            [tracer_provider]
            sampler = "parentbased_traceidratio"
            sampler_arg = 0.25

            [redaction]
            mode = "strict"
            allow_fields = ["user.email"]
            """.trimIndent(),
        )
        val config =
            ConfigBuilder()
                .fromFile(file.absolutePath)
                .apply {
                    serviceName = "from-builder"
                    headers["x-api-key"] = "builder-key"
                }.build()
        assertEquals("from-builder", config.serviceName)
        assertEquals("1.0.0", config.serviceVersion)
        assertEquals("staging", config.environment)
        assertEquals("http://localhost:4318", config.endpoint)
        assertEquals(3_000L, config.timeoutMs)
        assertEquals("builder-key", config.headers["x-api-key"])
        assertEquals(Sampling.ParentBased(Sampling.TraceIdRatio(0.25)), config.sampling)
        assertEquals(RedactionMode.STRICT, config.redactionMode)
        assertTrue(config.allowFields.contains("user.email"))
    }

    @Test
    fun `a toml file with variable substitution`(
        @TempDir dir: File,
    ) {
        val file = File(dir, "spectro.toml")
        file.writeText(
            """
            [service]
            name = "s"

            [exporter]
            endpoint = "http://localhost:4318"
            bearer_token = "${'$'}{MISSING_TOKEN:-fallback-token}"
            """.trimIndent(),
        )
        val config = ConfigBuilder().fromFile(file.absolutePath).build()
        assertEquals("fallback-token", config.bearerToken)
    }

    @Test
    fun `a missing file fails naming the file`(
        @TempDir dir: File,
    ) {
        val missing = File(dir, "nope.toml").absolutePath
        val error =
            assertThrows(SpectroError.ConfigFile::class.java) {
                ConfigBuilder().fromFile(missing)
            }
        assertEquals(missing, error.path)
    }

    @Test
    fun `a yaml path fails outright`(
        @TempDir dir: File,
    ) {
        val file = File(dir, "spectro.yaml")
        file.writeText("service:\n  name: s\n")
        assertThrows(SpectroError.ConfigFile::class.java) {
            ConfigBuilder().fromFile(file.absolutePath)
        }
    }

    @Test
    fun `an unknown section fails naming the field`(
        @TempDir dir: File,
    ) {
        val file = File(dir, "spectro.toml")
        file.writeText("[service]\nname = \"s\"\n\n[prometheus]\nport = 9464\n")
        val error =
            assertThrows(SpectroError.ConfigFile::class.java) {
                ConfigBuilder().fromFile(file.absolutePath)
            }
        assertTrue(error.detail.contains("prometheus"))
    }

    @Test
    fun `an unset variable fails naming the variable`(
        @TempDir dir: File,
    ) {
        val file = File(dir, "spectro.toml")
        file.writeText(
            "[service]\nname = \"s\"\n\n[exporter]\nendpoint = \"http://localhost:4318\"\n" +
                "bearer_token = \"${'$'}{DEFINITELY_NOT_SET_TOKEN_XYZ}\"\n",
        )
        val error =
            assertThrows(SpectroError.ConfigFile::class.java) {
                ConfigBuilder().fromFile(file.absolutePath)
            }
        assertTrue(error.detail.contains("DEFINITELY_NOT_SET_TOKEN_XYZ"))
    }

    @Test
    fun `a bad sampler name fails`(
        @TempDir dir: File,
    ) {
        val file = File(dir, "spectro.toml")
        file.writeText("[service]\nname = \"s\"\n\n[tracer_provider]\nsampler = \"jaeger_remote\"\n")
        val error =
            assertThrows(SpectroError.ConfigFile::class.java) {
                ConfigBuilder().fromFile(file.absolutePath)
            }
        assertTrue(error.detail.contains("jaeger_remote"))
    }

    @Test
    fun `a per-signal endpoint and disabled logs load`(
        @TempDir dir: File,
    ) {
        val file = File(dir, "spectro.toml")
        file.writeText(
            """
            [service]
            name = "s"

            [tracer_provider.otlp]
            endpoint = "http://traces:4318"

            [logger_provider]
            exporter = "none"
            """.trimIndent(),
        )
        val config = ConfigBuilder().fromFile(file.absolutePath).build()
        assertEquals("http://traces:4318", config.tracesEndpoint)
        assertEquals(null, config.endpoint)
        assertFalse(config.logsEnabled)
        assertTrue(config.tracesEnabled)
    }

    @Test
    fun `redaction mode from a file parses`() {
        val config =
            ConfigBuilder()
                .apply {
                    serviceName = "s"
                    redactionMode = RedactionMode.parse("strict")
                }.build()
        assertEquals(RedactionMode.STRICT, config.redactionMode)
    }

    @Test
    fun `a relay section loads its base URL when the builder supplies a provider`(
        @TempDir dir: File,
    ) {
        val file = File(dir, "spectro.toml")
        file.writeText(
            """
            [service]
            name = "s"

            [relay]
            base_url = "https://hub.auricvex.tech"
            """.trimIndent(),
        )
        val config =
            ConfigBuilder()
                .fromFile(file.absolutePath)
                .apply {
                    relay { tokenProvider = TokenProvider { "tok-1" } }
                }.build()
        assertEquals("https://hub.auricvex.tech", config.relay?.baseUrl)
        assertEquals(256, config.relay?.maxExportBatchSize)
        assertNull(config.endpoint)
    }

    @Test
    fun `a relay section without a code provider fails`(
        @TempDir dir: File,
    ) {
        val file = File(dir, "spectro.toml")
        file.writeText("[service]\nname = \"s\"\n\n[relay]\nbase_url = \"https://hub.auricvex.tech\"\n")
        assertThrows(SpectroError.InvalidConfig::class.java) {
            ConfigBuilder().fromFile(file.absolutePath).build()
        }
    }

    @Test
    fun `a relay section plus a file endpoint fails when a provider is supplied`(
        @TempDir dir: File,
    ) {
        val file = File(dir, "spectro.toml")
        file.writeText(
            """
            [service]
            name = "s"

            [exporter]
            endpoint = "http://localhost:4318"

            [relay]
            base_url = "https://hub.auricvex.tech"
            """.trimIndent(),
        )
        assertThrows(SpectroError.InvalidConfig::class.java) {
            ConfigBuilder()
                .fromFile(file.absolutePath)
                .apply {
                    relay { tokenProvider = TokenProvider { "tok-1" } }
                }.build()
        }
    }

    @Test
    fun `a builder relay base URL wins over the file`(
        @TempDir dir: File,
    ) {
        val file = File(dir, "spectro.toml")
        file.writeText(
            """
            [service]
            name = "s"

            [relay]
            base_url = "https://file.auricvex.tech"
            """.trimIndent(),
        )
        val config =
            ConfigBuilder()
                .fromFile(file.absolutePath)
                .apply {
                    relay {
                        baseUrl = "https://builder.auricvex.tech"
                        tokenProvider = TokenProvider { "tok-1" }
                    }
                }.build()
        assertEquals("https://builder.auricvex.tech", config.relay?.baseUrl)
    }

    @Test
    fun `a token provider in the relay section fails - providers are code-only`(
        @TempDir dir: File,
    ) {
        val file = File(dir, "spectro.toml")
        file.writeText(
            "[service]\nname = \"s\"\n\n[relay]\nbase_url = \"https://hub.auricvex.tech\"\n" +
                "token_provider = \"tok-1\"\n",
        )
        val error =
            assertThrows(SpectroError.ConfigFile::class.java) {
                ConfigBuilder().fromFile(file.absolutePath)
            }
        assertTrue(error.detail.contains("token_provider"))
    }
}
