package at.quickme.overdub.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import at.quickme.overdub.android.ShizukuInstaller.Result
import at.quickme.overdub.apk.ApkRelease
import at.quickme.overdub.apk.MAIN_TRACK
import at.quickme.overdub.apk.TrackSwitch
import at.quickme.overdub.apk.canRead
import at.quickme.overdub.dev.DevStatus
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class InstallMode {
    ASK,
    AUTOMATIC,
    SHIZUKU,
}

sealed interface ApkUpdateState {
    data object Idle : ApkUpdateState

    data object Checking : ApkUpdateState

    /** @property isOneWay its database is one that Main does not know yet */
    data class Available(val release: ApkRelease, val isOneWay: Boolean = false) : ApkUpdateState

    data class Downloading(val progress: Float) : ApkUpdateState

    data object Verifying : ApkUpdateState

    data object Ready : ApkUpdateState

    data object AwaitingShizuku : ApkUpdateState

    data object AwaitingApproval : ApkUpdateState

    data object Installing : ApkUpdateState

    data class Failed(val message: String) : ApkUpdateState
}

/**
 * Process-owned. UI methods are called on the main thread. Replacement normally kills the process.
 */
class ApkUpdates private constructor(private val context: Context) {
    private val client = Client.of(context)
    private val installer = Installer(context, client)
    private val mode = InstallMode.valueOf(client.mode)
    private val tracks = Tracks.get(context)

    /** A track with what this phone knows about it. */
    private class Channel(val name: String, client: Client, context: Context) {
        val feed = Feed(client, name)
        val prefs: SharedPreferences =
            context.getSharedPreferences("overdub-apk-$name", Context.MODE_PRIVATE)
    }

    private fun channel(name: String) = Channel(name, client, context)

    /** @property expect notes where the app is after the installation */
    private class Attempt(
        val channel: Channel,
        val release: ApkRelease,
        val isOneWay: Boolean = false,
        val expect: () -> Boolean = { true },
    )

    private val home = channel(tracks?.current ?: client.channel)

    /** What decides which one is newer. Switchable builds all have the same versionCode. */
    private val ApkRelease.order
        get() = if (switchable) publishedAt else versionCode

    private val folder = File(context.noBackupFilesDir, "overdub-apk")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutable = MutableStateFlow<ApkUpdateState>(ApkUpdateState.Idle)
    val state = mutable.asStateFlow()
    private var lastCheck: Long? = null
    private var lastMismatch: Long? = null
    /** What is offered, loaded or installed. On another channel than [home] only for a switch. */
    private lateinit var attempt: Attempt
    /** The track that the last check or switch was for, also if it did not get to an [attempt]. */
    private var goal = home.name
    private lateinit var file: File
    @Volatile
    internal var ready = false
        private set

    private var approval: Intent? = null
    private var settings = false
    private var recovered = false
    private var fallback = false
    @Volatile private var groups = emptySet<String>()

    fun onStatus(status: DevStatus) {
        if (status != DevStatus.REQUIRES_NEW_BUILD) return
        val now = SystemClock.elapsedRealtime()
        if (lastMismatch?.let { now - it < 30_000 } == true) return
        lastMismatch = now
        checkForUpdates()
    }

    /** The app controls when it is safe for Android to terminate it. */
    fun foreground(safeToInstall: Boolean = true, groups: Set<String> = emptySet()) {
        this.groups = groups
        readiness(safeToInstall)
        when {
            settings && context.packageManager.canRequestPackageInstalls() -> {
                settings = false
                mutable.value = ApkUpdateState.Ready
                installWhenReady()
            }
            mutable.value == ApkUpdateState.Ready -> installWhenReady()
            lastCheck?.let { SystemClock.elapsedRealtime() - it < 15 * 60_000 } != true ->
                checkForUpdates()
        }
    }

    fun background() = readiness(false)

    private fun readiness(safeToInstall: Boolean) {
        ready = safeToInstall
        if (
            !ready &&
                (mutable.value == ApkUpdateState.AwaitingApproval ||
                    mutable.value == ApkUpdateState.AwaitingShizuku)
        )
            mutable.value = ApkUpdateState.Ready
    }

    private var job: Job? = null

    private fun work(action: suspend () -> Unit) {
        job = scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                ensureActive()
                if (e is kotlinx.coroutines.TimeoutCancellationException)
                    failed("APK host timed out")
                else throw e
            } catch (e: Exception) {
                // a request that was cancelled can fail later, when another attempt goes on
                ensureActive()
                failed(e.message ?: "APK update failed")
            }
        }
    }

    private fun Channel.report(): String = buildString {
        val device =
            prefs.getString("device", null)
                ?: UUID.randomUUID().toString().replace("-", "").also {
                    prefs.edit().putString("device", it).apply()
                }
        appendLine("check-in 1")
        appendLine("id $device")
        appendLine("platform android")
        for (group in groups) if (group.matches(Regex("[a-z0-9-]+"))) appendLine("group $group")
        val installed = tracks?.installed
        val isOn =
            if (installed == null) prefs.getLong("pending", -1) == client.installed.version
            else installed.track == name && installed.publishedAt == prefs.getLong("number", -1)
        if (isOn) appendLine("running ${prefs.getLong("number",0)} worked")
    }

    /** Manual checks can offer a skipped version again, but never silently retry it. */
    fun checkForUpdates(manual: Boolean = false) {
        if (mutable.value != ApkUpdateState.Idle && mutable.value !is ApkUpdateState.Failed) return
        lastCheck = SystemClock.elapsedRealtime()
        goal = home.name
        mutable.value = ApkUpdateState.Checking
        tracks?.refresh()
        work {
            val result =
                withContext(Dispatchers.IO) {
                    recover()
                    val offered =
                        try {
                            offered(home)
                        } catch (e: java.io.IOException) {
                            if (manual) throw e
                            android.util.Log.i("Overdub", "APK check unavailable", e)
                            null
                        } ?: return@withContext null
                    if (tracks == null) Attempt(home, offered) else tracks.wanted(offered)
                }
            if (result == null) {
                mutable.value = ApkUpdateState.Idle
                return@work
            }
            attempt = result
            val blocked = home.prefs.getLong("blocked", -1) == result.release.order
            if (blocked && !manual) {
                mutable.value = ApkUpdateState.Idle
                return@work
            }
            fallback = false
            mutable.value = ApkUpdateState.Available(result.release, result.isOneWay)
            if (mode != InstallMode.ASK && !blocked && !result.isOneWay) download()
        }
    }

    private fun recover() {
        if (recovered) return
        installer.recover()
        folder.mkdirs()
        folder.listFiles()?.forEach { it.delete() }
        recovered = true
    }

    /**
     * The newest APK of a track that can be installed, if it is not older than one that this phone
     * has seen there.
     */
    private suspend fun offered(channel: Channel): ApkRelease? {
        val bytes = channel.feed.latest { channel.report() } ?: return null
        val release = client.verify(bytes, channel.name)
        if (release.order < channel.prefs.getLong("highest", 0)) return null
        if (!release.switchable && release.versionCode <= client.installed.version) return null
        client.checkTarget(release, channel.name)
        channel.prefs.edit().putLong("highest", release.order).apply()
        return release
    }

    internal suspend fun offered(track: String): ApkRelease? = offered(channel(track))

    /** Null unless the APK is newer than what is on now, and can take its data. */
    private suspend fun Tracks.wanted(offered: ApkRelease): Attempt? {
        if (offered.sha256 == installed.sha256) {
            if (installed.publishedAt != offered.publishedAt) adopt(offered)
            return null
        }
        if (installed.track == current && offered.publishedAt <= installed.publishedAt) return null
        if (!offered.migrations.canRead(migrations)) {
            android.util.Log.i("Overdub", "The APK does not know the database of this phone")
            return null
        }
        val info = askCurrent() ?: return null
        // an update for the installed build is newer, or the user has gone back to Main
        if ((info.patch ?: 0) >= offered.publishedAt) return null
        val main = if (info.isMain) offered else offered(MAIN_TRACK)
        val plan = TrackSwitch.plan(info, offered, main, installed, migrations)
        val isOneWay = plan is TrackSwitch.Install && plan.isOneWay
        return Attempt(home, offered, isOneWay) { expect(info, offered) }
    }

    /** The user has confirmed it, so it does not ask again before the download. */
    internal fun switchTo(target: ApkRelease, expect: () -> Boolean) {
        // a check or a download that still goes on must not have the last word
        job?.cancel()
        tracks?.keepData()
        if (approval != null) installer.recover()
        approval = null
        settings = false
        fallback = false
        attempt = Attempt(channel(target.channel), target, expect = expect)
        goal = target.channel
        mutable.value = ApkUpdateState.Available(target)
        download()
    }

    fun download() {
        if (mutable.value !is ApkUpdateState.Available) return
        mutable.value = ApkUpdateState.Downloading(0f)
        val channel = attempt.channel
        val release = attempt.release
        work {
            file =
                withContext(Dispatchers.IO) {
                    val job = coroutineContext.job
                    recover()
                    client.checkTarget(release, channel.name)
                    check(channel.prefs.edit().putLong("blocked", release.order).commit())
                    val apk =
                        channel.feed.download(folder, release) { bytes ->
                            job.ensureActive()
                            mutable.value =
                                ApkUpdateState.Downloading(bytes.toFloat() / release.size)
                        }
                    job.ensureActive()
                    mutable.value = ApkUpdateState.Verifying
                    client.verifyArchive(release, apk)
                    apk
                }
            mutable.value = ApkUpdateState.Ready
            installWhenReady()
        }
    }

    private fun installWhenReady() {
        if (!ready || mutable.value != ApkUpdateState.Ready) return
        if (approval != null || settings) {
            mutable.value = ApkUpdateState.AwaitingApproval
            return
        }
        mutable.value = ApkUpdateState.Installing
        val attempt = attempt
        val release = attempt.release
        work {
            withContext(Dispatchers.IO) {
                // Without it, the next start would not know what it is.
                check(attempt.expect()) { "The storage is full" }
                check(
                    attempt.channel.prefs
                        .edit()
                        .putLong("pending", release.versionCode)
                        .putLong("number", release.publishedAt)
                        .commit()
                )
            }
            if (!ready) {
                mutable.value = ApkUpdateState.Ready
                return@work
            }
            if (mode == InstallMode.SHIZUKU && !fallback) {
                when (tryShizuku(release)) {
                    Result.INSTALLED -> return@work completed()
                    Result.DEFERRED -> return@work resumeInstallation()
                    Result.ASK_PERMISSION -> {
                        mutable.value =
                            if (ready) ApkUpdateState.AwaitingShizuku else ApkUpdateState.Ready
                        return@work
                    }
                    Result.UNAVAILABLE -> fallback = true
                }
            }
            if (!ready) {
                mutable.value = ApkUpdateState.Ready
            } else if (!context.packageManager.canRequestPackageInstalls()) {
                settings = true
                mutable.value = ApkUpdateState.AwaitingApproval
            } else {
                val committed =
                    withContext(Dispatchers.IO) {
                        val job = coroutineContext.job
                        installer.install(file, release, mode == InstallMode.AUTOMATIC) {
                            ready && job.isActive
                        }
                    }
                if (!committed) resumeInstallation()
            }
        }
    }

    private fun resumeInstallation() {
        mutable.value = ApkUpdateState.Ready
        installWhenReady()
    }

    private suspend fun tryShizuku(release: ApkRelease): Result =
        withContext(Dispatchers.IO) {
            try {
                ShizukuInstaller.instance?.install(context, file, release) { ready }
                    ?: Result.UNAVAILABLE
            } catch (e: Exception) {
                android.util.Log.w("Overdub", "Shizuku installation unavailable", e)
                Result.UNAVAILABLE
            }
        }

    /** Only request this broad grant after the user has chosen it for this application. */
    fun authorizeShizuku() {
        if (!ready || mutable.value != ApkUpdateState.AwaitingShizuku) return
        mutable.value = ApkUpdateState.Installing
        work {
            fallback =
                try {
                    ShizukuInstaller.instance?.requestPermission() != true
                } catch (e: RuntimeException) {
                    android.util.Log.w("Overdub", "Shizuku authorization unavailable", e)
                    true
                }
            resumeInstallation()
        }
    }

    fun useAndroidInstaller() {
        if (mutable.value != ApkUpdateState.AwaitingShizuku) return
        fallback = true
        resumeInstallation()
    }

    fun approve(activity: Activity) {
        if (!ready || mutable.value != ApkUpdateState.AwaitingApproval) return
        val intent =
            approval
                ?: Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${client.id}"),
                )
        try {
            activity.startActivity(intent)
            if (!settings) mutable.value = ApkUpdateState.Installing
        } catch (e: Exception) {
            failed(e.message ?: "Cannot open the installer")
        }
    }

    fun dismiss() {
        when (mutable.value) {
            is ApkUpdateState.Available,
            ApkUpdateState.AwaitingShizuku,
            ApkUpdateState.AwaitingApproval,
            ApkUpdateState.Ready ->
                attempt.channel.prefs.edit().putLong("blocked", attempt.release.order).apply()
            is ApkUpdateState.Failed -> Unit
            else -> return
        }
        if (approval != null) installer.recover()
        settings = false
        approval = null
        tracks?.keepData()
        mutable.value = ApkUpdateState.Idle
    }

    /** After a failure: tries the same track again, also if the app was on its way to it. */
    fun retry() {
        if (mutable.value !is ApkUpdateState.Failed) return
        val target = goal
        if (target == home.name) return checkForUpdates(manual = true)
        dismiss()
        tracks?.open(target)
    }

    internal fun requestApproval(intent: Intent) {
        approval = intent
        mutable.value = if (ready) ApkUpdateState.AwaitingApproval else ApkUpdateState.Ready
    }

    internal fun failed(message: String) {
        approval = null
        settings = false
        tracks?.keepData()
        mutable.value = ApkUpdateState.Failed(message)
    }

    internal fun completed() {
        mutable.value = ApkUpdateState.Idle
    }

    companion object {
        internal var current: ApkUpdates? = null
            private set

        @Synchronized
        fun get(context: Context): ApkUpdates =
            current ?: ApkUpdates(context.applicationContext).also { current = it }
    }
}
