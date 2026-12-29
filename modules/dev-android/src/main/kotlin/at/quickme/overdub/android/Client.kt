package at.quickme.overdub.android

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import at.quickme.overdub.apk.ApkRelease
import at.quickme.overdub.apk.MAIN_TRACK
import at.quickme.overdub.apk.apkFeed
import java.io.File
import java.security.MessageDigest

private const val PREFIX = "at.quickme.overdub.apk."

@Suppress("DEPRECATION")
internal val PackageInfo.version: Long
    get() = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

@Suppress("DEPRECATION")
internal val signingFlags: Int
    get() =
        if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES

@Suppress("DEPRECATION")
internal val PackageInfo.certificate: String
    get() {
        val signers =
            if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures
        val signer = requireNotNull(signers?.singleOrNull()) { "Expected a single APK signer" }
        return MessageDigest.getInstance("SHA-256").digest(signer.toByteArray()).toHexString()
    }

private val ApplicationInfo.isDebuggable
    get() = flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

/** Read the trust anchors from the installed manifest, never from a preview. */
internal class Client(private val pm: PackageManager, val id: String) {
    val installed = pm.getPackageInfo(id, signingFlags or PackageManager.GET_META_DATA)
    private val app = requireNotNull(installed.applicationInfo)

    private fun setting(name: String) =
        app.metaData?.getString(PREFIX + name).orEmpty().removePrefix("value:")

    val key = setting("key")
    val channel = setting("channel")
    val server = setting("server").trimEnd('/')
    val mode = setting("mode")
    /** The server signs the tracks of branches with it. It is never enough for Main. */
    val trackKey = setting("trackKey")
    val migrations = setting("migrations").split(',').filter { it.isNotEmpty() }.toSet()

    /** A release build that can go to other tracks and back, because all share a versionCode. */
    val isSwitchable = !app.isDebuggable && trackKey.isNotBlank()

    init {
        require(key.isNotBlank() && server.isNotBlank()) { "Missing APK settings" }
        require(app.isDebuggable || isSwitchable) { "A release build needs a trackKey" }
        require(!isSwitchable || channel == MAIN_TRACK) { "Release builds are on $MAIN_TRACK" }
    }

    fun feed(track: String) = apkFeed(id, track)

    fun verify(bytes: ByteArray, track: String): ApkRelease {
        val release = ApkRelease.verify(bytes, if (track == channel) key else trackKey)
        require(release.feed == feed(track)) { "Different APK feed" }
        require(release.switchable == isSwitchable) { "Different kind of build" }
        return release
    }

    fun checkTarget(release: ApkRelease, track: String) {
        release.checkTarget(
            id,
            track,
            installed.version,
            installed.certificate,
            Build.VERSION.SDK_INT,
            Build.SUPPORTED_ABIS.toList(),
        )
    }

    fun verifyArchive(release: ApkRelease, file: File) {
        release.checkFile(file)
        val info =
            requireNotNull(pm.getPackageArchiveInfo(file.path, signingFlags)) { "Invalid APK" }
        val app = requireNotNull(info.applicationInfo)
        require(
            info.packageName == id &&
                info.version == release.versionCode &&
                info.certificate == installed.certificate &&
                app.minSdkVersion == release.minSdk &&
                app.isDebuggable == this.app.isDebuggable &&
                info.splitNames.isNullOrEmpty()
        ) {
            "APK does not match the signed release"
        }
    }

    companion object {
        fun of(context: Context) = Client(context.packageManager, context.packageName)
    }
}
