package at.quickme.overdub.compiler

import java.lang.reflect.Method
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.InvocationInterceptor
import org.junit.jupiter.api.extension.InvocationInterceptor.Invocation
import org.junit.jupiter.api.extension.ReflectiveInvocationContext

/**
 * Tests that cannot work if the version that is out makes the store builds, because no update can
 * repair what is in the installed app. `released-failures.txt` lists them. Another failure fails
 * the test as usual, and so does an entry that works by now or fails in another way.
 */
internal class ReleasedFailures : InvocationInterceptor {
    /** @property text what the message of the failure contains */
    data class Entry(val type: String, val test: String, val text: String)

    override fun interceptTestMethod(
        invocation: Invocation<Void?>,
        method: ReflectiveInvocationContext<Method>,
        context: ExtensionContext,
    ) = check(invocation, context, method.executable.name)

    override fun interceptDynamicTest(invocation: Invocation<Void?>, context: ExtensionContext) =
        check(invocation, context, context.displayName)

    private fun check(invocation: Invocation<Void?>, context: ExtensionContext, test: String) {
        val known = if (isReleased) find(context, test) else null
        if (known == null) {
            invocation.proceed()
            return
        }
        val failure = runCatching { invocation.proceed() }.exceptionOrNull()
        if (failure == null)
            throw AssertionError("This works by now. Remove it from $FILE: ${known.test}")
        if (known.text !in failure.toString()) throw failure
    }

    /** A test that a `@TestFactory` makes has no class itself, only what it is in. */
    private fun find(context: ExtensionContext, test: String): Entry? {
        val type =
            generateSequence(context) { it.parent.orElse(null) }
                .firstNotNullOf { it.testClass.orElse(null) }
        return LIST.find { it.type == type.simpleName && it.test == test }
    }

    companion object {
        private const val FILE = "released-failures.txt"
        private val isReleased = System.getProperty("overdub.otherPlugin") == "released"

        val LIST: List<Entry> by lazy {
            checkNotNull(ReleasedFailures::class.java.getResource("/$FILE"))
                .readText()
                .lines()
                .filter { it.isNotBlank() && !it.startsWith("#") }
                .map {
                    val (type, test, text) = it.split(" > ", ": ", limit = 3)
                    Entry(type, test, text)
                }
        }
    }
}
