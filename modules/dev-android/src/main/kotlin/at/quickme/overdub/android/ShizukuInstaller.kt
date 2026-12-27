package at.quickme.overdub.android

import android.content.Context
import androidx.annotation.RestrictTo
import at.quickme.overdub.apk.ApkRelease
import java.io.File

/** Installed by the optional Shizuku provider in the debug application process. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface ShizukuInstaller {
    enum class Result {
        INSTALLED,
        DEFERRED,
        ASK_PERMISSION,
        UNAVAILABLE,
    }

    /** Runs on an I/O worker. Only a verified APK of this application can reach this point. */
    fun install(context: Context, file: File, release: ApkRelease, ready: () -> Boolean): Result

    /** Called on the main thread in response to a user gesture. */
    suspend fun requestPermission(): Boolean

    companion object {
        @Volatile var instance: ShizukuInstaller? = null
    }
}
