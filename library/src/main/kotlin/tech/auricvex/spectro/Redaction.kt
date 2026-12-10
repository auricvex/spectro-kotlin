package tech.auricvex.spectro

/**
 * Built-in redaction, ported from spectro (Rust) `redaction::builtin`.
 *
 * Hand-rolled, regex-free matchers: `Authorization` / `Cookie` /
 * `x-api-key` header values, Bearer tokens, JWTs, generic high-entropy
 * API keys, AWS access keys, email addresses, Luhn-checked card-like
 * numbers, and password / private-key / blob value shapes — not just
 * the field names.
 *
 * It runs everywhere telemetry leaves the process: span attributes are
 * redacted on span end before export, log fields and bodies are
 * scrubbed as the record is built, metric labels are redacted at bind
 * time. Never log `Authorization`, `Cookie`, or `x-api-key` values.
 */
public enum class RedactionMode {
    /** No redaction: every value passes through unchanged. Opt out explicitly. */
    OFF,

    /**
     * Redact sensitive-named fields and secret-shaped values, and scrub
     * secret-like spans out of free text. Innocent values pass through.
     */
    STANDARD,

    /**
     * [STANDARD], plus fail-closed field gating: every string value
     * whose field is not on the allowlist is redacted. Numbers and
     * booleans still pass, except card-like integers.
     */
    STRICT,

    ;

    public companion object {
        /**
         * Parse a mode name, case-insensitively.
         *
         * @throws SpectroError.InvalidConfig for anything other than
         * `off`, `standard`, or `strict`.
         */
        @Throws(SpectroError.InvalidConfig::class)
        public fun parse(raw: String): RedactionMode =
            when (raw.trim().lowercase()) {
                "off" -> OFF
                "standard" -> STANDARD
                "strict" -> STRICT
                else -> throw SpectroError.InvalidConfig(
                    "redaction mode must be off, standard, or strict, got '$raw'",
                )
            }
    }
}

/** The value a redacted field or secret is replaced with. */
public const val REDACTED: String = "[redacted]"

/**
 * Redacts one attribute value. A custom [Redactor] set on the config
 * runs *after* the built-in one, so custom patterns add to the
 * built-in set — they can never un-redact a built-in secret.
 */
public fun interface Redactor {
    /**
     * Redact the string [value] of the field named [field].
     * Return the value unchanged to pass it through.
     */
    public fun redact(
        field: String,
        value: String,
    ): String
}

/**
 * The built-in redactor: sensitive field names, secret-shaped values,
 * and free-text scrubbing, in one place.
 *
 * Allowlisted fields pass through in every mode. Matching is
 * case-insensitive and ignores `.` / `_` / `-` differences, so
 * `user.email`, `user_email`, and `user-email` are the same field.
 */
public class BuiltInRedactor public constructor(
    private val mode: RedactionMode = RedactionMode.STANDARD,
    allowFields: Set<String> = emptySet(),
) : Redactor {
    private val allowlist: Set<String> = allowFields.map { normalizeField(it) }.toSet()

    /**
     * Redact the string [value] of the field named [field].
     * Allowlisted fields always pass through, in every mode.
     */
    override fun redact(
        field: String,
        value: String,
    ): String =
        when {
            mode == RedactionMode.OFF || isAllowlisted(field) -> value
            isSensitiveField(field) || wholeValueIsSecret(value) -> REDACTED
            mode == RedactionMode.STRICT -> REDACTED
            else -> scrubText(value)
        }

    /**
     * Redact a long [value]. Returns null when the attribute must be
     * dropped entirely: a sensitive-named field, or a card-like
     * integer (13–19 digits passing the Luhn check). Strict mode does
     * not drop numbers.
     */
    public fun redactLong(
        field: String,
        value: Long,
    ): Long? =
        when {
            mode == RedactionMode.OFF || isAllowlisted(field) -> value
            isSensitiveField(field) -> null
            luhnValid(value.toString().trimStart('-')) -> null
            else -> value
        }

    /**
     * Scrub secret-like spans out of free text (log bodies, rendered
     * lines), replacing each with [REDACTED] so the text stays
     * readable. In [RedactionMode.OFF] the text passes through.
     */
    public fun scrubText(text: String): String {
        if (mode == RedactionMode.OFF || text.isEmpty()) {
            return text
        }
        var out = scrubPemBlocks(text)
        out = scrubTokens(out)
        return out
    }

    private fun isAllowlisted(field: String): Boolean = normalizeField(field) in allowlist

    private fun scrubPemBlocks(text: String): String {
        val begin = text.indexOf("-----BEGIN ")
        if (begin < 0) {
            return text
        }
        val endMarker = text.indexOf("-----END ", begin)
        if (endMarker < 0) {
            return text.substring(0, begin) + REDACTED
        }
        val endLine = text.indexOf('\n', endMarker).let { if (it < 0) text.length else it }
        return text.substring(0, begin) + REDACTED + text.substring(endLine)
    }

    private fun scrubTokens(text: String): String {
        val out = StringBuilder(text.length)
        var index = 0
        var previousWasBearer = false
        while (index < text.length) {
            val char = text[index]
            if (char.isWhitespace()) {
                out.append(char)
                index++
                continue
            }
            var end = index
            while (end < text.length && !text[end].isWhitespace()) {
                end++
            }
            val token = text.substring(index, end)
            out.append(scrubToken(token, previousWasBearer))
            previousWasBearer =
                token
                    .trimEnd(',', ';', ':', '.', '!', '?', ')', ']', '}')
                    .equals("Bearer", ignoreCase = true)
            index = end
        }
        return out.toString()
    }

    private fun scrubToken(
        token: String,
        previousWasBearer: Boolean,
    ): String {
        val separator = token.indexOfFirst { it == '=' || it == ':' }
        // key=value / key: value assignments: a sensitive key, or a
        // secret-shaped value, redacts the value part.
        val assigned =
            if (separator > 0) {
                val key = token.substring(0, separator)
                val value = token.substring(separator + 1)
                if (value.isNotEmpty() && (isSensitiveField(key) || wholeValueIsSecret(value))) {
                    key + token[separator] + REDACTED
                } else {
                    null
                }
            } else {
                null
            }
        // An email address embedded in a longer token.
        val email = findEmailSpan(token)
        val core = token.trimEnd(',', ';', ':', '.', '!', '?', ')', ']', '}', '"', '\'')
        val trailing = token.substring(core.length)
        return when {
            previousWasBearer && token.isNotEmpty() -> REDACTED
            assigned != null -> assigned
            email != null ->
                token.substring(0, email.first) + REDACTED +
                    token.substring(email.last + 1)
            core.isNotEmpty() && wholeValueIsSecret(core) -> REDACTED + trailing
            else -> token
        }
    }

    private fun findEmailSpan(token: String): IntRange? {
        val at = token.indexOf('@')
        if (at <= 0) {
            return null
        }
        var start = at
        while (start > 0 && isEmailChar(token[start - 1])) {
            start--
        }
        var end = at
        while (end + 1 < token.length && isEmailChar(token[end + 1])) {
            end++
        }
        val candidate = token.substring(start, end + 1)
        return if (isEmail(candidate)) start..end else null
    }

    private fun isEmailChar(char: Char): Boolean = char.isLetterOrDigit() || char in "._%+-"
}

/**
 * Normalize a field name for allowlist matching: lowercase, and fold
 * `.`, `_`, and `-` to `.`, so the same field matches under the OTel
 * dotted form (`user.email`), the tracing form (`user_email`), and
 * the header form (`user-email`).
 */
public fun normalizeField(field: String): String =
    field
        .map { char ->
            when (char) {
                '.', '_', '-' -> '.'
                else -> char.lowercaseChar()
            }
        }.joinToString("")

/** Known secret-key prefixes: a token starting with one of these is a secret whatever follows. */
private val SECRET_PREFIXES: List<String> =
    listOf(
        "github_pat_",
        "sk_live_",
        "sk_test_",
        "xoxb-",
        "xoxp-",
        "xoxa-",
        "xoxr-",
        "xoxs-",
        "ghp_",
        "gho_",
        "ghu_",
        "ghs_",
        "ghr_",
        "AIza",
        "sq0atp-",
        "sq0csp-",
        "sk-",
    )

/** AWS access-key prefixes: `AKIA` (long-term), `ASIA` (temporary), `ABIA`, `ACCA`. */
private val AWS_KEY_PREFIXES: List<String> = listOf("AKIA", "ASIA", "ABIA", "ACCA")

/**
 * Field-name fragments that are sensitive wherever they appear.
 * These words rarely occur in an innocent field name, so a substring
 * match is safe: `http.request.header.authorization`,
 * `db.password`, `x-api-key` all match.
 */
private val SENSITIVE_SUBSTRINGS: List<String> =
    listOf(
        "password",
        "passwd",
        "secret",
        "credential",
        "private_key",
        "privatekey",
        "private-key",
        "authorization",
        "cookie",
        "api_key",
        "api-key",
        "apikey",
        "access_token",
        "refresh_token",
        "id_token",
        "client_secret",
        "sessionid",
        "session_id",
        "access_key",
        "secret_key",
        "encryption_key",
        "signing_key",
        "security_token",
        "card_number",
        "cardnumber",
        "credit_card",
        "aws_secret",
        "api_secret",
        "passcode",
        "set-cookie",
    )

/**
 * Field-name segments that are sensitive only as a whole segment
 * (split on `.`, `_`, `-`, space). Short words need the boundary:
 * `author` must not match `auth`, `tokenizer` must not match `token`.
 */
private val SENSITIVE_SEGMENTS: Set<String> =
    setOf("pwd", "token", "auth", "bearer", "jwt", "ssn", "cvv", "cvc", "otp", "csrf")

/**
 * Whether the field name looks sensitive, case-insensitively.
 * A field named exactly `pin` or `session` also counts: a field
 * literally called that almost always holds a PIN or a session token.
 */
public fun isSensitiveField(field: String): Boolean {
    val lower = field.lowercase()
    if (lower == "pin" || lower == "session") {
        return true
    }
    if (SENSITIVE_SUBSTRINGS.any { needle -> lower.contains(needle) }) {
        return true
    }
    return lower.split('.', '_', '-', ' ').any { segment -> segment in SENSITIVE_SEGMENTS }
}

/** Whether [digits] (digits only) is a card-like number: 13–19 digits that pass the Luhn check. */
public fun luhnValid(digits: String): Boolean {
    if (digits.length !in 13..19 || !digits.all { it.isDigit() }) {
        return false
    }
    var sum = 0
    var double = false
    for (byte in digits.reversed()) {
        var digit = byte - '0'
        if (double) {
            digit *= 2
            if (digit > 9) {
                digit -= 9
            }
        }
        sum += digit
        double = !double
    }
    return sum % 10 == 0
}

/**
 * Whether [value], as a whole, is a secret shape: email, JWT, AWS
 * access key, Bearer token, PEM block, `data:` URI, known secret-key
 * prefix, card-like number, or a long high-entropy token.
 */
public fun wholeValueIsSecret(value: String): Boolean {
    if (value.isEmpty()) {
        return false
    }
    return isEmail(value) ||
        isJwt(value) ||
        isAwsAccessKey(value) ||
        isBearerToken(value) ||
        value.contains("-----BEGIN ") ||
        value.startsWith("data:") ||
        SECRET_PREFIXES.any { prefix -> value.startsWith(prefix) } ||
        isCardLike(value) ||
        isHighEntropySecret(value)
}

/** Whether [value] is an email address (`local@domain.tld`). */
public fun isEmail(value: String): Boolean {
    val at = value.indexOf('@')
    if (at <= 0) {
        return false
    }
    val local = value.substring(0, at)
    val domain = value.substring(at + 1)
    val localOk =
        local.isNotEmpty() &&
            !local.startsWith('.') &&
            !local.endsWith('.') &&
            !local.contains("..") &&
            local.all { it.isLetterOrDigit() || it in "._%+-" }
    val domainOk =
        domain.isNotEmpty() &&
            !domain.contains("..") &&
            domain.all { it.isLetterOrDigit() || it == '-' || it == '.' }
    val tld = domain.substringAfterLast('.', "")
    val tldOk = tld.length >= 2 && tld.all { it.isLetter() }
    return localOk && domainOk && tldOk
}

/**
 * Whether [value] is a JWT: three base64url segments, the first
 * decoding to JSON (`{"` → `eyJ`), at least 32 characters in total.
 * A dotted version string or `a.b.c` never matches.
 */
public fun isJwt(value: String): Boolean {
    if (value.length < 32 || !value.startsWith("eyJ")) {
        return false
    }
    val segments = value.split('.')
    if (segments.size != 3) {
        return false
    }
    return segments.all { segment ->
        segment.length >= 8 &&
            segment.all { it.isLetterOrDigit() || it == '-' || it == '_' }
    }
}

/** Whether [value] is an AWS access key: a known prefix plus 16 uppercase letters/digits. */
public fun isAwsAccessKey(value: String): Boolean =
    value.length == 20 &&
        AWS_KEY_PREFIXES.any { prefix -> value.startsWith(prefix) } &&
        value.substring(4).all { it.isUpperCase() || it.isDigit() }

/** Whether [value] is a `Bearer <token>` authorization value. */
public fun isBearerToken(value: String): Boolean =
    value.length > 7 &&
        value.substring(0, 7).equals("bearer ", ignoreCase = true) &&
        value.substring(7).none { it.isWhitespace() }

/** Whether [value] is a card-like number: only digits, spaces, and dashes, 13–19 digits passing Luhn. */
public fun isCardLike(value: String): Boolean {
    if (!value.all { it.isDigit() || it == ' ' || it == '-' }) {
        return false
    }
    val digits = value.filter { it.isDigit() }
    return luhnValid(digits)
}

/** Whether [value] is a UUID (`8-4-4-4-12` hex). UUIDs are identifiers, not secrets. */
private fun isUuid(value: String): Boolean {
    val parts = value.split('-')
    return parts.size == 5 &&
        listOf(8, 4, 4, 4, 12).zip(parts).all { (len, part) -> part.length == len } &&
        value.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == '-' }
}

/**
 * Whether [value] is all hex digits (a hash or an ID), which passes
 * through: trace/span IDs and hashes are hex by construction.
 */
private fun isHexString(value: String): Boolean = value.length >= 16 && value.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }

/**
 * Whether [value] looks like a generic high-entropy API key: at least
 * 20 characters of base64 alphabet with upper case, lower case, and a
 * digit, and no whitespace. URLs, absolute paths, UUIDs, and pure-hex
 * strings are exempt.
 */
public fun isHighEntropySecret(value: String): Boolean {
    if (isExcludedFromHighEntropy(value)) {
        return false
    }
    var hasUpper = false
    var hasLower = false
    var hasDigit = false
    for (byte in value) {
        when (byte) {
            in 'A'..'Z' -> hasUpper = true
            in 'a'..'z' -> hasLower = true
            in '0'..'9' -> hasDigit = true
            '-', '_', '+', '/', '=' -> Unit
            else -> return false
        }
    }
    return hasUpper && hasLower && hasDigit
}

/**
 * Shapes that look high-entropy but are not secrets: short strings,
 * URLs, absolute paths, anything with whitespace, UUIDs, and pure
 * hex (trace/span IDs and hashes are hex by construction).
 */
private fun isExcludedFromHighEntropy(value: String): Boolean =
    value.length < 20 ||
        value.startsWith('/') ||
        value.contains("://") ||
        value.any { it.isWhitespace() } ||
        isUuid(value) ||
        isHexString(value)
