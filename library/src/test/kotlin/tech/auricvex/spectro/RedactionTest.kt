package tech.auricvex.spectro

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Ports of the spectro (Rust) `redaction::builtin` and
 * `redaction::patterns` tests: the same values, the same verdicts.
 */
class RedactionTest {
    private val redactor = BuiltInRedactor(RedactionMode.STANDARD)

    @Test
    fun `allowlisted fields pass through in every mode`() {
        val strict = BuiltInRedactor(RedactionMode.STRICT, setOf("user.email"))
        assertEquals("ade@example.com", strict.redact("user.email", "ade@example.com"))
        assertEquals("ade@example.com", strict.redact("user_email", "ade@example.com"))
        assertEquals("ade@example.com", strict.redact("user-email", "ade@example.com"))
    }

    @Test
    fun `sensitive field names are redacted`() {
        assertEquals(REDACTED, redactor.redact("password", "hunter2"))
        assertEquals(REDACTED, redactor.redact("db.password", "hunter2"))
        assertEquals(REDACTED, redactor.redact("Authorization", "Bearer abc"))
        assertEquals(REDACTED, redactor.redact("http.request.header.authorization", "Bearer abc"))
        assertEquals(REDACTED, redactor.redact("Cookie", "session=abc"))
        assertEquals(REDACTED, redactor.redact("x-api-key", "secret"))
        assertEquals(REDACTED, redactor.redact("api_key", "secret"))
        assertEquals(REDACTED, redactor.redact("token", "secret"))
        assertEquals(REDACTED, redactor.redact("auth", "secret"))
        assertEquals(REDACTED, redactor.redact("pin", "1234"))
        assertEquals(REDACTED, redactor.redact("session", "abc"))
        assertEquals(REDACTED, redactor.redact("private_key", "---"))
        assertEquals(REDACTED, redactor.redact("client_secret", "abc"))
    }

    @Test
    fun `short words need a segment boundary`() {
        // `author` must not match `auth`, `tokenizer` must not match `token`.
        assertEquals("Tolkien", redactor.redact("author", "Tolkien"))
        assertEquals("wordpiece", redactor.redact("tokenizer", "wordpiece"))
        // Compound names do not count on the bare word alone.
        assertEquals("123", redactor.redact("pin_code", "123"))
        assertEquals("5", redactor.redact("session_duration_ms", "5"))
    }

    @Test
    fun `secret-shaped values are redacted whatever the field`() {
        assertEquals(REDACTED, redactor.redact("note", "ade@example.com"))
        assertEquals(REDACTED, redactor.redact("note", "Bearer abcdefgh"))
        assertEquals(REDACTED, redactor.redact("note", "AKIAIOSFODNN7EXAMPLE"))
        assertEquals(REDACTED, redactor.redact("note", "4242424242424242"))
        assertEquals(REDACTED, redactor.redact("note", "4242 4242 4242 4242"))
        assertEquals(REDACTED, redactor.redact("note", "sk_live_51H7example"))
        assertEquals(REDACTED, redactor.redact("note", "ghp_abcdefghij1234567890"))
        assertEquals(REDACTED, redactor.redact("note", "xoxb-1234567890-abcdefghij"))
        assertEquals(REDACTED, redactor.redact("note", "AIzaSyA-1234567890abcdefghij123"))
        assertEquals(REDACTED, redactor.redact("note", "-----BEGIN PRIVATE KEY-----\nabc"))
        assertEquals(REDACTED, redactor.redact("note", "data:text/plain;base64,SGVsbG8="))
    }

    @Test
    fun `a jwt is redacted, a dotted version is not`() {
        val jwt = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U"
        assertEquals(REDACTED, redactor.redact("token", jwt))
        assertEquals("1.2.3", redactor.redact("version", "1.2.3"))
        assertEquals("a.b.c", redactor.redact("note", "a.b.c"))
    }

    @Test
    fun `innocent values pass through`() {
        assertEquals("hello", redactor.redact("note", "hello"))
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", redactor.redact("trace_id", "4bf92f3577b34da6a3ce929d0e0e4736"))
        assertEquals("550e8400-e29b-41d4-a716-446655440000", redactor.redact("request_id", "550e8400-e29b-41d4-a716-446655440000"))
        assertEquals("https://example.com/users/123", redactor.redact("url", "https://example.com/users/123"))
        assertEquals("4242424242424241", redactor.redact("note", "4242424242424241"))
        assertEquals("1234567890123", redactor.redact("note", "1234567890123"))
    }

    @Test
    fun `luhn accepts valid cards and rejects ordinary numbers`() {
        assertTrue(luhnValid("4242424242424242"))
        assertTrue(luhnValid("378282246310005"))
        assertTrue(!luhnValid("4242424242424241"))
        assertTrue(!luhnValid("1234567890123"))
        assertTrue(!luhnValid("123"))
    }

    @Test
    fun `strict mode redacts every non-allowlisted string`() {
        val strict = BuiltInRedactor(RedactionMode.STRICT)
        assertEquals(REDACTED, strict.redact("note", "hello"))
        assertEquals(REDACTED, strict.redact("user.name", "Ade"))
        // Even an innocent-looking string is redacted in strict mode.
        assertEquals(REDACTED, strict.redact("count", "42"))
    }

    @Test
    fun `strict mode still passes numbers`() {
        val strict = BuiltInRedactor(RedactionMode.STRICT)
        assertEquals(42L, strict.redactLong("count", 42L))
        assertEquals(null, strict.redactLong("count", 4242424242424242L))
    }

    @Test
    fun `off mode passes everything`() {
        val off = BuiltInRedactor(RedactionMode.OFF)
        assertEquals("hunter2", off.redact("password", "hunter2"))
        assertEquals("ade@example.com", off.redact("note", "ade@example.com"))
    }

    @Test
    fun `card-like long values are dropped`() {
        assertEquals(null, redactor.redactLong("card_number", 4242424242424242L))
        assertEquals(null, redactor.redactLong("password", 123456L))
        assertEquals(42L, redactor.redactLong("count", 42L))
    }

    @Test
    fun `free text is scrubbed, not blanked`() {
        assertEquals("reach $REDACTED for help", redactor.scrubText("reach ade@example.com for help"))
        assertEquals("token Bearer $REDACTED", redactor.scrubText("token Bearer abcdefgh"))
        assertEquals("key is $REDACTED!", redactor.scrubText("key is sk_live_51H7example!"))
        assertEquals("nothing secret here", redactor.scrubText("nothing secret here"))
        assertEquals("api_key=$REDACTED", redactor.scrubText("api_key=supersecret"))
    }

    @Test
    fun `a pem block is scrubbed whole`() {
        val text = "key:\n-----BEGIN PRIVATE KEY-----\nMIIEvgIBADANBg==\n-----END PRIVATE KEY-----\ndone"
        assertEquals("key:\n$REDACTED\ndone", redactor.scrubText(text))
    }

    @Test
    fun `redaction mode parses case-insensitively`() {
        assertEquals(RedactionMode.STRICT, RedactionMode.parse("Strict"))
        assertEquals(RedactionMode.OFF, RedactionMode.parse("off"))
    }

    @Test
    fun `an unknown redaction mode fails naming the value`() {
        try {
            RedactionMode.parse("paranoid")
            error("expected InvalidConfig")
        } catch (e: SpectroError.InvalidConfig) {
            assertTrue(e.detail.contains("paranoid"))
        }
    }

    @Test
    fun `field normalization folds separators`() {
        assertEquals("user.email", normalizeField("user_email"))
        assertEquals("user.email", normalizeField("User-Email"))
        assertNotEquals("user.email", normalizeField("useremail"))
    }
}
