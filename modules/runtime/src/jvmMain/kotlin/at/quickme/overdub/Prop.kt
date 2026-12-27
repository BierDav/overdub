@file:Suppress("UNCHECKED_CAST")

package at.quickme.overdub

import kotlin.jvm.internal.*

/**
 * Two references are equal if they mean the same property and the same bound receiver; the getter
 * closure knows both.
 */
private interface G {
    val g0: Any?
}

private fun eq(a: G, b: Any?) = b is G && b.g0 == a.g0

internal actual fun mkProp(name: String, arity: Int, get: Any?, set: Any?): Any =
    when (arity) {
        0 ->
            if (set == null)
                object :
                    PropertyReference0Impl(
                        CallableReference.NO_RECEIVER,
                        Ref::class.java,
                        name,
                        "get$name()",
                        1,
                    ),
                    G {
                    override val g0 = get

                    override fun equals(other: Any?) = eq(this, other)

                    override fun hashCode() = get.hashCode()

                    override fun get(): Any? = (get as () -> Any?)()
                }
            else
                object :
                    MutablePropertyReference0Impl(
                        CallableReference.NO_RECEIVER,
                        Ref::class.java,
                        name,
                        "get$name()",
                        1,
                    ),
                    G {
                    override val g0 = get

                    override fun equals(other: Any?) = eq(this, other)

                    override fun hashCode() = get.hashCode()

                    override fun get(): Any? = (get as () -> Any?)()

                    override fun set(v: Any?) {
                        (set as (Any?) -> Any?)(v)
                    }
                }
        1 ->
            if (set == null)
                object : PropertyReference1Impl(Ref::class.java, name, "get$name()", 0), G {
                    override val g0 = get

                    override fun equals(other: Any?) = eq(this, other)

                    override fun hashCode() = get.hashCode()

                    override fun get(r: Any?): Any? = (get as (Any?) -> Any?)(r)
                }
            else
                object : MutablePropertyReference1Impl(Ref::class.java, name, "get$name()", 0), G {
                    override val g0 = get

                    override fun equals(other: Any?) = eq(this, other)

                    override fun hashCode() = get.hashCode()

                    override fun get(r: Any?): Any? = (get as (Any?) -> Any?)(r)

                    override fun set(r: Any?, v: Any?) {
                        (set as (Any?, Any?) -> Any?)(r, v)
                    }
                }
        else ->
            object : PropertyReference2Impl(Ref::class.java, name, "get$name()", 0), G {
                override val g0 = get

                override fun equals(other: Any?) = eq(this, other)

                override fun hashCode() = get.hashCode()

                override fun get(r: Any?, s: Any?): Any? = (get as (Any?, Any?) -> Any?)(r, s)
            }
    }
