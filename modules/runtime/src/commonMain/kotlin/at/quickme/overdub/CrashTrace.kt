package at.quickme.overdub

import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException

/**
 * Which interpreted functions the last exception came through. Its stack trace only shows the
 * interpreter, so without this nobody could tell where an update crashes.
 */
internal object CrashTrace {
    private class Seen(val exception: Throwable, val functions: List<String>)

    @Volatile private var last: Seen? = null

    /** [exception] leaves the interpreter, which native code entered with [root]. */
    fun leaves(exception: Throwable, root: Frame) {
        // When one coroutine crashes, the ones next to it are cancelled before anybody hears of it.
        if (exception is NLR || exception is CancellationException) return
        val functions = last?.takeIf { it.exception === exception }?.functions.orEmpty()
        if (functions.size >= MAX) return
        val more = generateSequence(root.cur) { if (it === root) null else it.up }
        last = Seen(exception, functions + more.take(MAX - functions.size).map { it.fn.at(it.pc) })
    }

    /**
     * The class of the exception, the interpreted functions with their lines and the places in the
     * code, then the classes and places of its causes. The interpreter itself is left out, because
     * it says nothing about the app. So are messages, because they often contain what somebody has
     * typed.
     */
    fun describe(exception: Throwable): String {
        val seen = last
        return generateSequence(exception) { it.cause }
            .take(MAX_CAUSES)
            .flatMapIndexed { i, cause ->
                val name = cause::class.let { it.qualifiedName ?: it.simpleName ?: "an exception" }
                val functions = if (seen?.exception === cause) seen.functions else emptyList()
                listOf(if (i == 0) name else "Caused by: $name") +
                    functions.map { "    in $it" } +
                    // the cause says more than how the system has called the app
                    placesOf(cause)
                        .filterNot { functions.isNotEmpty() && INTERPRETER.any(it::contains) }
                        .take(PLACES)
                        .map { "    at $it" }
            }
            .joinToString("\n")
            .take(LENGTH)
    }

    private val INTERPRETER = listOf("at.quickme.overdub.Interp", ".overdubCall")
    private const val MAX = 40
    private const val MAX_CAUSES = 5
    private const val PLACES = 24
    private const val LENGTH = 6_000
}

/** Where it was thrown, the innermost function first. Never a part of its message. */
internal expect fun placesOf(exception: Throwable): List<String>
