package at.quickme.overdub

import java.io.InvalidObjectException
import java.io.NotSerializableException
import java.io.Serializable
import java.lang.reflect.InvocationTargetException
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
    return SavedEntry(enum.qn, h.f[0] as String)
}

private class SavedEntry(private val type: String, private val name: String) : Serializable {
    private fun readResolve(): Any {
        val entries = Overdub.active?.entriesOf(type)
        if (entries != null) {
            entries
                .firstOrNull { (it as? IObj)?.overdubH()?.f?.get(0) == name }
                ?.let {
                    return it
                }
        } else {
            // An Intent or file may outlive the update. Only a real enum with this name can
            // supply an entry when there is no replacement in the running version.
            val native =
                try {
                    Class.forName(type, false, javaClass.classLoader)
                } catch (_: ClassNotFoundException) {
                    null
                }
            native
                ?.enumConstants
                ?.firstOrNull { (it as Enum<*>).name == name }
                ?.let {
                    return it
                }
        }
        throw InvalidObjectException("enum constant $name does not exist in class $type")
    }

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
            "onActivitySaveInstanceState",
            "onActivityPostSaveInstanceState" ->
                if (version != "") put(arguments[1]!!, KEY, version)
            "onActivityPreCreated" -> arguments[1]?.let { check(it, null) }
            // Android 9 and older have only this callback. It also covers a late start.
            "onActivityCreated" -> arguments[1]?.let { check(it, arguments[0]) }
        }
        return null
    }

    private fun check(state: Any, created: Any?) {
        try {
            val previous =
                try {
                    text(state, KEY, "")
                } catch (_: InvocationTargetException) {
                    // A failed read can discard the marker along with the unreadable entry.
                    null
                }
            if (previous == version) return
            clean(state)
            if (created != null) cleanRestoredFragments(created)
            put(state, KEY, version)
        } catch (_: ReflectiveOperationException) {
            // A permanently unreadable Bundle must not make the lifecycle callback throw.
        }
    }

    // FragmentActivity consumes the manager bundle before onActivityCreated. At this
    // point the manager has copied view state into its active fragments (including those
    // on the back stack), but has not dispatched onCreate to them yet. See overdub.pro.
    private fun cleanRestoredFragments(activity: Any) {
        try {
            val host = Class.forName("androidx.fragment.app.FragmentActivity")
            if (!host.isInstance(activity)) return
            val manager = host.getMethod("getSupportFragmentManager").invoke(activity)
            val active =
                Class.forName("androidx.fragment.app.FragmentManager")
                    .getDeclaredMethod("getActiveFragments")
                    .apply { isAccessible = true }
            val type = Class.forName("androidx.fragment.app.Fragment")
            fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }
            val saved = field("mSavedFragmentState")
            val views = field("mSavedViewState")
            val registry = field("mSavedViewRegistryState")
            for (panel in active(manager) as? List<*> ?: return) {
                if (panel == null) continue
                val state = saved.get(panel) ?: continue
                fragment(state)
                // FragmentStateManager has already provided a non-null bundle to distinguish
                // restoration from the first creation. Without it a parent can add children twice.
                bundle
                    .getMethod("putBundle", String::class.java, bundle)
                    .invoke(state, "savedInstanceState", bundle.getConstructor().newInstance())
                views.set(panel, null)
                registry.set(panel, null)
            }
        } catch (_: ReflectiveOperationException) {
            // No AndroidX fragments, or a version with a different state layout.
        }
    }

    // Through Android 12 the first access unpacks every value. If one fails, BaseBundle
    // discards the parcel but keeps the values it already read. Retry on that partial map.
    private inline fun <T> read(block: () -> T): T =
        try {
            block()
        } catch (_: InvocationTargetException) {
            block()
        }

    private fun clean(state: Any) {
        for (key in keysOf(state)) when {
            key == REGISTRY -> nested(state, key, ::clean)
            key == FRAGMENTS -> nested(state, key, ::fragments)
            !key.startsWith("android:") -> remove(state, key)
        }
    }

    // FragmentManager needs its back stack and each FragmentState to recreate the screens.
    // The app's values, including those of a ComposeView, live in separate bundles.
    private fun fragments(manager: Any) {
        for (key in keysOf(manager)) when {
            key.startsWith("result_") -> remove(manager, key)
            key.startsWith("fragment_") -> nested(manager, key, ::fragment)
        }
    }

    private fun fragment(state: Any) {
        val parts = keysOf(state)
        if ("registryState" in parts) cleanRegistry(state)
        for (part in parts) when (part) {
            "childFragmentManager" -> nested(state, part, ::fragments)
            "savedInstanceState",
            "viewRegistryState",
            "viewState" -> remove(state, part)
            "arguments" -> nested(state, part, ::arguments)
        }
    }

    // NavHostFragment will not inflate its XML graph again on restore. Keep the graph id
    // and restart at its first destination. The old children belong to the old controller.
    private fun cleanRegistry(fragment: Any) {
        var keepGraph = false
        nested(fragment, "registryState") { state ->
            nested(state, REGISTRY) { providers ->
                val names = keysOf(providers)
                keepGraph = GRAPH in names
                if (keepGraph || CONTROLLER in names) remove(fragment, "childFragmentManager")
                if (keepGraph) {
                    for (name in names) if (name != GRAPH) remove(providers, name)
                    for (key in keysOf(state)) if (key != REGISTRY) remove(state, key)
                }
            }
        }
        if (!keepGraph) remove(fragment, "registryState")
    }

    // A fragment can require an id to open. Keep primitive arguments and strings, but
    // not objects or containers that can refer to an entry of the previous update.
    private fun arguments(args: Any) {
        val get = bundle.getMethod("get", String::class.java)
        for (key in keysOf(args)) {
            val value =
                try {
                    get(args, key)
                } catch (_: InvocationTargetException) {
                    remove(args, key)
                    continue
                }
            when (value) {
                null,
                is String,
                is Boolean,
                is Byte,
                is Char,
                is Short,
                is Int,
                is Long,
                is Float,
                is Double -> Unit
                else -> remove(args, key)
            }
        }
    }

    private fun nested(parent: Any, key: String, visit: (Any) -> Unit) {
        try {
            inside(parent, key)?.let(visit)
        } catch (_: ReflectiveOperationException) {
            remove(parent, key)
        }
    }

    private fun keysOf(state: Any) = read { (keys(state) as Set<*>).filterIsInstance<String>() }

    private companion object {
        const val GRAPH = "android-support-nav:fragment:graphId"
        const val CONTROLLER = "android-support-nav:fragment:navControllerState"
        const val FRAGMENTS = "android:support:fragments"
        const val KEY = "at.quickme.overdub.version"

        /** Where Compose and view models have theirs. */
        const val REGISTRY = "androidx.lifecycle.BundlableSavedStateRegistry.key"
    }
}
