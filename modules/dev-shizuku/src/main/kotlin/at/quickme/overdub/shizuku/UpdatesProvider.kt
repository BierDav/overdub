package at.quickme.overdub.shizuku

import android.content.Context
import android.content.pm.PackageManager
import at.quickme.overdub.android.ShizukuInstaller
import at.quickme.overdub.android.ShizukuInstaller.Result
import at.quickme.overdub.apk.ApkRelease
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuProvider

/** The normal Shizuku provider, registered only in debug apps which chose this dependency. */
class UpdatesProvider : ShizukuProvider() {
    override fun onCreate(): Boolean {
        val created = super.onCreate()
        if (created) ShizukuInstaller.instance = InAppInstaller
        return created
    }
}

private object InAppInstaller : ShizukuInstaller {
    private const val REQUEST = 0x4f56

    override fun install(
        context: Context,
        file: File,
        release: ApkRelease,
        ready: () -> Boolean,
    ): Result {
        if (!awaitShizuku()) return Result.UNAVAILABLE
        if (!ready()) return Result.DEFERRED
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            return if (Shizuku.shouldShowRequestPermissionRationale()) Result.UNAVAILABLE
            else Result.ASK_PERMISSION
        }
        // Installation may have waited for the app to be idle or for a permission grant.
        require(release.applicationId == context.packageName)
        release.checkFile(file)
        return context.upgrade(file, ready)
    }

    /** Shizuku publishes its Binder before the handshake with this application has finished. */
    private fun awaitShizuku(): Boolean {
        val ready = CountDownLatch(1)
        val listener = Shizuku.OnBinderReceivedListener { ready.countDown() }
        Shizuku.addBinderReceivedListenerSticky(listener)
        try {
            return ready.await(3, TimeUnit.SECONDS) && Shizuku.pingBinder() && !Shizuku.isPreV11()
        } finally {
            Shizuku.removeBinderReceivedListener(listener)
        }
    }

    override suspend fun requestPermission(): Boolean {
        if (!Shizuku.pingBinder()) return false
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return true
        val answer = CompletableDeferred<Boolean>()
        val listener = Shizuku.OnRequestPermissionResultListener { code, result ->
            if (code == REQUEST) answer.complete(result == PackageManager.PERMISSION_GRANTED)
        }
        val died = Shizuku.OnBinderDeadListener { answer.complete(false) }
        Shizuku.addRequestPermissionResultListener(listener)
        Shizuku.addBinderDeadListener(died)
        try {
            Shizuku.requestPermission(REQUEST)
            return withTimeoutOrNull(90_000) { answer.await() } == true
        } finally {
            Shizuku.removeBinderDeadListener(died)
            Shizuku.removeRequestPermissionResultListener(listener)
        }
    }
}
