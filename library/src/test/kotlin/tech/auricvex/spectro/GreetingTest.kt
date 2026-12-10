/**
 * JVM unit tests for the library's public API (JUnit 5).
 *
 * These run on the host JVM with no device or emulator — `just test`
 * and the CI Test workflow. Anything that needs Android framework
 * classes belongs in the sample's instrumented test instead.
 */
package tech.auricvex.spectro

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class GreetingTest {
    @Test
    fun buildsACasualGreeting() {
        val greeting = greet("Ade")
        assertEquals("Ade", greeting.name)
        assertEquals("Hello, Ade!", greeting.message)
    }

    @Test
    fun trimsSurroundingWhitespace() {
        val greeting = greet("  Ade  ")
        assertEquals("Ade", greeting.name)
        assertEquals("Hello, Ade!", greeting.message)
    }

    @Test
    fun rejectsAnEmptyName() {
        assertThrows(GreetError.EmptyName::class.java) { greet("") }
    }

    @Test
    fun rejectsAWhitespaceOnlyName() {
        assertThrows(GreetError.EmptyName::class.java) { greet("   ") }
    }

    @Test
    fun rejectsANameOver100Characters() {
        val error = assertThrows(GreetError.NameTooLong::class.java) { greet("a".repeat(101)) }
        assertEquals(101L, error.count)
        assertEquals("name is too long: 101 characters", error.message)
    }

    @Test
    fun emptyNameErrorMessage() {
        assertEquals("name must not be empty", GreetError.EmptyName().message)
    }

    @Test
    fun formalGreeterUsesTheFormalMessage() {
        val greeter = Greeter(Formality.Formal)
        val greeting = greeter.greet("Ade")
        assertEquals("Good day, Ade.", greeting.message)
        assertEquals(1, greeter.greetingsServed)
    }

    @Test
    fun casualGreeterUsesTheCasualMessage() {
        val greeter = Greeter(Formality.Casual)
        val greeting = greeter.greet("Ade")
        assertEquals("Hello, Ade!", greeting.message)
        assertEquals(1, greeter.greetingsServed)
    }

    @Test
    fun greeterCountsEveryGreeting() {
        val greeter = Greeter(Formality.Casual)
        assertEquals(0, greeter.greetingsServed)
        greeter.greet("Ade")
        greeter.greet("Budi")
        assertEquals(2, greeter.greetingsServed)
    }
}
