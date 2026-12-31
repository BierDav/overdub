package at.quickme.overdub.android

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.Updates
import at.quickme.overdub.apk.ApkRelease
import at.quickme.overdub.apk.InstalledApk
import at.quickme.overdub.apk.MAIN_TRACK
import at.quickme.overdub.apk.OverdubLink
import at.quickme.overdub.apk.TrackInfo
import at.quickme.overdub.apk.TrackSwitch
import at.quickme.overdub.apk.canRead
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What an app passes to `OverdubApp.start`, so that updates come from the chosen track. */
class TrackUpdates(val directory: String, val publicKeys: List<String>, val server: String)

/** What the user has to answer, or waits for. */
sealed interface TrackStep {
    data object None : TrackStep

    data object Looking : TrackStep

    /**
     * @property size of the download, 0 if the installed app only has to start again
     * @property isOneWay its database is one that Main does not know yet
     */
    data class Open(val track: TrackInfo, val size: Long, val isOneWay: Boolean) : TrackStep

    /** The data on the phone is newer than [track]. It can only be installed without the data. */
    data class Blocked(val track: TrackInfo) : TrackStep

    /** Shows the code of a checkout. Without [isKnown], its computer has to be trusted first. */
    data class Preview(val link: OverdubLink.Dev, val isKnown: Boolean) : TrackStep

    data class Failed(val message: String) : TrackStep
}

/**
 * @property current what the app runs, as it was when somebody chose it
 * @property all what the server has, Main first
 * @property hasEnded the branch was merged or closed, so nothing new comes on [current]
 * @property preview the checkout that is shown. It ends with the process.
 * @property previews the last ones, to show them again without their link
 */
data class TrackState(
    val current: TrackInfo,
    val all: List<TrackInfo> = emptyList(),
    val hasEnded: Boolean = false,
    val step: TrackStep = TrackStep.None,
    val preview: OverdubLink.Dev? = null,
    val previews: List<OverdubLink.Dev> = emptyList(),
) {
    /** For `OverdubDev`. */
    val devServer: String?
        get() = preview?.key
}

/**
 * Lets people try the build of a branch in the installed release app, and go back to Main.
 *
 * Nothing changes before the user confirms it, also not after a link. Methods are called on the
 * main thread. See docs/tracks.md.
 */
class Tracks private constructor(private val context: Context, private val client: Client) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var accept: (() -> Unit)? = null

    /** Which updates fit, see `OverdubHost`. Empty if the app takes only APKs. */
    private var host: OverdubHost? = null
    private var base = context.filesDir.path

    init {
        recognize()
    }

    @Volatile
    internal var installed =
        InstalledApk(
            prefs.getString("apkTrack", null) ?: MAIN_TRACK,
            prefs.getLong("apkNumber", 0),
            prefs.getString("apkHash", null).orEmpty(),
        )
        private set

    /** The chosen track. The installed APK may be that of Main, with updates of the track. */
    val current: String = prefs.getString("track", null) ?: MAIN_TRACK

    /** All that have ever run on the data of this app. Clearing the data clears this as well. */
    internal val migrations: Set<String> = prefs.getStringSet("migrations", null).orEmpty()

    private val mutable = MutableStateFlow(TrackState(remembered(), previews = savedPreviews()))
    val state = mutable.asStateFlow()

    private fun remembered(): TrackInfo {
        val saved = prefs.getString("info", null)
        val info = saved?.let { runCatching { TrackInfo.list(it).single() }.getOrNull() }
        return info?.takeIf { it.name == current } ?: TrackInfo(current, title = current)
    }

    /** After an installation, finds out which APK this is. All of them have one versionCode. */
    private fun recognize() {
        val time = client.installed.lastUpdateTime
        if (prefs.getLong("installedAt", -1) != time) {
            val apk = checkNotNull(client.installed.applicationInfo).sourceDir
            val hash = ApkRelease.digest(File(apk))
            val edit = prefs.edit().putLong("installedAt", time).putString("apkHash", hash)
            if (hash == prefs.getString("nextHash", null)) {
                // nothing is written down yet, so the next start tries it again
                if (prefs.getBoolean("nextIsEmpty", false) && !startEmpty()) refuse()
                val track = prefs.getString("nextTrack", null)
                edit.putString("apkTrack", track).putString("track", track)
                edit.putLong("apkNumber", prefs.getLong("nextNumber", 0))
                edit.putString("info", prefs.getString("nextInfo", null))
            } else if (hash != prefs.getString("apkHash", null)) {
                // Somebody has installed Main by hand, for example because a branch crashed.
                for (key in listOf("apkTrack", "track", "apkNumber", "info")) edit.remove(key)
            }
            for (key in NEXT) edit.remove(key)
            check(edit.commit()) { "The storage is full" }
        } else keepData()
        val known = prefs.getStringSet("migrations", null).orEmpty()
        if (!client.migrations.canRead(known)) refuse()
        if (!known.canRead(client.migrations))
            check(prefs.edit().putStringSet("migrations", client.migrations).commit()) {
                "The storage is full"
            }
    }

    /**
     * The user has agreed. Runs before anything of the app can open the old files. Android could
     * also delete them, but together with what this class knows.
     *
     * @return whether all files are gone
     */
    private fun startEmpty(): Boolean {
        val own = File(context.dataDir, "shared_prefs/$PREFS.xml")
        val folders =
            listOf(context.dataDir, context.createDeviceProtectedStorageContext().dataDir) +
                context.getExternalFilesDirs(null) +
                context.externalCacheDirs
        var isEmpty = true
        for (folder in folders.filterNotNull()) {
            val files = folder.listFiles()
            if (files == null && folder.exists()) isEmpty = false
            for (file in files.orEmpty()) when {
                file.name == "lib" -> Unit
                file == own.parentFile ->
                    for (it in file.listFiles().orEmpty()) if (it != own && !it.delete())
                        isEmpty = false
                !file.deleteRecursively() -> isEmpty = false
            }
        }
        // whoever signs in next has not trusted any computer
        return isEmpty &&
            prefs.edit().remove("migrations").remove("computers").remove("previews").commit()
    }

    /** What the user has agreed to was one installation. It must not count for a later one. */
    internal fun keepData() {
        if (prefs.contains("nextIsEmpty")) prefs.edit().remove("nextIsEmpty").commit()
    }

    /**
     * Somebody has installed a build by hand that does not know the database, for example Main
     * after a branch that crashed. It would crash as well or damage the data, so it does not start.
     */
    private fun refuse() {
        val process = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(process)
        // not for a message that has woken the app up
        if (process.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE) {
            Toast.makeText(context, R.string.overdub_too_new, Toast.LENGTH_LONG).show()
            val uri = Uri.fromParts("package", client.id, null)
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
        Runtime.getRuntime().exit(0)
    }

    /**
     * Where the updates of the current track are. Pass it to `OverdubApp.start`.
     *
     * @param directory where those of Main are, as in an app without tracks
     */
    fun updates(host: OverdubHost, directory: String = context.filesDir.path): TrackUpdates {
        this.host = host
        base = directory
        // updates of tracks that nobody uses any more
        folder.listFiles()?.filter { it.name != current }?.forEach { it.deleteRecursively() }
        return updatesOf(current)
    }

    private val folder
        get() = File(base, "overdub-tracks")

    private fun updatesOf(track: String) =
        if (track == MAIN_TRACK) TrackUpdates(
                base,
                host?.publicKeys.orEmpty().ifEmpty { listOf(client.key) },
                client.server,
            )
        else
            TrackUpdates(
                File(folder, track).path,
                listOf(client.trackKey),
                "${client.server}/track/$track",
            )

    /** Reads the list, for a page that shows it. */
    fun refresh() {
        scope.launch {
            try {
                val all = withContext(Dispatchers.IO) { ask() }
                val mine =
                    all.find { it.name == current } ?: withContext(Dispatchers.IO) { askCurrent() }
                if (mine != null && current != MAIN_TRACK) remember("info", mine)
                mutable.update {
                    it.copy(
                        current = mine ?: it.current,
                        all = all,
                        hasEnded = mine?.endedAt != null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.i("Overdub", "Tracks unavailable", e)
            }
        }
    }

    private fun remember(key: String, info: TrackInfo) =
        prefs.edit().putString(key, TrackInfo.text(listOf(info))).commit()

    private fun ask(name: String = ""): List<TrackInfo> {
        fun text(value: String) = URLEncoder.encode(value, "UTF-8")
        val build = host?.hostId.orEmpty()
        val url = URI("${client.server}/tracks?name=${text(name)}&build=${text(build)}").toURL()
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            check(connection.responseCode == 200) {
                "The server answered ${connection.responseCode}"
            }
            return TrackInfo.list(connection.inputStream.use { it.readBytes() }.decodeToString())
        } finally {
            connection.disconnect()
        }
    }

    /** What the server says about the track that is on, for the check for updates. */
    internal fun askCurrent(): TrackInfo? = ask(current).find { it.name == current }

    // ---- links

    /** @return whether the link is one of this app. The user still has to confirm it. */
    fun handle(link: String): Boolean {
        when (val wish = OverdubLink.parse(link, client.id, client.server) ?: return false) {
            is OverdubLink.Track -> open(wish.name)
            is OverdubLink.Dev -> preview(wish)
        }
        return true
    }

    /** Asks whether to show this checkout, one of [TrackState.previews] or from a link. */
    fun preview(link: OverdubLink.Dev) {
        cancel()
        if (!link.isGenuine)
            return step(TrackStep.Failed(context.getString(R.string.overdub_bad_link)))
        val isKnown = link.computer in computers
        step(TrackStep.Preview(link, isKnown)) {
            if (!isKnown) prefs.edit().putStringSet("computers", computers + link.computer).apply()
            mutable.update { it.copy(preview = link) }
            // a new checkout of the same branch has another key, but nobody wants to see both
            val others =
                state.value.previews.filter {
                    it.key != link.key && (it.name != link.name || it.computer != link.computer)
                }
            save(listOf(link) + others)
        }
    }

    private fun savedPreviews() =
        prefs.getString("previews", null).orEmpty().lines().mapNotNull {
            OverdubLink.parse("overdub://${client.id}/dev/$it", client.id, client.server)
                as? OverdubLink.Dev
        }

    private fun save(previews: List<OverdubLink.Dev>) {
        val kept = previews.take(MAX_PREVIEWS)
        prefs.edit().putString("previews", kept.joinToString("\n")).apply()
        mutable.update { it.copy(previews = kept) }
    }

    /** Takes a checkout off the list. Its computer stays known. */
    fun forget(preview: OverdubLink.Dev) {
        if (state.value.preview?.key == preview.key) stopPreview()
        save(state.value.previews.filter { it.key != preview.key })
    }

    private val computers: Set<String>
        get() = prefs.getStringSet("computers", null).orEmpty()

    /** Every computer has to be confirmed as an unknown one again. */
    fun forgetComputers() {
        cancel() // a question can be about one that was known until now
        prefs.edit().remove("computers").apply()
        save(emptyList())
        stopPreview()
    }

    /** Shows the installed app again. */
    fun stopPreview() = mutable.update { it.copy(preview = null) }

    // ---- switching

    /** Finds out how to get to the track [name], and asks the user. */
    fun open(name: String) {
        cancel()
        step(TrackStep.Looking)
        job = scope.launch {
            try {
                val (info, plan) = withContext(Dispatchers.IO) { plan(name) }
                propose(info, plan)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                step(TrackStep.Failed(e.message ?: context.getString(R.string.overdub_not_opened)))
            }
        }
    }

    private suspend fun plan(name: String): Pair<TrackInfo, TrackSwitch> {
        val info =
            checkNotNull(ask(name).find { it.name == name }) {
                context.getString(R.string.overdub_missing, name)
            }
        check(info.endedAt == null) { context.getString(R.string.overdub_has_ended, info.label) }
        val updates = ApkUpdates.get(context)
        val offered = updates.offered(name)
        val main = if (name == MAIN_TRACK) offered else updates.offered(MAIN_TRACK)
        val plan = TrackSwitch.plan(info, offered, main, installed, migrations)
        // What people agree to is what is signed. There may already be a newer one than in the
        // list.
        val isApk = plan is TrackSwitch.Install || plan is TrackSwitch.Blocked
        return (if (isApk) info.copy(commit = offered?.commit.orEmpty()) else info) to plan
    }

    private fun propose(info: TrackInfo, plan: TrackSwitch) =
        when (plan) {
            TrackSwitch.Restart,
            TrackSwitch.Update ->
                if (info.name == current)
                    step(
                        TrackStep.Failed(
                            context.getString(R.string.overdub_already_open, info.label)
                        )
                    )
                else
                    step(TrackStep.Open(info, 0, false)) {
                        restartOn(info, plan == TrackSwitch.Update)
                    }
            is TrackSwitch.Install ->
                step(TrackStep.Open(info, plan.release.size, plan.isOneWay)) {
                    install(info, plan.release, isEmpty = false)
                }
            is TrackSwitch.Blocked ->
                step(TrackStep.Blocked(info)) { install(info, plan.release, isEmpty = true) }
            TrackSwitch.Nothing ->
                step(
                    TrackStep.Failed(
                        if (installed.track == MAIN_TRACK)
                            context.getString(R.string.overdub_no_build, info.label)
                        else context.getString(R.string.overdub_main_first, info.label)
                    )
                )
        }

    private fun install(info: TrackInfo, release: ApkRelease, isEmpty: Boolean) =
        ApkUpdates.get(context).switchTo(release) { expect(info, release, isEmpty) }

    /** Written down before the installation, because it ends this process. */
    internal fun expect(info: TrackInfo, release: ApkRelease, isEmpty: Boolean = false) =
        prefs
            .edit()
            .putString("nextHash", release.sha256)
            .putString("nextTrack", release.channel)
            .putLong("nextNumber", release.publishedAt)
            .putString("nextInfo", TrackInfo.text(listOf(info)))
            .putBoolean("nextIsEmpty", isEmpty)
            .commit()

    /** The same APK, which somebody has installed by hand, is on Main under a number. */
    internal fun adopt(release: ApkRelease) {
        installed = InstalledApk(release.channel, release.publishedAt, release.sha256)
        prefs
            .edit()
            .putString("apkTrack", release.channel)
            .putLong("apkNumber", release.publishedAt)
            .apply()
    }

    private fun restartOn(info: TrackInfo, needsUpdate: Boolean) {
        step(TrackStep.Looking)
        job = scope.launch {
            val isReady =
                withContext(Dispatchers.IO) {
                    val host = host
                    val to = updatesOf(info.name)
                    !needsUpdate ||
                        host != null && Updates.prepare(to.directory, to.publicKeys, host, to.server)
                }
            if (!isReady)
                return@launch step(TrackStep.Failed(context.getString(R.string.overdub_not_loaded)))
            // the app may be in the background by now, or in a call
            if (!ApkUpdates.get(context).ready)
                return@launch step(TrackStep.Open(info, 0, false)) { restartOn(info, false) }
            remember("info", info)
            prefs.edit().putString("track", info.name).commit()
            val start = context.packageManager.getLaunchIntentForPackage(client.id)?.component
            if (start != null) context.startActivity(Intent.makeRestartActivityTask(start))
            Runtime.getRuntime().exit(0)
        }
    }

    /**
     * What the user has confirmed: the track, the computer, or losing the data.
     *
     * @param shown the question that they have answered. A link may have brought another one since.
     *   One that reads the same counts as the same, because the screen does not change for it.
     */
    fun confirm(shown: TrackStep) {
        val action = accept?.takeIf { state.value.step == shown } ?: return
        step(TrackStep.None)
        action()
    }

    fun cancel() {
        job?.cancel()
        step(TrackStep.None)
    }

    private fun step(step: TrackStep, accept: (() -> Unit)? = null) {
        this.accept = accept
        mutable.update { it.copy(step = step) }
    }

    companion object {
        private const val PREFS = "overdub-tracks"
        private const val MAX_PREVIEWS = 5
        private val NEXT = listOf("nextHash", "nextTrack", "nextNumber", "nextInfo", "nextIsEmpty")
        private var instance: Tracks? = null

        /** Null if the app is not set up for tracks, see `overdubApk.trackKey`. */
        @Synchronized
        fun get(context: Context): Tracks? {
            instance?.let {
                return it
            }
            val app = context.applicationContext
            val client = Client.of(app)
            if (!client.isSwitchable) return null
            return Tracks(app, client).also { instance = it }
        }
    }
}
