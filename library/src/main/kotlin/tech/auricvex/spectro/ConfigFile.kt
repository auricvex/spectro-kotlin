package tech.auricvex.spectro

import java.io.File
import java.io.IOException

/**
 * The TOML config file, mirroring spectro (Rust) `Config::from_file`.
 *
 * A **subset** of the OTel declarative schema — a subset, not spec
 * parity. Only TOML is supported: a `.yaml` / `.yml` / `.json` path
 * fails outright. Without an explicit [ConfigBuilder.fromFile] call,
 * no file is read at all.
 *
 * String values support `${VAR}` and `${VAR:-default}` substitution
 * (`$${VAR}` writes a literal `${VAR}`); an unset `${VAR}` fails the
 * load, naming the variable.
 *
 * ```toml
 * [service]
 * name = "my-service"
 * version = "1.0.0"
 * environment = "production"
 *
 * [exporter]                                   # global OTLP exporter
 * endpoint = "http://localhost:4318"
 * timeout_ms = 10000
 * bearer_token = "${OTEL_TOKEN}"
 * headers = { "x-api-key" = "${API_KEY}" }
 * tls_ca_file = "/path/to/ca.pem"
 *
 * [resource]
 * attributes = [
 *   { name = "team", value = "eng" },
 * ]
 *
 * [propagator]
 * composite = ["tracecontext", "baggage"]      # or + "b3"
 *
 * [tracer_provider]
 * exporter = "otlp"                            # otlp | console | none
 * sampler = "parentbased_traceidratio"
 * sampler_arg = 0.25
 *
 * [tracer_provider.otlp]
 * endpoint = "http://traces:4318"
 *
 * [tracer_provider.batch]
 * schedule_delay_ms = 5000
 * max_queue_size = 2048
 * max_export_batch_size = 512
 *
 * [meter_provider]
 * exporter = "otlp"                            # otlp | console | none
 *
 * [logger_provider]
 * exporter = "none"
 *
 * [redaction]
 * mode = "standard"                            # off | standard | strict
 * allow_fields = ["user.email"]
 *
 * [relay]                                      # relay mode (base URL only)
 * base_url = "https://hub.auricvex.tech"       # the token provider is
 *                                              # always code-supplied, via
 *                                              # relay { tokenProvider = ... }
 * ```
 *
 * Not supported: multiple processors per signal, TLS retry policies,
 * custom samplers, sampling rules (builder-only), metric views, the
 * Prometheus listener, and any global disable flag (disable a signal
 * with `exporter = "none"`). A file that sets no endpoint still means
 * console-only.
 */
internal fun loadConfigFile(path: String): LoadedConfigFile {
    if (path.endsWith(".yaml") || path.endsWith(".yml") || path.endsWith(".json")) {
        failFile(path, "only TOML is supported, got '$path'")
    }
    val file = File(path)
    if (!file.isFile) {
        failFile(path, "file does not exist")
    }
    val text =
        try {
            file.readText()
        } catch (e: IOException) {
            failFile(path, "cannot be read: ${e.message}", e)
        }
    val parsed =
        try {
            TomlParser(path, text).parse()
        } catch (e: SpectroError.ConfigFile) {
            throw e
        } catch (e: Exception) {
            failFile(path, e.message ?: "unparseable", e)
        }
    return mapConfigFile(path, parsed)
}

/** The single throw site for config-file load errors. */
private fun failFile(
    path: String,
    detail: String,
    cause: Throwable? = null,
): Nothing = throw SpectroError.ConfigFile(path, detail, cause)

/** The end of the line starting at [from]: the next newline, or the end of the text. */
private fun lineEnd(
    text: String,
    from: Int,
): Int = text.indexOf('\n', from).let { if (it < 0) text.length else it }

private sealed interface TomlValue {
    data class Str(
        val value: String,
    ) : TomlValue

    data class LongVal(
        val value: Long,
    ) : TomlValue

    data class DoubleVal(
        val value: Double,
    ) : TomlValue

    data class BoolVal(
        val value: Boolean,
    ) : TomlValue

    data class ArrayVal(
        val values: List<TomlValue>,
    ) : TomlValue

    data class TableVal(
        val values: Map<String, TomlValue>,
    ) : TomlValue
}

private class TomlParser(
    private val path: String,
    private val text: String,
) {
    private var pos = 0
    private val substitutor = VariableSubstitutor(path)

    fun parse(): Map<String, Map<String, TomlValue>> {
        val sections = LinkedHashMap<String, MutableMap<String, TomlValue>>()
        var section = ""
        sections[section] = LinkedHashMap()
        while (pos < text.length) {
            skipWhitespaceAndComments(newlineCounts = true)
            if (pos >= text.length) {
                break
            }
            if (text[pos] == '[') {
                section = parseSectionHeader(sections)
            } else {
                val end = lineEnd(text, pos)
                val line = text.substring(pos, end)
                pos = end
                parseKeyValue(line, section, sections)
            }
        }
        return sections
    }

    private fun parseSectionHeader(sections: MutableMap<String, MutableMap<String, TomlValue>>): String {
        val close = text.indexOf(']', pos)
        if (close < 0) {
            fail("unclosed section header")
        }
        val section = text.substring(pos + 1, close).trim()
        if (section.isEmpty() || section.startsWith('[')) {
            fail("invalid section header")
        }
        if (section !in sections) {
            sections[section] = LinkedHashMap()
        }
        pos = close + 1
        return section
    }

    private fun parseKeyValue(
        line: String,
        section: String,
        sections: Map<String, MutableMap<String, TomlValue>>,
    ) {
        val equals = findUnquoted(line, '=')
        if (equals < 0) {
            if (line.isBlank()) {
                return
            }
            fail("expected 'key = value', got '$line'")
        }
        val key = line.substring(0, equals).trim()
        if (key.isEmpty() || key.contains(' ') || key.contains('.')) {
            fail("invalid key '$key'")
        }
        val raw = line.substring(equals + 1).trim()
        val table = sections.getValue(section)
        if (table.containsKey(key)) {
            fail("duplicate key '$key' in section '$section'")
        }
        table[key] = parseValue(raw)
    }

    private fun parseValue(raw: String): TomlValue {
        if (raw.isEmpty()) {
            fail("missing value")
        }
        return when {
            raw.startsWith('"') -> TomlValue.Str(substitutor.substitute(parseBasicString(raw)))
            raw.startsWith('\'') -> TomlValue.Str(parseLiteralString(raw))
            raw.startsWith('[') -> parseArray(raw)
            raw.startsWith('{') -> parseInlineTable(raw)
            raw == "true" -> TomlValue.BoolVal(true)
            raw == "false" -> TomlValue.BoolVal(false)
            else -> parseNumber(raw)
        }
    }

    private fun parseBasicString(raw: String): String {
        val out = StringBuilder()
        var index = 1
        while (index < raw.length) {
            val char = raw[index]
            if (char == '"') {
                return out.toString()
            }
            if (char == '\\' && index + 1 < raw.length) {
                val next = raw[index + 1]
                out.append(
                    when (next) {
                        'n' -> '\n'
                        't' -> '\t'
                        'r' -> '\r'
                        '\\' -> '\\'
                        '"' -> '"'
                        else -> fail("unsupported escape '\\$next'")
                    },
                )
                index += 2
                continue
            }
            out.append(char)
            index++
        }
        fail("unterminated string")
    }

    private fun parseLiteralString(raw: String): String {
        val close = raw.indexOf('\'', 1)
        if (close < 0) {
            fail("unterminated string")
        }
        return raw.substring(1, close)
    }

    private fun parseNumber(raw: String): TomlValue {
        val cleaned = raw.replace("_", "")
        cleaned.toLongOrNull()?.let { return TomlValue.LongVal(it) }
        cleaned.toDoubleOrNull()?.let { return TomlValue.DoubleVal(it) }
        fail("invalid value '$raw'")
    }

    private fun parseArray(raw: String): TomlValue.ArrayVal {
        if (!raw.endsWith(']')) {
            fail("multi-line arrays are not supported: '$raw'")
        }
        val inner = raw.substring(1, raw.length - 1).trim()
        if (inner.isEmpty()) {
            return TomlValue.ArrayVal(emptyList())
        }
        return TomlValue.ArrayVal(splitTopLevel(inner).map { parseValue(it.trim()) })
    }

    private fun parseInlineTable(raw: String): TomlValue.TableVal {
        if (!raw.endsWith('}')) {
            fail("unterminated inline table: '$raw'")
        }
        val inner = raw.substring(1, raw.length - 1).trim()
        val values = LinkedHashMap<String, TomlValue>()
        if (inner.isEmpty()) {
            return TomlValue.TableVal(values)
        }
        for (part in splitTopLevel(inner)) {
            val equals = part.indexOf('=')
            if (equals < 0) {
                fail("expected 'key = value' in inline table: '$part'")
            }
            val key = part.substring(0, equals).trim().trim('"', '\'')
            values[key] = parseValue(part.substring(equals + 1).trim())
        }
        return TomlValue.TableVal(values)
    }

    /** Split on top-level commas (not inside strings, arrays, or inline tables). */
    private fun splitTopLevel(text: String): List<String> {
        val cursor = SplitCursor(text)
        for (index in text.indices) {
            cursor.step(index)
        }
        cursor.parts.add(text.substring(cursor.start))
        return cursor.parts.filter { it.isNotBlank() }
    }

    /** One character of [splitTopLevel]'s scan: strings and nesting depth. */
    private class SplitCursor(
        val text: String,
    ) {
        var depth = 0
        var inString: Char? = null
        var start = 0
        val parts = mutableListOf<String>()

        fun step(index: Int) {
            val char = text[index]
            if (inString != null) {
                if (char == inString && text.getOrNull(index - 1) != '\\') {
                    inString = null
                }
                return
            }
            when (char) {
                '"', '\'' -> inString = char
                '[', '{' -> depth++
                ']', '}' -> depth--
                ',' -> {
                    if (depth == 0) {
                        parts.add(text.substring(start, index))
                        start = index + 1
                    }
                }
            }
        }
    }

    private fun findUnquoted(
        line: String,
        target: Char,
    ): Int {
        var inString: Char? = null
        for (index in line.indices) {
            val char = line[index]
            if (inString != null) {
                if (char == inString && line.getOrNull(index - 1) != '\\') {
                    inString = null
                }
            } else {
                when (char) {
                    '"', '\'' -> inString = char
                    '#' -> return -1
                    target -> return index
                }
            }
        }
        return -1
    }

    private fun skipWhitespaceAndComments(newlineCounts: Boolean) {
        while (pos < text.length) {
            val char = text[pos]
            when {
                char == '#' -> skipComment()
                char.isWhitespace() && (newlineCounts || char != '\n') -> pos++
                else -> return
            }
        }
    }

    private fun skipComment() {
        pos = lineEnd(text, pos)
    }

    private fun fail(message: String): Nothing = throw SpectroError.ConfigFile(path, message)
}

/** `${VAR}` / `${VAR:-default}` substitution for basic strings. */
private class VariableSubstitutor(
    private val path: String,
) {
    fun substitute(value: String): String {
        val out = StringBuilder()
        var index = 0
        while (index < value.length) {
            index = substituteStep(value, index, out)
        }
        return out.toString()
    }

    private fun substituteStep(
        value: String,
        index: Int,
        out: StringBuilder,
    ): Int {
        if (value.startsWith("\$\${", index)) {
            out.append("\${")
            return index + 3
        }
        if (value.startsWith("\${", index)) {
            return substituteVariable(value, index, out)
        }
        out.append(value[index])
        return index + 1
    }

    private fun substituteVariable(
        value: String,
        index: Int,
        out: StringBuilder,
    ): Int {
        val close = value.indexOf('}', index + 2)
        if (close < 0) {
            fail("unterminated variable substitution in '$value'")
        }
        val inner = value.substring(index + 2, close)
        val fallback = inner.indexOf(":-")
        val name = if (fallback >= 0) inner.substring(0, fallback) else inner
        val default = if (fallback >= 0) inner.substring(fallback + 2) else null
        val resolved = System.getenv(name)
        when {
            !resolved.isNullOrEmpty() -> out.append(resolved)
            default != null -> out.append(default)
            else -> fail("environment variable '$name' is not set")
        }
        return close + 1
    }

    private fun fail(message: String): Nothing = throw SpectroError.ConfigFile(path, message)
}

private fun mapConfigFile(
    path: String,
    sections: Map<String, Map<String, TomlValue>>,
): LoadedConfigFile {
    val mapper = ConfigFileMapper(path)
    val config = mapper.map(sections)
    return LoadedConfigFile(config, mapper.relayBaseUrl)
}

/** Maps parsed TOML sections onto a [ConfigBuilder], one method per section. */
private class ConfigFileMapper(
    private val path: String,
) {
    private val builder = ConfigBuilder()

    /** Base URL from a `[relay]` section, if any. Never resolved here: the provider is code-supplied. */
    var relayBaseUrl: String? = null
        private set

    fun map(sections: Map<String, Map<String, TomlValue>>): SpectroConfig {
        checkSections(sections)
        mapService(section(sections, "service"))
        mapExporter(section(sections, "exporter"))
        mapResource(section(sections, "resource"))
        mapPropagator(section(sections, "propagator"))
        mapTracer(sections)
        mapSignal(section(sections, "meter_provider"), "meter_provider") {
            builder.metricsEnabled = it
        }
        mapSignal(section(sections, "logger_provider"), "logger_provider") {
            builder.logsEnabled = it
        }
        mapRedaction(section(sections, "redaction"))
        mapRelay(section(sections, "relay"))
        return try {
            builder.build()
        } catch (e: SpectroError.InvalidConfig) {
            throw SpectroError.ConfigFile(path, e.detail, e)
        }
    }

    private fun checkSections(sections: Map<String, Map<String, TomlValue>>) {
        val knownSections =
            setOf(
                "",
                "service",
                "exporter",
                "resource",
                "propagator",
                "tracer_provider",
                "tracer_provider.otlp",
                "tracer_provider.batch",
                "meter_provider",
                "logger_provider",
                "redaction",
                "relay",
            )
        for (section in sections.keys) {
            if (section !in knownSections) {
                failFile(path, "unsupported section '[$section]'")
            }
        }
        for ((key, _) in section(sections, "")) {
            failField(key, "top-level keys are not supported; use a [section]")
        }
    }

    private fun failField(
        field: String,
        message: String,
    ): Nothing = throw SpectroError.ConfigFile(path, "field '$field': $message")

    private fun stringValue(
        table: Map<String, TomlValue>,
        key: String,
    ): String? {
        val value =
            table[key] as? TomlValue.Str
                ?: if (table.containsKey(key)) failField(key, "must be a string") else null
        return value?.value
    }

    private fun longValue(
        table: Map<String, TomlValue>,
        key: String,
    ): Long? {
        val value = table[key]
        return when (value) {
            null -> null
            is TomlValue.LongVal -> value.value
            is TomlValue.DoubleVal -> value.value.toLong()
            else -> failField(key, "must be a number")
        }
    }

    private fun checkKeys(
        table: Map<String, TomlValue>,
        allowed: Set<String>,
        prefix: String,
    ) {
        for (key in table.keys) {
            if (key !in allowed) {
                failField("$prefix.$key", "unsupported field")
            }
        }
    }

    private fun mapService(service: Map<String, TomlValue>) {
        checkKeys(service, setOf("name", "version", "environment"), "service")
        builder.serviceName = stringValue(service, "name")
        builder.serviceVersion = stringValue(service, "version")
        builder.environment = stringValue(service, "environment")
    }

    private fun mapExporter(exporter: Map<String, TomlValue>) {
        checkKeys(
            exporter,
            setOf(
                "endpoint",
                "timeout_ms",
                "bearer_token",
                "headers",
                "tls_ca_file",
                "tls_client_key_file",
                "tls_client_cert_file",
            ),
            "exporter",
        )
        builder.endpoint = stringValue(exporter, "endpoint")
        builder.bearerToken = stringValue(exporter, "bearer_token")
        builder.tlsCaFile = stringValue(exporter, "tls_ca_file")
        builder.tlsClientKeyFile = stringValue(exporter, "tls_client_key_file")
        builder.tlsClientCertFile = stringValue(exporter, "tls_client_cert_file")
        longValue(exporter, "timeout_ms")?.let { builder.timeoutMs = it }
        if (exporter.containsKey("headers") && exporter["headers"] !is TomlValue.TableVal) {
            failField("exporter.headers", "must be an inline table")
        }
        (exporter["headers"] as? TomlValue.TableVal)?.let { headers ->
            for ((key, value) in headers.values) {
                val string =
                    value as? TomlValue.Str
                        ?: failField("exporter.headers.$key", "must be a string")
                builder.headers[key] = string.value
            }
        }
    }

    private fun mapResource(resource: Map<String, TomlValue>) {
        checkKeys(resource, setOf("attributes"), "resource")
        if (resource.containsKey("attributes") && resource["attributes"] !is TomlValue.ArrayVal) {
            failField("resource.attributes", "must be an array of inline tables")
        }
        (resource["attributes"] as? TomlValue.ArrayVal)?.let { attributes ->
            for (item in attributes.values) {
                val table =
                    item as? TomlValue.TableVal
                        ?: failField("resource.attributes", "entries must be inline tables")
                val name =
                    table.values["name"] as? TomlValue.Str
                        ?: failField("resource.attributes", "each entry needs a string 'name'")
                val value =
                    table.values["value"] as? TomlValue.Str
                        ?: failField("resource.attributes", "each entry needs a string 'value'")
                builder.resourceAttributes[name.value] = value.value
            }
        }
    }

    private fun mapPropagator(propagator: Map<String, TomlValue>) {
        checkKeys(propagator, setOf("composite"), "propagator")
        if (propagator.containsKey("composite") && propagator["composite"] !is TomlValue.ArrayVal) {
            failField("propagator.composite", "must be an array of strings")
        }
        (propagator["composite"] as? TomlValue.ArrayVal)?.let { composite ->
            val names =
                composite.values
                    .map {
                        (it as? TomlValue.Str)?.value
                            ?: failField("propagator.composite", "entries must be strings")
                    }.map { it.lowercase() }
                    .toSet()
            val allowed = setOf("tracecontext", "baggage", "b3")
            for (name in names) {
                if (name !in allowed) {
                    failField("propagator.composite", "unsupported propagator '$name'")
                }
            }
            builder.propagation =
                if ("b3" in names) Propagation.B3 else Propagation.TRACE_CONTEXT_BAGGAGE
        }
    }

    private fun mapTracer(sections: Map<String, Map<String, TomlValue>>) {
        val tracer = section(sections, "tracer_provider")
        checkKeys(tracer, setOf("exporter", "sampler", "sampler_arg"), "tracer_provider")
        parseSignalExporter(path, stringValue(tracer, "exporter"))?.let {
            builder.tracesEnabled = it
        }
        val samplerName = stringValue(tracer, "sampler")
        val samplerArg =
            (tracer["sampler_arg"] as? TomlValue.DoubleVal)?.value
                ?: (tracer["sampler_arg"] as? TomlValue.LongVal)?.value?.toDouble()
                ?: if (tracer.containsKey("sampler_arg")) {
                    failField("tracer_provider.sampler_arg", "must be a number")
                } else {
                    null
                }
        if (samplerName != null) {
            builder.sampling = parseSampler(path, samplerName, samplerArg)
        } else if (samplerArg != null) {
            failField("tracer_provider.sampler_arg", "needs a sampler to apply to")
        }
        val tracerOtlp = section(sections, "tracer_provider.otlp")
        checkKeys(tracerOtlp, setOf("endpoint"), "tracer_provider.otlp")
        // A per-signal endpoint enables export for that signal on its own;
        // traces use it when no global endpoint is set (handled in OtelFactory).
        stringValue(tracerOtlp, "endpoint")?.let { builder.tracesEndpoint = it }
        val batch = section(sections, "tracer_provider.batch")
        checkKeys(
            batch,
            setOf("schedule_delay_ms", "max_queue_size", "max_export_batch_size"),
            "tracer_provider.batch",
        )
        longValue(batch, "schedule_delay_ms")?.let { builder.batchScheduleDelayMs = it }
        longValue(batch, "max_queue_size")?.let { builder.batchMaxQueueSize = it.toInt() }
        longValue(batch, "max_export_batch_size")?.let { builder.batchMaxExportBatchSize = it.toInt() }
    }

    /** `meter_provider` / `logger_provider`: only an `exporter` key, enabling the signal. */
    private fun mapSignal(
        section: Map<String, TomlValue>,
        prefix: String,
        apply: (Boolean) -> Unit,
    ) {
        checkKeys(section, setOf("exporter"), prefix)
        parseSignalExporter(path, stringValue(section, "exporter"))?.let(apply)
    }

    private fun mapRedaction(redaction: Map<String, TomlValue>) {
        checkKeys(redaction, setOf("mode", "allow_fields"), "redaction")
        stringValue(redaction, "mode")?.let {
            try {
                builder.redactionMode = RedactionMode.parse(it)
            } catch (e: SpectroError.InvalidConfig) {
                failField("redaction.mode", e.detail)
            }
        }
        if (redaction.containsKey("allow_fields") && redaction["allow_fields"] !is TomlValue.ArrayVal) {
            failField("redaction.allow_fields", "must be an array of strings")
        }
        (redaction["allow_fields"] as? TomlValue.ArrayVal)?.let { fields ->
            for (field in fields.values) {
                val string =
                    field as? TomlValue.Str
                        ?: failField("redaction.allow_fields", "entries must be strings")
                builder.allowFields.add(string.value)
            }
        }
    }

    /**
     * `[relay]`: relay mode from a file, base URL only. The token
     * provider is always code-supplied, so the base URL is recorded
     * here and only becomes a [RelayConfig] when the builder
     * supplies a provider — a file relay without one fails the
     * builder's `build()`, not the file load.
     */
    private fun mapRelay(relay: Map<String, TomlValue>) {
        checkKeys(relay, setOf("base_url"), "relay")
        stringValue(relay, "base_url")?.let { relayBaseUrl = it }
    }
}

/** The named TOML section, or an empty map when absent. */
private fun section(
    sections: Map<String, Map<String, TomlValue>>,
    name: String,
): Map<String, TomlValue> = sections[name] ?: emptyMap()

/** `otlp`/`console` enable the signal, `none` disables it. Null means unset. */
private fun parseSignalExporter(
    path: String,
    raw: String?,
): Boolean? {
    if (raw == null) {
        return null
    }
    return when (raw.lowercase()) {
        "otlp", "console" -> true
        "none" -> false
        else -> throw SpectroError.ConfigFile(
            path,
            "exporter must be otlp, console, or none, got '$raw'",
        )
    }
}

private fun parseSampler(
    path: String,
    name: String,
    arg: Double?,
): Sampling {
    fun argOrFail(): Double =
        arg
            ?: throw SpectroError.ConfigFile(path, "sampler '$name' needs sampler_arg")
    return when (name.lowercase()) {
        "always_on" -> Sampling.AlwaysOn
        "always_off" -> Sampling.AlwaysOff
        "traceidratio" -> Sampling.TraceIdRatio(argOrFail())
        "parentbased_always_on" -> Sampling.ParentBased(Sampling.AlwaysOn)
        "parentbased_always_off" -> Sampling.ParentBased(Sampling.AlwaysOff)
        "parentbased_traceidratio" -> Sampling.ParentBased(Sampling.TraceIdRatio(argOrFail()))
        "jaeger_remote" -> throw SpectroError.ConfigFile(path, "sampler 'jaeger_remote' is rejected")
        else -> throw SpectroError.ConfigFile(path, "unsupported sampler '$name'")
    }
}
