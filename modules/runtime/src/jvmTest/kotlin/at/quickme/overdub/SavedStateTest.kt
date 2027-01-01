package at.quickme.overdub

import android.app.ActivityThread
import android.app.Application
import android.os.Bundle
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

    private companion object {
        const val MARK = "at.quickme.overdub.version"
    }
}
