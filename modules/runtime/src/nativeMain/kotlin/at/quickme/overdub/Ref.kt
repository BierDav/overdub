package at.quickme.overdub
/**
 * Native code does not check function types at run time, so the closure itself is enough. Reading
 * `::f.name` on it is not supported.
 */
internal actual fun mkRef(c: Any, arity: Int, name: String): Any = c

private class LI {
    lateinit var x: Any
}

/**
 * The exception class is internal on Kotlin/Native, so the language construct makes it; the message
 * then names another property than the real one.
 */
internal actual fun lateinitError(s: String?): Throwable =
    try {
        LI().x
        IllegalStateException(s)
    } catch (t: Throwable) {
        t
    }

/** Kotlin/Native has no such class and ends the process when the stack is full. */
@OverdubInternalApi class StackOverflowError(message: String) : Error(message)

@kotlinx.cinterop.ExperimentalForeignApi
internal actual fun stackLow(): Boolean = at.quickme.overdub.stack.overdub_low() != 0

internal actual fun stackOverflow(): Throwable = StackOverflowError("recursion in interpreted code")

internal actual fun monitor(on: Any, block: () -> Int): Int = block()

internal actual fun newLock(): Any = platform.Foundation.NSRecursiveLock()

internal actual fun lockOn(l: Any) {
    (l as platform.Foundation.NSRecursiveLock).lock()
}

internal actual fun lockOff(l: Any) {
    (l as platform.Foundation.NSRecursiveLock).unlock()
}

/**
 * Kotlin/Native has such errors, but each version has others, and all of them are internal. Code
 * can only see that it is an [Error], and why.
 */
private class InitializerError(message: String, cause: Throwable?) : Error(message, cause)

internal actual fun failedNow(cause: Throwable): Throwable =
    cause as? Error
        ?: InitializerError("There was an error during file or class initialization", cause)

internal actual fun failedBefore(name: String, cause: Throwable): Throwable =
    InitializerError("Could not initialize class $name", null)

private class KC(val c: ICls) : kotlin.reflect.KClass<Any> {
    override val simpleName: String?
        get() = if (c.anon) null else c.qn.substringAfterLast('.')

    override val qualifiedName: String?
        get() = if (c.anon || c.name.startsWith("local:")) null else c.qn

    override fun isInstance(value: Any?): Boolean =
        value is IObj && value.overdubH().let { it.c.m === c.m && it.c.supers[c.id] }

    override fun equals(other: Any?) = other is KC && other.c === c

    override fun hashCode() = c.qn.hashCode()

    override fun toString() = "class " + c.qn
}

internal actual fun mkClass(c: ICls): Any = KC(c)

internal actual fun badEnum(cls: String, n: String): Throwable =
    IllegalArgumentException("Invalid enum value name: $n")

internal actual fun runCompiled(frame: Frame): Boolean = false
