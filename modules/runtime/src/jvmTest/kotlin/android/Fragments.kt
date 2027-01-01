@file:Suppress("PackageDirectoryMismatch", "unused")

package androidx.fragment.app

import android.os.Bundle

/** On Android 9 the manager has already consumed its registry when the callback runs. */
class FragmentActivity(val manager: FragmentManager) {
    fun getSupportFragmentManager() = manager
}

class FragmentManager(private val active: List<Fragment?>) {
    fun getActiveFragments() = active
}

class Fragment(val mSavedFragmentState: Bundle) {
    var mSavedViewRegistryState = mSavedFragmentState.getBundle("viewRegistryState")
    var mSavedViewState: Any? = "old views"
}
