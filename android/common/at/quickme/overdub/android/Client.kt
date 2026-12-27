package at.quickme.overdub.android

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import at.quickme.overdub.apk.ApkRelease
import at.quickme.overdub.apk.apkFeed
import java.io.File
import java.security.MessageDigest

internal const val INSTALLER = "at.quickme.overdub.installer"
internal const val AUTHORITY = "$INSTALLER.updates"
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

private fun PackageInfo.devApp(): ApplicationInfo {
    val app = requireNotNull(applicationInfo)
    require(app.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) { "Development builds only" }
    return app
}

/** Read the trust anchors from the installed manifest, never from an IPC request or a preview. */
internal class Client(val pm: PackageManager, val id: String) {
    val installed = pm.getPackageInfo(id, signingFlags or PackageManager.GET_META_DATA)
    val app = installed.devApp()

    private fun setting(name: String) =
        app.metaData?.getString(PREFIX + name).orEmpty().removePrefix("value:")

    val key = setting("key")
    val channel = setting("channel")
    val server = setting("server").trimEnd('/')
    val mode = setting("mode")
    val companionSigner = setting("installer")
    val feed = apkFeed(id, channel)
    val approval = listOf(installed.certificate, key, channel).joinToString("|")

    init {
        require(key.isNotBlank() && server.isNotBlank()) { "Missing development APK settings" }
    }

    fun verify(bytes: ByteArray): ApkRelease {
        return ApkRelease.verify(bytes, key).also(::checkTarget)
    }

    fun checkTarget(release: ApkRelease) {
        release.checkTarget(
            id,
            channel,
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
        val app = info.devApp()
        require(
            info.packageName == id &&
                info.version == release.versionCode &&
                info.certificate == installed.certificate &&
                app.minSdkVersion == release.minSdk &&
                info.splitNames.isNullOrEmpty()
        ) {
            "APK does not match the signed release"
        }
    }
}
