package at.quickme.overdub

actual fun lateinitError(s: String?): Throwable = UninitializedPropertyAccessException(s)

actual fun stackLow(): Boolean = false

actual fun stackOverflow(): Throwable = StackOverflowError("recursion in interpreted code")

actual fun monitor(on: Any, block: () -> Int): Int = synchronized(on) { block() }

actual fun newLock(): Any = java.util.concurrent.locks.ReentrantLock()

actual fun lockOn(l: Any) {
    (l as java.util.concurrent.locks.ReentrantLock).lock()
}

actual fun lockOff(l: Any) {
    (l as java.util.concurrent.locks.ReentrantLock).unlock()
}

@Suppress("UNCHECKED_CAST")
private class KC(val c: ICls) :
    kotlin.reflect.KClass<Any> by (IO::class as kotlin.reflect.KClass<Any>) {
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

actual fun mkClass(c: ICls): Any = KC(c)

actual fun badEnum(cls: String, n: String): Throwable =
    IllegalArgumentException("No enum constant $cls.$n")

internal actual fun runCompiled(frame: Frame): Boolean = false
