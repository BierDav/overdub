package at.quickme.overdub.installer

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import at.quickme.overdub.android.Client
import at.quickme.overdub.android.IReadiness
import at.quickme.overdub.android.certificate
import at.quickme.overdub.android.signingFlags
import at.quickme.overdub.apk.ApkRelease
import at.quickme.overdub.apk.copyApk
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** An authorized app can replace only its own package, through its pinned channel. */
class InstallProvider : ContentProvider() {
    private val busy = AtomicBoolean()

    @Suppress("DEPRECATION")
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val reply = Bundle()
        val context = requireNotNull(context)
        if (method != "install" || arg == null || arg != callingPackage || extras == null)
            return reply
        val uid = Binder.getCallingUid()
        val token = Binder.clearCallingIdentity()
        try {
            val client = Client(context.packageManager, arg)
            fun authorized() =
                client.app.uid == uid &&
                    client.mode == "SHIZUKU" &&
                    context.approvals().getString(arg, null) == client.approval
            if (
                !authorized() ||
                    client.companionSigner !=
                        context.packageManager
                            .getPackageInfo(
                                context.packageName,
                                signingFlags,
                            )
                            .certificate
            )
                return reply
            val readiness =
                IReadiness.Stub.asInterface(extras.getBinder("readiness")) ?: return reply
            val bytes = extras.getByteArray("metadata") ?: return reply
            require(bytes.size <= ApkRelease.MAX_METADATA)
            val release = client.verify(bytes)
            val descriptor = extras.getParcelable<ParcelFileDescriptor>("apk") ?: return reply
            descriptor.use { fd ->
                val stat = Os.fstat(fd.fileDescriptor)
                require(OsConstants.S_ISREG(stat.st_mode) && stat.st_size == release.size)
                if (!awaitShizuku() || !busy.compareAndSet(false, true)) return reply
                try {
                    // A client may still hold a writable descriptor. Verify and pass our own copy.
                    val file = File(context.noBackupFilesDir, "update.apk")
                    try {
                        ParcelFileDescriptor.AutoCloseInputStream(fd).use {
                            it.copyApk(file, release.size)
                        }
                        client.verifyArchive(release, file)
                        val installed =
                            context.upgrade(file) {
                                val ready = readiness.ready()
                                if (!ready) reply.putBoolean("deferred", true)
                                ready && authorized() && allowed()
                            }
                        reply.putBoolean("installed", installed)
                    } finally {
                        file.delete()
                    }
                } finally {
                    busy.set(false)
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("Overdub", "Cannot use the companion installer", e)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
        return reply
    }

    override fun onCreate() = true

    override fun getType(uri: Uri): String? = null

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ) = 0
}
