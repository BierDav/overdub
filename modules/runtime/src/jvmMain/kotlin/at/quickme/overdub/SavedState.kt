package at.quickme.overdub

import java.io.InvalidObjectException
import java.io.NotSerializableException
import java.io.Serializable
import java.lang.reflect.Method
import java.lang.reflect.Proxy

internal actual fun newEntry(c: ICls, m: Module): IO = Entry(c, m)

/** R8 has to keep the functions with special names here, see `overdub.pro`. */
private class Entry(c: ICls, m: Module) : IOC(c, m), Serializable {
    private fun writeReplace(): Any = overdubSaved(this)

    private companion object {
        const val serialVersionUID = 1L
    }
}

/** What is saved for the object [h], called from a generated bridge class. */
@OverdubCompilerApi
fun overdubSaved(h: IO): Any {
    val enum = generateSequence(h.c) { h.m.classes.getOrNull(it.superId) }.last()
    // Another class of the update can have the same interfaces as an enum.
    if (enum.flags and ENUM == 0) throw NotSerializableException(h.c.qn)
    val number = h.q[1].toInt()
    // The array with all entries. Another one could start with the same ones, but not be longer.
    val place =
        h.m.statics.indices
            .filter { i -> entriesIn(h.m.statics[i].v, enum)?.getOrNull(number)?.overdubH() === h }
            .maxByOrNull { (h.m.statics[it].v as Array<*>).size }
            ?: throw NotSerializableException(h.c.qn)
    return SavedEntry(enum.qn, h.f[0] as String, place, number)
}

private fun entriesIn(value: Any?, enum: ICls): List<IObj>? =
    (value as? Array<*>)
        ?.map { it as? IObj ?: return null }
        ?.takeIf { all ->
            all.all { o -> o.overdubH().let { it.m === enum.m && it.c.supers[enum.id] } }
        }

/**
 * @param place the number of the value in the update that has all entries. Only the same update can
 *   read it again, see [dropStateOfOtherVersions].
 */
private class SavedEntry(
    private val type: String,
    private val name: String,
    private val place: Int,
    private val number: Int,
) : Serializable {
    private fun readResolve(): Any {
        val all = Overdub.active?.statics?.getOrNull(place)?.get() as? Array<*>
        val entry = all?.getOrNull(number) as? IObj
        val isSame = entry?.overdubH()?.let { it.f.getOrNull(0) == name && it.isOf(type) }
        // what Java says of an entry that is gone
        if (isSame != true)
            throw InvalidObjectException("enum constant $name does not exist in class $type")
        return entry
    }

    private fun IO.isOf(type: String) =
        generateSequence(c) { m.classes.getOrNull(it.superId) }.any { it.qn == type }

    private companion object {
        const val serialVersionUID = 1L
    }
}

private const val ENUM = 2

internal actual fun dropStateOfOtherVersions(version: String) {
    try {
        SavedState(version).watch()
    } catch (_: ReflectiveOperationException) {
        // not on Android
    }
}

/** All through reflection, because the runtime for Android is the one for the JVM. */
private class SavedState(private val version: String) {
    private val bundle = Class.forName("android.os.Bundle")
    private val put = bundle.getMethod("putString", String::class.java, String::class.java)
    private val text = bundle.getMethod("getString", String::class.java, String::class.java)
    private val inside = bundle.getMethod("getBundle", String::class.java)
    private val keys = bundle.getMethod("keySet")
    private val remove = bundle.getMethod("remove", String::class.java)

    fun watch() {
        val app =
            Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null)
                ?: return
        val callbacks = Class.forName("android.app.Application\$ActivityLifecycleCallbacks")
        val ours =
            Proxy.newProxyInstance(callbacks.classLoader, arrayOf(callbacks)) { proxy, method, a ->
                answer(proxy, method, a.orEmpty())
            }
        Class.forName("android.app.Application")
            .getMethod("registerActivityLifecycleCallbacks", callbacks)
            .invoke(app, ours)
    }

    private fun answer(proxy: Any, method: Method, arguments: Array<out Any?>): Any? {
        when (method.name) {
            "equals" -> return proxy === arguments[0]
            "hashCode" -> return System.identityHashCode(proxy)
            "toString" -> return "Overdub"
            "onActivitySaveInstanceState" -> if (version != "") put(arguments[1]!!, KEY, version)
            // The second one is for Android 9 and older, which do not have the first one, and for
            // an activity that starts the updates itself. By then the libraries have the state, but
            // they only look into it later, and it is the same object.
            "onActivityPreCreated",
            "onActivityCreated" -> arguments[1]?.let(::check)
        }
        return null
    }

    private fun check(state: Any) {
        if (text(state, KEY, "") == version) return
        for (key in keysOf(state)) when {
            key == REGISTRY ->
                try {
                    val registry = inside(state, key)
                    if (registry != null) for (k in keysOf(registry)) drop(registry, k)
                } catch (_: ReflectiveOperationException) {
                    // Android 12 and older read all values for the first one.
                    remove(state, key)
                }
            else -> drop(state, key)
        }
        put(state, KEY, version)
    }

    /**
     * Android and its fragments keep theirs, which are about views. An activity that gets a state
     * does not add its first fragment again.
     */
    private fun drop(state: Any, key: String) {
        if (!key.startsWith("android:")) remove(state, key)
    }

    private fun keysOf(state: Any) = (keys(state) as Set<*>).map { it as String }

    private companion object {
        const val KEY = "at.quickme.overdub.version"

        /** Where Compose and view models have theirs. */
        const val REGISTRY = "androidx.lifecycle.BundlableSavedStateRegistry.key"
    }
}
