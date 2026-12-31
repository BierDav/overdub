package at.quickme.overdub

import kotlin.concurrent.Volatile
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * Keeps updates on the device, and goes back to the last version that worked if one crashes.
 *
 * An app starts with `OverdubApp.start` before anything else and puts `OverdubApp.UpdateEffect()`
 * at the beginning of its UI. The effect calls [uiStarted] and, after five seconds, [confirm]. An
 * app with another UI or a health check of its own calls these two itself.
 *
 * A new update is used from the next start on. One that was never confirmed is gone after one
 * crash, or after two starts that hung or ended without [confirm]. One that has worked before is
 * gone after three such runs in a row. Then the app uses the last update that worked, or runs as it
 * was shipped.
 *
 * Nothing in here throws because of an update, a server or a full disk: the app has to go on. What
 * happens is an [UpdateEvent].
 */
public object Updates {
    private class Run(
        val store: UpdateStore,
        val server: String?,
        val groups: Set<String>,
        checkNow: Boolean,
        val tell: (UpdateEvent) -> Unit,
    ) {
        val checksItself = checkNow && server != null
    }

    @Volatile private var run: Run? = null

    /**
     * What `OverdubApp.start` does: installs the current update, and then asks the [server] for the
     * next one in the background. Only the first call in a process does something.
     *
     * @param directory where the app may keep files that stay, such as `noBackupFilesDir` on
     *   Android and Application Support on iOS. Overdub makes a folder of its own in it.
     * @param publicKeys those that `overdub keygen` printed. Each one takes the place of all before
     *   it: after an update signed with the second key, the app never takes one of the first again.
     *   Without any, such as in a build for development, the app takes no updates.
     * @param server the folder that `overdub publish` writes, or an app of a deployment server. It
     *   has to be an `https` address, except on this computer. Null for apps that only [accept].
     * @param groups who may get an update before others, such as `staff`. Use words that say
     *   nothing about a person: a-z, 0-9 and `-`.
     * @param checkNow false for apps that only call [check] themselves, for example without a
     *   metered network
     * @param onEvent gets everything that happens, on any thread
     * @throws IllegalArgumentException if a key is not one of `overdub keygen`, or only some of
     *   them are blank: the app would not trust the backup key, and nobody would notice
     */
    @OverdubCompilerApi
    public fun start(
        host: OverdubHost,
        directory: String,
        publicKeys: List<String>,
        server: String?,
        groups: Set<String> = emptySet(),
        checkNow: Boolean = true,
        onEvent: (UpdateEvent) -> Unit = ::println,
    ) {
        val tell = careful(onEvent)
        fun warn(text: String) = tell(UpdateEvent(WARNING, text))
        if (run != null) return warn("the updates have started already, so this start did nothing")
        // A build with `overdub.mode=off` has a host without an ID.
        if (host.hostId.isEmpty())
            return warn("this app was built without Overdub, so it takes no updates")
        if (publicKeys.all { it.isBlank() })
            return warn("there are no publicKeys, so the app takes no updates")
        val store = UpdateStore(Folder("$directory/overdub"), TrustedKeys(publicKeys), host, tell)
        val new = Run(store, server?.ifBlank { null }, groups.toSet(), checkNow, tell)
        run = new
        store.start()
        onceStarted(store::survivedStart)
        if (new.checksItself) inBackground { check(new, null) }
        // Not an event: a process without a UI may be right, and nobody wants a report about that.
        inBackground(REMINDER) {
            if (!store.isConfirmed)
                println(
                    "[overdub] After 30 seconds nobody has confirmed that the app works. If it has " +
                        "a UI, call OverdubApp.UpdateEffect() at its beginning."
                )
        }
    }

    /** A mistake in a log function must not look like one of an update. */
    private fun careful(onEvent: (UpdateEvent) -> Unit): (UpdateEvent) -> Unit = { event ->
        try {
            onEvent(event)
        } catch (e: Exception) {
            println("[overdub] onEvent failed with $e for: ${event.message}")
        }
    }

    /**
     * Fetches the update for a start with another [directory], for apps that let people choose
     * between tracks. Takes as long as the network does, and changes nothing in this process.
     *
     * @return whether the next start with [directory] runs an update
     */
    @OverdubInternalApi
    public fun prepare(
        directory: String,
        publicKeys: List<String>,
        host: OverdubHost,
        server: String,
    ): Boolean {
        val other =
            UpdateStore(Folder("$directory/overdub"), TrustedKeys(publicKeys), host, ::println)
        other.prepare()
        return other.check(server, emptySet()).kind == READY || other.hasUpdate
    }

    /**
     * The UI appears. From now on this run counts as a bad one until [confirm]. A process that
     * never shows a UI, for example for a push message, does not count.
     */
    public fun uiStarted() {
        run?.store?.uiStarted()
    }

    /** The app works. Call it when the UI has been there for a moment. */
    public fun confirm() {
        val run = run ?: return
        // A deployment server waits for this before it goes on to more devices.
        if (run.store.confirm() && run.checksItself) inBackground { check(run, null) }
    }

    /**
     * Asks the server of `OverdubApp.start` for a new update, and keeps it for the next start. The
     * app does this at every start by itself. One that stays open for days should ask again. If
     * another check is running, this one waits for it and has the same result. It cannot be
     * cancelled, and without a network it can take a minute.
     *
     * A deployment server also wants to know how this installation does. It then gets a random ID,
     * the update that runs and whether it works, the last crash without its message, the [groups]
     * and every [signal]. A folder of files gets none of that.
     *
     * @param groups instead of those of the start
     * @return [READY][UpdateEvent.Kind.READY] if the next start runs something else than this one.
     *   An app that never ends by itself can restart when nobody uses it.
     */
    public suspend fun check(groups: Set<String>? = null): UpdateEvent =
        suspendCoroutine { continuation ->
            inBackground { continuation.resume(checkBlocking(groups)) }
        }

    /** [check] for our own tests and tools without coroutines. */
    @OverdubInternalApi
    public fun checkBlocking(groups: Set<String>? = null): UpdateEvent {
        val run = run ?: return NOT_STARTED
        return check(run, groups)
    }

    private fun check(run: Run, groups: Set<String>?): UpdateEvent =
        if (run.server == null)
            UpdateEvent(WARNING, "there is no server to ask, see OverdubApp.start").also(run.tell)
        else run.store.check(run.server, groups?.toSet() ?: run.groups)

    /**
     * Like [check] for apps that fetch the file of an update in their own way. It has to be the
     * signed file of `overdub publish`. It checks and stores all of it before it returns, so do not
     * call it on the main thread.
     *
     * @return [READY][UpdateEvent.Kind.READY] if it is used from the next start on, or if it says
     *   that something else is
     */
    public fun accept(update: ByteArray): UpdateEvent = run?.store?.accept(update) ?: NOT_STARTED

    /**
     * Counts something that says whether the app does its job, such as `checkout-done`. A
     * deployment server compares devices with and without an update, and can stop a rollout.
     */
    public fun signal(name: String) {
        run?.store?.signal(name)
    }

    /**
     * The number of the update that runs in this process, for crash reports and an "About" page.
     * `overdub publish` and `overdub inspect` show the same one. Null for the app as it was
     * shipped.
     */
    public val running: Long?
        get() = run?.store?.runningNumber

    /**
     * What a crash reporter cannot see: the functions of the update that the [exception] came
     * through, with file and line, and then its causes. The normal stack trace only shows the
     * interpreter there. Call it in the process that has crashed, for example in `beforeSend` of
     * Sentry: only the last exception that has left the update is known. It leaves out all
     * messages, because they often contain what somebody has typed. The text is for people, its
     * form can change.
     */
    public fun describeCrash(exception: Throwable): String = CrashTrace.describe(exception)

    private val NOT_STARTED =
        UpdateEvent(WARNING, "the updates have not started, see OverdubApp.start")

    private const val REMINDER = 30_000
}
