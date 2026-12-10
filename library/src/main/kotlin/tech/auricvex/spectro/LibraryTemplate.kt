/**
 * Public API of the template library.
 *
 * Pure Kotlin: this is the implementation, not a facade over anything
 * else. There is no native code, no generated code, and no runtime
 * dependency beyond kotlin-stdlib. The example API mirrors
 * rust-library-template's `greet()`: [greet] builds a [Greeting] from
 * a name, and [Greeter] is the stateful version of the same API.
 * Replace this file with your own API, keeping the shape: one public
 * surface, typed errors, and explicit API mode (see AGENTS.md).
 */
package tech.auricvex.spectro

import java.util.concurrent.atomic.AtomicInteger

/** Maximum name length, in characters (Unicode code points). */
private const val MAX_NAME_CHARACTERS = 100

/** A greeting addressed to a single person. */
public data class Greeting(
    /** The name the greeting is addressed to, with surrounding whitespace removed. */
    public val name: String,
    /** The full greeting message, `Hello, {name}!` or `Good day, {name}.`. */
    public val message: String,
)

/** How formal a greeting should be. */
public enum class Formality {
    /** Polite and formal: `Good day, {name}.` */
    Formal,

    /** Friendly and casual: `Hello, {name}!` */
    Casual,
}

/** Errors that can occur when building a greeting. */
public sealed class GreetError(
    message: String,
) : Exception(message) {
    /** The supplied name was empty, or contained only whitespace. */
    public class EmptyName : GreetError("name must not be empty")

    /** The supplied name was longer than 100 characters. */
    public class NameTooLong(
        /** The length of the supplied name, in characters. */
        public val count: Long,
    ) : GreetError("name is too long: $count characters")
}

/**
 * Build a casual greeting for [name].
 *
 * The name is trimmed first; the message is always `Hello, {name}!`.
 *
 * @throws GreetError.EmptyName when [name] is empty, or contains only
 * whitespace, after trimming.
 * @throws GreetError.NameTooLong when [name] is longer than 100
 * characters.
 */
@Throws(GreetError::class)
public fun greet(name: String): Greeting = greetWith(name, Formality.Casual)

/** A stateful greeter that remembers how many greetings it has served. */
public class Greeter public constructor(
    formality: Formality,
) {
    private val formality: Formality = formality
    private val served = AtomicInteger(0)

    /**
     * Build a greeting for [name] with this greeter's formality, and
     * count it as served.
     *
     * @throws GreetError.EmptyName when [name] is empty, or contains
     * only whitespace, after trimming.
     * @throws GreetError.NameTooLong when [name] is longer than 100
     * characters.
     */
    @Throws(GreetError::class)
    public fun greet(name: String): Greeting {
        val greeting = greetWith(name, formality)
        served.incrementAndGet()
        return greeting
    }

    /** How many greetings this greeter has served so far. */
    public val greetingsServed: Int
        get() = served.get()
}

private fun greetWith(
    name: String,
    formality: Formality,
): Greeting {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) {
        throw GreetError.EmptyName()
    }
    val count = trimmed.codePointCount(0, trimmed.length)
    if (count > MAX_NAME_CHARACTERS) {
        throw GreetError.NameTooLong(count = count.toLong())
    }
    val message =
        when (formality) {
            Formality.Formal -> "Good day, $trimmed."
            Formality.Casual -> "Hello, $trimmed!"
        }
    return Greeting(name = trimmed, message = message)
}
