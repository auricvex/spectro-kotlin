package tech.auricvex.spectro

/**
 * Redact an attribute map: string values through the redactor,
 * card-like long values dropped, everything else passed through.
 * The result is what gets set on the span, log record, or metric.
 */
internal fun redactAttributeMap(
    attributes: Map<String, Any>,
    redactor: BuiltInRedactor,
    customRedactor: Redactor?,
): Map<String, Any> {
    if (attributes.isEmpty()) {
        return attributes
    }
    val out = LinkedHashMap<String, Any>(attributes.size)
    for ((key, value) in attributes) {
        when (value) {
            is String -> {
                val redacted =
                    customRedactor?.redact(key, redactor.redact(key, value))
                        ?: redactor.redact(key, value)
                out[key] = redacted
            }
            is Long -> {
                if (redactor.redactLong(key, value) != null) {
                    out[key] = value
                }
                // A dropped long leaves no trace in the map.
            }
            else -> out[key] = value
        }
    }
    return out
}
