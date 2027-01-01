@file:Suppress("PackageDirectoryMismatch", "unused")

package android.app

import android.os.Bundle

/** As much of Android as the runtime needs to know. */
class Application {
    val callbacks = ArrayList<ActivityLifecycleCallbacks>()

    fun registerActivityLifecycleCallbacks(more: ActivityLifecycleCallbacks) {
        callbacks += more
    }

    interface ActivityLifecycleCallbacks {
        fun onActivityPreCreated(activity: Any, state: Bundle?) = Unit

        fun onActivityCreated(activity: Any, state: Bundle?)

        fun onActivityPostSaveInstanceState(activity: Any, state: Bundle) = Unit

        fun onActivitySaveInstanceState(activity: Any, state: Bundle)
    }
}

object ActivityThread {
    var application: Application? = null

    @JvmStatic fun currentApplication(): Application? = application
}
