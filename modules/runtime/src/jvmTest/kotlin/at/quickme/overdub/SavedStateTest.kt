package at.quickme.overdub

import android.app.ActivityThread
import android.app.Application
import android.os.Bundle
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Android gives a process what the one before has saved, whatever version that was. */
class SavedStateTest {
    private val compose = "SaveableStateRegistry:16908290"
    private val registry =
        Bundle().apply {
            putString(compose, "text of a form")
            putString("android:support:fragments", "fragments")
        }
    private val state =
        Bundle().apply {
            putBundle("androidx.lifecycle.BundlableSavedStateRegistry.key", registry)
            putString("android:viewHierarchyState", "views")
            putString("mode", "TWO")
        }

    @AfterTest
    fun clean() {
        ActivityThread.application = null
    }

    private fun process(version: String): Application.ActivityLifecycleCallbacks {
        val app = Application()
        ActivityThread.application = app
        dropStateOfOtherVersions(version)
        return app.callbacks.single()
    }

    /** What is left of the state that a process with [before] has saved in one with [now]. */
    private fun left(before: String, now: String, isOld: Boolean = false): List<String> {
        process(before).onActivitySaveInstanceState(this, state)
        val next = process(now)
        if (!isOld) next.onActivityPreCreated(this, state)
        next.onActivityCreated(this, state)
        return listOf(compose, "android:support:fragments").filter {
            registry.getString(it, null) != null
        } +
            listOf("android:viewHierarchyState", "mode").filter {
                state.getString(it, null) != null
            }
    }

    private val all =
        listOf(compose, "android:support:fragments", "android:viewHierarchyState", "mode")
    private val ofAndroid = listOf("android:support:fragments", "android:viewHierarchyState")

    @Test
    fun `the same version keeps everything`() {
        assertEquals(all, left("", ""))
        assertEquals(all, left("7", "7"))
        val shipped = Bundle()
        process("").onActivitySaveInstanceState(this, shipped)
        assertEquals(emptySet(), shipped.keySet(), "nothing changes for an app without updates")
    }

    @Test fun `an update after the shipped app`() = assertEquals(ofAndroid, left("", "7"))

    @Test fun `an update after another one`() = assertEquals(ofAndroid, left("7", "8"))

    @Test fun `the shipped app after an update`() = assertEquals(ofAndroid, left("7", ""))

    /** The libraries have the state by then, but it is the same object. */
    @Test fun `Android 9`() = assertEquals(ofAndroid, left("7", "8", isOld = true))

    @Test
    fun `a state that cannot be read`() {
        registry.isBroken = true
        process("7").onActivitySaveInstanceState(this, state)
        process("").onActivityPreCreated(this, state)
        assertEquals(setOf("android:viewHierarchyState", MARK), state.keySet())
    }

    @Test
    fun `a new activity has no state`() {
        val next = process("7")
        next.onActivityPreCreated(this, null)
        next.onActivityCreated(this, null)
    }

    @Test
    fun `an older Android reads the whole activity state at the first access`() {
        state.firstReadFails = true
        assertEquals(ofAndroid, left("7", ""))
    }

    @Test
    fun `a partially read registry is cleaned in place`() {
        registry.firstReadFails = true
        assertEquals(ofAndroid, left("7", "8", isOld = true))
    }

    @Test
    fun `a fragment keeps its place but drops incompatible view state`() {
        val fragments = Bundle()
        val fragment = Bundle()
        registry.putBundle("android:support:fragments", fragments)
        fragments.putBundle("fragment_abc", fragment)
        fragment.putString("state", "metadata")
        fragment.putBundle("viewRegistryState", Bundle())
        fragment.putBundle("registryState", Bundle())
        fragment.putBundle("savedInstanceState", Bundle())
        val arguments =
            Bundle().apply {
                putString("id", "sample")
                putBundle("opaque", Bundle())
            }
        fragment.putBundle("arguments", arguments)
        fragments.putString("result_request", "pending")
        left("7", "7")
        assertEquals(5, fragment.keySet().size)
        left("7", "")
        assertEquals(setOf("fragment_abc"), fragments.keySet())
        assertEquals(setOf("state", "arguments"), fragment.keySet())
        assertEquals(setOf("id"), arguments.keySet())
    }

    @Test
    fun `an activity that does not call super still saves its marker`() {
        process("7").onActivityPostSaveInstanceState(this, state)
        process("7").onActivityPreCreated(this, state)
        assertEquals("TWO", state.getString("mode", null))
    }

    @Test
    fun `a failed read can lose the marker too`() {
        state.firstReadFails = true
        assertEquals(ofAndroid, left("", ""))
    }

    @Test
    fun `a navigation host restarts its graph without the old destinations`() {
        val registryKey = "androidx.lifecycle.BundlableSavedStateRegistry.key"
        val graphKey = "android-support-nav:fragment:graphId"
        val controllerKey = "android-support-nav:fragment:navControllerState"
        val graph = Bundle()
        val fragments = Bundle()
        registry.putBundle("android:support:fragments", fragments)
        fun host(key: String, xml: Boolean): Bundle {
            val host = Bundle()
            fragments.putBundle(key, host)
            host.putBundle("childFragmentManager", Bundle())
            val saved = Bundle()
            host.putBundle("registryState", saved)
            val providers = Bundle()
            saved.putBundle(registryKey, providers)
            if (xml) providers.putBundle(graphKey, graph)
            providers.putBundle(controllerKey, Bundle())
            providers.putString("form", "old")
            return host
        }
        val xml = host("fragment_a", true)
        val code = host("fragment_b", false)
        left("7", "7")
        assertEquals(setOf("registryState", "childFragmentManager"), xml.keySet())
        left("7", "8")
        assertEquals(setOf("registryState"), xml.keySet())
        val providers = xml.getBundle("registryState")!!.getBundle(registryKey)!!
        assertEquals(setOf(graphKey), providers.keySet())
        assertEquals(graph, providers.getBundle(graphKey))
        assertEquals(emptySet(), code.keySet())
    }

    @Test
    fun `Android 9 fragments have already taken their state from the activity`() {
        val saved =
            Bundle().apply {
                putBundle("savedInstanceState", Bundle().apply { putString("form", "stale") })
                putBundle("viewRegistryState", Bundle())
                putBundle("registryState", Bundle())
                putString("state", "metadata")
            }
        val panel = Fragment(saved)
        val activity = FragmentActivity(FragmentManager(listOf(null, panel)))
        process("7").onActivitySaveInstanceState(activity, state)
        process("7").onActivityCreated(activity, state)
        assertEquals(saved.getBundle("viewRegistryState"), panel.mSavedViewRegistryState)
        assertEquals("old views", panel.mSavedViewState)
        process("").onActivityCreated(activity, state)
        assertEquals(null, panel.mSavedViewRegistryState)
        assertEquals(null, panel.mSavedViewState)
        assertEquals(setOf("state", "savedInstanceState"), saved.keySet())
        assertEquals(emptySet(), saved.getBundle("savedInstanceState")!!.keySet())
    }

    private companion object {
        const val MARK = "at.quickme.overdub.version"
    }
}
