package at.quickme.overdub

import System.Threading.Monitor
import System.Runtime.CompilerServices.RuntimeHelpers

internal actual fun mkRef(c: Any, arity: Int, name: String): Any = c
internal actual fun lateinitError(s: String?): Throwable = IllegalStateException("lateinit property $s has not been initialized")
class StackOverflowError(message: String) : Error(message)
internal actual fun stackLow(): Boolean = !RuntimeHelpers.TryEnsureSufficientExecutionStack()
internal actual fun stackOverflow(): Throwable = StackOverflowError("recursion in interpreted code")
internal actual fun monitor(on: Any, block: () -> Int): Int {
    Monitor.Enter(on)
    try { return block() } finally { Monitor.Exit(on) }
}
class Lock
internal actual fun newLock(): Any = Lock()
internal actual fun lockOn(l: Any) { Monitor.Enter(l) }
internal actual fun lockOff(l: Any) { Monitor.Exit(l) }
private class InitializerError(message: String, cause: Throwable) : Error(message, cause)
internal actual fun failedNow(cause: Throwable): Throwable = cause as? Error ?: InitializerError("There was an error during class initialization", cause)
internal actual fun failedBefore(name: String, cause: Throwable): Throwable = InitializerError("Could not initialize class $name", cause)
private class KC(val c: ICls) : kotlin.reflect.KClass<Any> {
    override val members: Collection<kotlin.reflect.KCallable<*>> get() = emptyList()
    override val annotations: List<Annotation> get() = emptyList()
    override val simpleName: String? get() = if (c.anon) null else c.qn.substringAfterLast('.')
    override val qualifiedName: String? get() = if (c.anon || c.name.startsWith("local:")) null else c.qn
    override fun isInstance(value: Any?): Boolean = value is IObj && value.overdubH().let { it.c.m === c.m && it.c.supers[c.id] }
    override fun equals(other: Any?) = other is KC && other.c === c
    override fun hashCode() = c.qn.hashCode()
    override fun toString() = "class " + c.qn
}
internal actual fun mkClass(c: ICls): Any = KC(c)
internal actual fun badEnum(cls: String, n: String): Throwable = IllegalArgumentException("No enum constant $cls.$n")
