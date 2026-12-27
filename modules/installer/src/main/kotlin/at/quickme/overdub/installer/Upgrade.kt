package at.quickme.overdub.installer

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import rikka.shizuku.Shizuku

/** Shizuku can deliver the Binder after Android creates our provider on a cold start. */
internal fun awaitShizuku(): Boolean {
    if (Shizuku.pingBinder()) return allowed()
    val ready = CountDownLatch(1)
    val listener = Shizuku.OnBinderReceivedListener { ready.countDown() }
    Shizuku.addBinderReceivedListenerSticky(listener)
    try {
        return ready.await(3, TimeUnit.SECONDS) && allowed()
    } finally {
        Shizuku.removeBinderReceivedListener(listener)
    }
}

/** Called on the provider's Binder thread, so the main thread can receive the service. */
internal fun Context.upgrade(file: File, confirm: () -> Boolean): Boolean {
    val args =
        Shizuku.UserServiceArgs(ComponentName(this, Upgrade::class.java))
            .daemon(false)
            .processNameSuffix("upgrade")
            .version(1)
    val remote = CompletableFuture<IUpgrade>()
    val connection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                remote.complete(IUpgrade.Stub.asInterface(binder))
            }

            override fun onServiceDisconnected(name: ComponentName) {
                remote.cancel(false)
            }
        }
    Shizuku.bindUserService(args, connection)
    try {
        val service = remote.get(15, TimeUnit.SECONDS)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use {
            confirm() && service.install(it, file.length(), Process.myUserHandle().hashCode())
        }
    } finally {
        Shizuku.unbindUserService(args, connection, true)
    }
}

/**
 * Shizuku user service. The command and its flags are fixed. No shell, paths or arbitrary options.
 */
class Upgrade : IUpgrade.Stub() {
    override fun install(apk: ParcelFileDescriptor, size: Long, user: Int): Boolean =
        ParcelFileDescriptor.AutoCloseInputStream(apk).use { input ->
            require(size > 0 && user >= 0)
            val process =
                ProcessBuilder(
                        "/system/bin/pm",
                        "install",
                        "-r",
                        "--user",
                        user.toString(),
                        "-S",
                        size.toString(),
                    )
                    .redirectErrorStream(true)
                    .start()
            try {
                process.outputStream.use { input.copyTo(it) }
                process.waitFor(120, TimeUnit.SECONDS) && process.exitValue() == 0
            } finally {
                process.destroy()
            }
        }

    override fun destroy(): Unit = exitProcess(0)
}
