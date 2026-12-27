@file:Suppress("UNCHECKED_CAST")

package at.quickme.overdub

import kotlin.reflect.*

/**
 * Two references are equal if they mean the same property and the same bound receiver; the getter
 * closure knows both.
 */
private abstract class PB(val g0: Any?) {
    override fun equals(other: Any?) = other is PB && other.g0 == g0

    override fun hashCode() = g0.hashCode()
}

private class P0(override val name: String, val g: Any?) : PB(g), KProperty0<Any?> {
    override val annotations: List<Annotation> get() = emptyList()

    override fun get(): Any? = (g as () -> Any?)()

    override fun invoke() = get()
}

private class M0(override val name: String, val g: Any?, val s: Any?) :
    PB(g), KMutableProperty0<Any?> {
    override val annotations: List<Annotation> get() = emptyList()

    override fun get(): Any? = (g as () -> Any?)()

    override fun invoke() = get()

    override fun set(value: Any?) {
        (s as (Any?) -> Any?)(value)
    }
}

private class P1(override val name: String, val g: Any?) : PB(g), KProperty1<Any?, Any?> {
    override val annotations: List<Annotation> get() = emptyList()

    override fun get(receiver: Any?): Any? = (g as (Any?) -> Any?)(receiver)

    override fun invoke(p1: Any?) = get(p1)
}

private class M1(override val name: String, val g: Any?, val s: Any?) :
    PB(g), KMutableProperty1<Any?, Any?> {
    override val annotations: List<Annotation> get() = emptyList()

    override fun get(receiver: Any?): Any? = (g as (Any?) -> Any?)(receiver)

    override fun invoke(p1: Any?) = get(p1)

    override fun set(receiver: Any?, value: Any?) {
        (s as (Any?, Any?) -> Any?)(receiver, value)
    }
}

private class P2(override val name: String, val g: Any?) : PB(g), KProperty2<Any?, Any?, Any?> {
    override val annotations: List<Annotation> get() = emptyList()

    override fun get(receiver1: Any?, receiver2: Any?): Any? =
        (g as (Any?, Any?) -> Any?)(receiver1, receiver2)

    override fun invoke(p1: Any?, p2: Any?) = get(p1, p2)
}

internal actual fun mkProp(name: String, arity: Int, get: Any?, set: Any?): Any =
    when (arity) {
        0 -> if (set == null) P0(name, get) else M0(name, get, set)
        1 -> if (set == null) P1(name, get) else M1(name, get, set)
        else -> P2(name, get)
    }
