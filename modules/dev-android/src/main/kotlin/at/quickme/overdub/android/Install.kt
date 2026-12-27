package at.quickme.overdub.android

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import at.quickme.overdub.apk.ApkRelease
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest

internal enum class CompanionResult {
    INSTALLED,
    DEFERRED,
    UNAVAILABLE,
}

internal class Installer(private val context: Context, private val client: Client) {
    private val installer = context.packageManager.packageInstaller
    private val prefs = context.getSharedPreferences("overdub-install", Context.MODE_PRIVATE)

    /** Clear abandoned writes and confirmations that the user dismissed. Ignore stale callbacks. */
    fun recover() {
        val id = prefs.getInt("session", -1)
        if (id < 0) return
        prefs.edit().remove("session").apply()
        val info = installer.getSessionInfo(id) ?: return
        if (info.installerPackageName == client.id && info.appPackageName == client.id) {
            runCatching { installer.abandonSession(id) }
        }
    }

    /** Only send a private development build to the explicitly pinned companion. */
    fun companion(file: File, metadata: ByteArray, safe: () -> Boolean): CompanionResult {
        val pm = context.packageManager
        if (pm.resolveContentProvider(AUTHORITY, 0)?.packageName != INSTALLER)
            return CompanionResult.UNAVAILABLE
        if (pm.getPackageInfo(INSTALLER, signingFlags).certificate != client.companionSigner)
            return CompanionResult.UNAVAILABLE
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            val extras =
                Bundle().apply {
                    putBinder(
                        "readiness",
                        object : IReadiness.Stub() {
                            override fun ready() = safe()
                        },
                    )
                    putParcelable("apk", fd)
                    putByteArray("metadata", metadata)
                }
            val uri = Uri.parse("content://$AUTHORITY")
            val result = context.contentResolver.call(uri, "install", context.packageName, extras)
            when {
                result?.getBoolean("installed") == true -> CompanionResult.INSTALLED
                result?.getBoolean("deferred") == true -> CompanionResult.DEFERRED
                else -> CompanionResult.UNAVAILABLE
            }
        }
    }

    fun install(
        file: File,
        release: ApkRelease,
        automatic: Boolean,
        ready: () -> Boolean,
    ): Boolean {
        val params =
            PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(client.id)
        params.setSize(release.size)
        if (automatic && Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        try {
            check(prefs.edit().putInt("session", id).commit())
            installer.openSession(id).use { session ->
                session.openWrite("base.apk", 0, release.size).use { output ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    DigestInputStream(file.inputStream(), digest).use { it.copyTo(output) }
                    require(digest.digest().toHexString() == release.sha256) {
                        "APK changed before installation"
                    }
                    session.fsync(output)
                }
                if (!ready()) {
                    recover()
                    return false
                }
                val result =
                    Intent(context, InstallResult::class.java).setAction("overdub.install.$id")
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                session.commit(PendingIntent.getBroadcast(context, id, result, flags).intentSender)
                return true
            }
        } catch (e: Exception) {
            prefs.edit().remove("session").apply()
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }
}

/** PackageInstaller may ask for consent even when automatic self-updates are allowed. */
class InstallResult : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = context.getSharedPreferences("overdub-install", Context.MODE_PRIVATE)
        val session = prefs.getInt("session", -1)
        if (session < 0 || intent.action != "overdub.install.$session") return
        val status =
            intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status != PackageInstaller.STATUS_PENDING_USER_ACTION)
            prefs.edit().remove("session").apply()
        val updates = ApkUpdates.current ?: return
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> updates.completed()
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val approval = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (approval != null) updates.requestApproval(approval)
                else updates.failed("Android did not supply the confirmation screen")
            }
            else ->
                updates.failed(
                    intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                        ?: "Installation failed"
                )
        }
    }
}
