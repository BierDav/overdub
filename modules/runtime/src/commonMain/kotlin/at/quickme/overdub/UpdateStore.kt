package at.quickme.overdub

import at.quickme.overdub.UpdateEvent.Kind.Companion.OFFLINE
import at.quickme.overdub.UpdateEvent.Kind.Companion.REFUSED
import at.quickme.overdub.UpdateEvent.Kind.Companion.STORAGE
import at.quickme.overdub.UpdateEvent.Kind.Companion.UP_TO_DATE
import at.quickme.overdub.UpdateEvent.Kind.Companion.WENT_BACK
import at.quickme.overdub.op.Op
import kotlin.concurrent.Volatile

/**
 * What [Updates] does, for one start of the app.
 *
 * The files in the [folder]:
 * - `memory`: what the app knows about its updates, see [Memory]. It is there before all others.
 * - `<number>.ovd`: the current update, and the last one before it that worked.
 * - `<number>-<index>.font`: a font of this update, only on Android, see [putOnDisk].
 * - `next`: an update that arrived while the app was running. Only downloads write it.
 * - `ended`: no update with a lower number than this one may run any more. It is there from the
 *   download on, because a newer update can take the place in `next`.
 * - `<sha256>.part`: verified pieces of universal updates, shared by current, previous and next.
 * - `latest`: what the server had to offer last, so that nothing is fetched twice.
 * - `id`, `failed`, `crash`, `signals`: only for a deployment server, see [Reports].
 * - `lock`: empty, see [Processes]. Another process may have changed any of the others.
 */
internal class UpdateStore(
    private val folder: Folder,
    private val keys: TrustedKeys,
    private val host: OverdubHost,
    private val tell: (UpdateEvent) -> Unit,
) {
    /**
     * What the [memory] is for. It has the places of the keys, which mean nothing with other keys.
     */
    private val build = "${host.hostId}-${keys.id}"

    @Volatile private var memory = Memory(build)

    /** The files could be read, so [memory] is what they said last. */
    @Volatile private var isReady = false

    /** The start has not seen the files, because another process had the lock. */
    private var wasLocked = false

    /** The update in this process. The current one may be newer, if another process took it. */
    @Volatile private var running: Current? = null

    /** This run counts as a bad one until [confirm]. */
    @Volatile private var isOpened = false

    /** The app has said that it works, with or without an update. */
    @Volatile
    var isConfirmed = false
        private set

    /** It could not be written down, so the next [check] tries again. */
    @Volatile private var isConfirmLost = false

    /** An exception is about to end the app, which may take a moment. */
    @Volatile private var isEnding = false

    private var run = Run()

    /** Only one check at a time. The others wait for its [result]. */
    private val checking = newLock()
    @Volatile private var result: Result? = null

    /** @property worked what the server was told about the update that runs */
    private class Result(val groups: Set<String>, val worked: Boolean?, val event: UpdateEvent)

    private val processes = folder.processes
    private val reports = Reports(folder)

    /** No other process needs the files of an older update. */
    private var isAlone = true

    /**
     * The newest update that this start has seen, also if it could not use it. Only a newer one is
     * a reason to start again, or the app would do that forever.
     */
    @Volatile private var seen = 0L

    /** What the start has to tell, but not while other processes wait for it. */
    private val untold = mutableListOf<UpdateEvent>()

    /** An earlier start has already taken it. */
    val hasUpdate: Boolean
        get() = memory.current != null

    /** What the update that runs was published as. */
    val runningNumber: Long?
        get() = running?.let(::numberOf)

    /**
     * Counts as a bad run at first, so that an update that hangs or crashes at once is known. See
     * [survivedStart].
     */
    fun start() {
        val module =
            try {
                processes.oneAtATime(writes = false) {
                    try {
                        choose()
                    } finally {
                        // before another start can look, as this one has not been counted
                        if (running == null) processes.decided()
                    }
                }
            } catch (e: Unreadable) {
                // An iPhone keeps files locked until its owner has unlocked it. Nothing is lost.
                isReady = false
                report(STORAGE, "cannot read ${e.message}, so the app runs as shipped this time")
                null
            }
        untold.forEach(tell)
        untold.clear()
        val saves = module != null && module.live and Op.SAVES != 0
        dropStateOfOtherVersions(if (saves) "${running?.number}" else "")
        if (module == null) return
        onCrash(::crashed)
        Overdub.install(module)
    }

    /** The update for this process, null for the shipped app. */
    private fun choose(): Module? {
        // The other process could write over what this one changes, and bring back an update that
        // has ended.
        if (!processes.isSure) {
            wasLocked = true
            report(STORAGE, "$LOCKED, so the app runs as shipped this time")
            return null
        }
        memory = remembered()
        isReady = true
        isAlone = processes.enter()
        dropEnded()
        val tried = memory.current?.number
        val undecided = undecided()
        giveUpOnBadUpdate(undecided)
        takeNext()
        val module = firstGood() ?: return null
        val update = checkNotNull(memory.current)
        if (!putOnDisk(module.files, update.number)) {
            report(
                STORAGE,
                "cannot write the fonts of update ${numberOf(update)}, so the app runs as shipped",
            )
            return null
        }
        run.begin(update, if (update.number == tried) undecided else 0)
        // An update may only run if the next start is sure to know about it.
        if (!note(run.count(update))) {
            report(STORAGE, "cannot write to the folder for updates, so the app runs as shipped")
            return null
        }
        running = memory.current
        return module
    }

    /** Starts in other processes that are counted, but may still work. */
    private fun undecided() = if (processes.tries()) 0 else 1

    /**
     * The main thread has come through the start. Without a UI the process may end at any time now,
     * and that says nothing about the update.
     */
    fun survivedStart() {
        if (running == null || isOpened || isEnding) return
        change(run::takeBack)
        processes.decided()
    }

    /**
     * Only to [check]: another store runs in this process, and this one at the next start. Or the
     * phone was locked at the start.
     *
     * @return why it does not work
     */
    fun prepare(): UpdateEvent? {
        if (isReady) return null
        try {
            processes
                .oneAtATime(writes = false) {
                    when {
                        !processes.isSure -> UpdateEvent(STORAGE, LOCKED)
                        // these may be from a newer version of the app that has started since
                        wasLocked && !refresh() -> notOurs()
                        else -> null.also { memory = remembered() }
                    }
                }
                ?.let {
                    return it
                }
            seen = memory.newest
            isReady = true
            return null
        } catch (e: Unreadable) {
            return UpdateEvent(STORAGE, "cannot read ${e.message}")
        }
    }

    fun uiStarted() {
        if (running == null || isOpened) return
        isOpened = true
        change {
            if (run.isCounted(it)) it
            else {
                run.begin(it, undecided())
                run.count(it)
            }
        }
    }

    /** @return whether this is the first time that the update works */
    fun confirm(): Boolean {
        isConfirmed = true
        val update = running
        if (update == null || isEnding) return false
        isOpened = true
        // Others may have failed since this process has looked. If they have worked, this run still
        // says so itself: then they do not bring back what was before it.
        isConfirmLost =
            !change {
                if (it.worked && it.strikes == 0 && run.knows(it)) it else run.worked(it)
            }
        processes.decided()
        return !update.worked && running?.worked == true
    }

    /**
     * What this process has to say about its update. That is of no use any more if another process
     * has gone on to the next one, or back.
     *
     * @return false if it is not on the disk
     */
    private fun change(edit: (Current) -> Current): Boolean {
        var isKept = false
        inFolder {
            val update = memory.current?.takeIf { it.number == running?.number }
            isKept =
                if (update == null) true
                else {
                    val old = memory
                    val before = run.copy()
                    val new = edit(update)
                    memory = memory.copy(current = new)
                    (new == update || save()).also { isSaved ->
                        // as if nothing had happened, or it would count twice
                        if (isSaved) running = new
                        else {
                            memory = old
                            run = before
                        }
                    }
                }
        }
        return isKept
    }

    /** Does nothing if the files are not for this process now, or cannot be read. */
    private fun inFolder(action: () -> Unit) {
        try {
            processes.oneAtATime { if (processes.isSure && refresh()) action() }
        } catch (_: Unreadable) {
            // The phone is locked, and the next start knows no more than before. An app must not
            // crash because something could not be counted.
        }
    }

    /**
     * Reads what another process may have written.
     *
     * @return false if that is a newer version of the app, or one with other keys, while this one
     *   is still open. Its files are none of our business.
     */
    private fun refresh(): Boolean {
        val text = folder.read(MEMORY)?.decodeToString() ?: return true
        val now = Memory.parse(text) ?: return !Memory.isLater(text)
        if (now.build != build) return false
        memory = now
        return true
    }

    /** An exception that nobody has caught. */
    fun crashed(exception: Throwable) {
        val update = running ?: return
        isEnding = UNCAUGHT_ENDS_APP
        change {
            when {
                // also if the next start takes one away, because another process is still trying it
                !it.worked -> it.copy(strikes = LIMIT_NEW + 1)
                UNCAUGHT_ENDS_APP -> run.count(it)
                else -> it
            }
        }
        // elsewhere the app may go on, and still work
        if (isEnding || running?.worked == false) processes.decided()
        inFolder { reports.crash(numberOf(update), exception) }
    }

    fun signal(name: String) {
        if (!isReady) return
        var isName = true
        inFolder {
            // without it, the next start would think that all files are from another version
            if (folder.read(MEMORY) == null) save()
            isName = reports.signal(runningNumber, name)
        }
        if (!isName)
            tell(
                UpdateEvent(
                    WARNING,
                    "'$name' is no name for a signal: use a-z, 0-9 and -, at most 40 of them",
                )
            )
    }

    fun check(server: String, groups: Set<String>): UpdateEvent {
        val before = result
        var events = emptyList<UpdateEvent>()
        if (isConfirmLost) confirm()
        lockOn(checking)
        try {
            // A check that began before confirm() has told the server less than this one can.
            val worked = running?.worked
            result
                ?.takeIf { it !== before && it.groups == groups && it.worked == worked }
                ?.let {
                    return it.event
                }
            events = ask(server, groups)
            result = Result(groups, worked, events.last())
        } finally {
            lockOff(checking)
        }
        // The app may ask again in the middle of this.
        events.forEach(tell)
        return events.last()
    }

    /**
     * A failure on our worker must never count as a crash of the running update.
     *
     * @return what to tell, at the end the result
     */
    @Suppress("TooGenericExceptionCaught")
    private fun ask(server: String, groups: Set<String>): List<UpdateEvent> =
        try {
            prepare()?.let(::listOf)
                ?: run {
                    val event = fetch(server.trimEnd('/'), groups)
                    // An earlier check may have brought one. If a newer one could not be kept,
                    // nobody should restart for the older one.
                    val waiting =
                        if (event.kind == READY || event.kind == STORAGE) null else waiting()
                    listOfNotNull(
                        event.takeIf { waiting == null || it.kind != UP_TO_DATE },
                        waiting,
                    )
                }
        } catch (e: Unreadable) {
            listOf(UpdateEvent(STORAGE, "cannot read ${e.message}"))
        } catch (e: Throwable) {
            listOf(UpdateEvent(OFFLINE, "the check for updates failed: $e"))
        }

    /** The next start does something else than this one, and all that it needs is here. */
    private fun waiting(): UpdateEvent? =
        processes.oneAtATime(writes = false) {
            if (!refresh()) return@oneAtATime null
            val next = folder.read(NEXT)?.let(::orderOf) ?: 0
            val ended = ended()
            val current =
                memory.current
                    ?.let { if (isBad(it)) memory.previous else it.number }
                    ?.takeIf { it >= ended }
            val isOver = running?.let { it.number < ended } == true
            when {
                next > memory.newest && next >= ended ->
                    if (next > seen) ready(next) else notStored(next)
                // apart from an end, only another process can change what this one has found
                !isOver && memory.newest <= seen || current == running?.number -> null
                current != null -> ready(current)
                else -> UpdateEvent(READY, "the app runs as shipped from the next start on")
            }
        }

    private fun ready(order: Long): UpdateEvent {
        val number = TrustedKeys.numberOf(order)
        return UpdateEvent(READY, "update $number is used from the next start on", number)
    }

    private fun notStored(order: Long): UpdateEvent {
        val number = TrustedKeys.numberOf(order)
        return UpdateEvent(STORAGE, "this start could not store update $number", number)
    }

    private fun fetch(server: String, groups: Set<String>): UpdateEvent {
        if (!isPrivate(server))
            return UpdateEvent(WARNING, "updates need a server with https, not $server")
        // the check-in, too, is only about our own version of the app
        if (!processes.oneAtATime(writes = false) { refresh() }) return notOurs()
        val source = UpdateSource(host, ::checkIn, { inFolder { reports.arrived(it) } })
        val update =
            try {
                source.fetch(server, groups, folder.read(LATEST)?.decodeToString())
            } catch (e: NoAnswer) {
                return UpdateEvent(e.kind, e.message.orEmpty())
            } ?: return UpdateEvent(UP_TO_DATE, "there is no newer update")
        val event = take(update.body, update.piece)
        // A damaged one may be good the next time. One with a number is not damaged:
        // its key has ended, so it stays refused.
        val isRefusedForGood = event.kind == REFUSED && event.update != null
        if (event.kind == READY || event.kind == UP_TO_DATE || isRefusedForGood)
            inFolder {
                if (update.latest == null) folder.delete(LATEST)
                else folder.write(LATEST, update.latest.encodeToByteArray())
            }
        return event
    }

    private fun checkIn(groups: Set<String>): Reports.Sent = processes.oneAtATime {
        if (!processes.isSure) throw NoAnswer(LOCKED, kind = STORAGE)
        if (!refresh()) throw NoAnswer(notOurs().message, kind = WARNING)
        reports.checkIn(running, groups)
            ?: throw NoAnswer("cannot write to the folder for updates", kind = STORAGE)
    }

    private fun notOurs() =
        UpdateEvent(
            WARNING,
            "another version of the app has the updates now, so this one takes none until it starts again",
        )

    fun accept(update: ByteArray): UpdateEvent =
        try {
                prepare() ?: take(update)
            } catch (e: Unreadable) {
                UpdateEvent(STORAGE, "cannot read ${e.message}")
            }
            .also(tell)

    private fun take(update: ByteArray, piece: (String) -> ByteArray? = { null }): UpdateEvent {
        // Keep new pieces in memory until the whole index has verified and linked.
        val fresh = mutableMapOf<String, ByteArray>()
        val isEnd: Boolean
        try {
            val module =
                keys.open(update, host) { hash ->
                    val name = "$hash.part"
                    fresh[name]
                        ?: folder.read(name)?.takeIf { digest(it) == hash }
                        ?: piece(hash)?.also { bytes -> fresh[name] = bytes }
                }
            isEnd = module.isEmpty || SignedUpdate.of(update).isBack
        } catch (e: PatchError) {
            return UpdateEvent(REFUSED, "refused an update: ${e.message}")
        }
        return processes.oneAtATime { keep(update, fresh, isEnd) }
    }

    /**
     * For the next start, unless there is a newer one.
     *
     * @param isEnd what the app had before is not wanted any more
     */
    private fun keep(
        update: ByteArray,
        fresh: Map<String, ByteArray>,
        isEnd: Boolean,
    ): UpdateEvent {
        if (!refresh()) return notOurs()
        // The next check tries again.
        if (!processes.isSure) return UpdateEvent(STORAGE, LOCKED)
        val waiting = folder.read(NEXT)?.let(::orderOf) ?: 0
        val order = orderOf(update)
        val number = TrustedKeys.numberOf(order)
        // Not only old: nobody should sign with this key any more.
        if (
            TrustedKeys.placeOf(order) < TrustedKeys.placeOf(maxOf(memory.newest, waiting, ended()))
        )
            return UpdateEvent(
                REFUSED,
                "refused update $number: a later key has ended the one that signed it",
                number,
            )
        if (!end(order, isEnd, waiting))
            return UpdateEvent(STORAGE, "cannot write to the folder for updates", number)
        if (order == maxOf(waiting, memory.current?.number ?: 0))
            waiting()?.let {
                return it
            }
        if (order <= maxOf(memory.newest, waiting) || order < ended())
            return waiting()?.takeIf { isEnd }
                ?: UpdateEvent(
                    UP_TO_DATE,
                    "update $number is not newer than what the app knows",
                    number,
                )
        val isKept =
            (folder.read(MEMORY) != null || save()) &&
                fresh.all { (name, bytes) -> folder.write(name, bytes) } &&
                folder.write(NEXT, update)
        if (!isKept) {
            fresh.keys.forEach(folder::delete)
            return UpdateEvent(STORAGE, "cannot write to the folder for updates", number)
        }
        return ready(order)
    }

    private fun remembered(): Memory {
        val text = folder.read(MEMORY)?.decodeToString()
        val old = text?.let(Memory::parse)
        if (old?.build == build) return old
        // There were no updates yet, or only for another version of the app or with other keys, or
        // the file is damaged after a power failure. Whatever else is there is of no use.
        folder.keepOnly(setOf(Reports.ID, Processes.FILE))
        val new = Memory(build)
        // so that a process of the other version, which may still be open, does not begin anew
        if (old != null) folder.write(MEMORY, new.toString().encodeToByteArray())
        return new
    }

    private fun isBad(update: Current, undecided: Int = 0) =
        update.strikes - undecided >= if (update.worked) LIMIT_WORKED else LIMIT_NEW

    /** @param undecided see [undecided] */
    private fun giveUpOnBadUpdate(undecided: Int) {
        val update = memory.current ?: return
        if (!isBad(update, undecided)) return
        val number = numberOf(update)
        report(
            WENT_BACK,
            "went back from update $number, because the app did not run well with it",
            number,
        )
        reports.failed(number)
        goBack()
    }

    /** An old process may still run an update that the app comes back to. */
    private fun nextRound() = (memory.current?.round ?: 0) + 1

    /** To the update before the current one, which worked. */
    private fun goBack() {
        val previous =
            memory.previous?.let { Current(it, worked = true, strikes = 0, round = nextRound()) }
        memory = memory.copy(current = previous, previous = null)
        settle()
    }

    private fun ended() = folder.read(ENDED)?.decodeToString()?.toLongOrNull() ?: 0

    /**
     * Writes down what must not run any more, also if a newer update is here already.
     *
     * @return false if that is not on the disk
     */
    private fun end(order: Long, isEnd: Boolean, waiting: Long): Boolean {
        // The first update of a later key takes over when an earlier one is lost or stolen.
        val isOver =
            isEnd || TrustedKeys.placeOf(order) > TrustedKeys.placeOf(maxOf(memory.newest, waiting))
        return !isOver ||
            order <= ended() ||
            // without the memory, the next start would think that it is from another version
            (folder.read(MEMORY) != null || save()) &&
                folder.write(ENDED, "$order".encodeToByteArray())
    }

    private fun dropEnded() {
        val ended = ended()
        fun isOver(number: Long?) = number != null && number < ended
        if (isOver(memory.current?.number)) memory = memory.copy(current = null, previous = null)
        else if (isOver(memory.previous)) memory = memory.copy(previous = null)
    }

    private fun takeNext() {
        seen = memory.newest
        val next = folder.read(NEXT) ?: return
        val new = Current(orderOf(next), worked = false, strikes = 0, round = nextRound())
        seen = maxOf(memory.newest, new.number)
        if (new.number > memory.newest && new.number >= ended()) {
            // if the disk is full, it can stay where it is
            if (!folder.write(new.file, next))
                return report(STORAGE, "cannot store update ${numberOf(new)}", numberOf(new))
            val last = memory.current?.takeIf { it.worked }?.number ?: memory.previous
            memory = memory.copy(newest = new.number, current = new, previous = last)
        }
        // It was whole when it arrived, so it may come again.
        if (new.number == 0L) folder.delete(LATEST)
        if (settle()) {
            folder.delete(NEXT)
            // from now on the memory has nothing older
            if (ended() <= memory.newest) folder.delete(ENDED)
        }
    }

    /** The current update, or an earlier one if its file is damaged. Null for the shipped app. */
    private fun firstGood(): Module? {
        while (true) {
            val update = memory.current ?: return null
            try {
                val file = folder.read(update.file) ?: throw PatchError("its file is gone")
                val module = keys.open(file, host) { folder.read("$it.part") }
                if (!module.isEmpty) return module
                // `overdub withdraw`: what worked before is not wanted any more, either
                memory = memory.copy(current = null, previous = null)
                settle()
            } catch (e: PatchError) {
                report(
                    STORAGE,
                    "update ${numberOf(update)} is lost: ${e.message}",
                    numberOf(update),
                )
                // It was whole when it arrived, so it may come again.
                if (update.number == memory.newest) {
                    memory = memory.copy(newest = update.number - 1)
                    if (seen == update.number) seen = memory.newest
                    folder.delete(LATEST)
                }
                goBack()
            }
        }
    }

    /**
     * Android reads a font only from a file. That has to be there before the UI starts: a full disk
     * must not become an exception while the app draws, and the system may empty a cache folder.
     */
    private fun putOnDisk(files: List<ResourceFile>, number: Long): Boolean =
        files
            .filter { it.needsDisk }
            .withIndex()
            .all { (i, file) ->
                val name = "${fontsOf(number)}$i$FONT"
                file.place = folder.placeOf(name)
                // after a power failure it may be there, but empty
                folder.read(name)?.let(file::isSame) == true || folder.write(name, file.read())
            }

    private fun note(update: Current): Boolean {
        memory = memory.copy(current = update)
        return save()
    }

    private fun save() = folder.write(MEMORY, memory.toString().encodeToByteArray())

    /**
     * Writes down what has changed, and only then deletes the updates that nobody needs. With
     * another process around, that has time until a later start: Android reads a font when it is
     * drawn, and it may be one of an older update.
     */
    private fun settle(): Boolean {
        if (!save()) return false
        if (!isAlone) return true
        val updates = listOfNotNull(memory.current?.number, memory.previous)
        val fonts =
            folder.names().filter { name ->
                name.endsWith(FONT) && updates.any { name.startsWith(fontsOf(it)) }
            }
        val keep = updates.mapTo(mutableSetOf(), ::fileOf) + NEXT
        val pieces = mutableSetOf<String>()
        if (host.updateTarget != host.hostId)
            for (name in keep) {
                val file = folder.read(name) ?: continue
                try {
                    UniversalUpdate.of(SignedUpdate.of(file).payload)
                        ?.required(host) { folder.read("$it.part") }
                        ?.mapTo(pieces) {
                            "$it.part"
                        }
                } catch (_: PatchError) {
                    // firstGood will go back if the update is damaged.
                }
            }
        folder.keepOnly(
            keep + pieces + fonts + MEMORY + LATEST + ENDED + Processes.FILE + Reports.FILES
        )
        return true
    }

    /** Only for [start]. */
    private fun report(kind: UpdateEvent.Kind, text: String, number: Long? = null) {
        untold += UpdateEvent(kind, text, number)
    }

    /** 0 if it is damaged, which is older than every update. */
    private fun orderOf(update: ByteArray): Long =
        try {
            keys.orderOf(SignedUpdate.of(update))
        } catch (_: PatchError) {
            0
        }

    private fun numberOf(update: Current) = TrustedKeys.numberOf(update.number)

    private companion object {
        const val LOCKED = "another process of the app keeps the updates locked"
        const val MEMORY = "memory"
        const val NEXT = "next"
        const val LATEST = "latest"
        const val ENDED = "ended"
        const val FONT = ".font"

        /** Bad runs in a row, for an update that never worked. A crash counts as this many. */
        const val LIMIT_NEW = 2

        /** The same for one that has worked. It takes more, as the reason may be another one. */
        const val LIMIT_WORKED = 3
    }
}

/**
 * This run of the app, and what of it is in [Current.strikes]. Other processes may have added their
 * runs in the meantime, or have worked, which takes all of them away.
 */
private data class Run(
    /** Bad runs in a row before this one. */
    private var before: Int = 0,
    /** What a crash still has to add, as long as the memory is in the same [round]. */
    private var missing: Int = 1,
    private var round: Int = 0,
) {
    /** @param undecided runs in the memory that may still work */
    fun begin(update: Current, undecided: Int) {
        if (round != update.round) missing = 1
        before = maxOf(0, update.strikes - undecided)
        round = update.round
    }

    /** As one of the bad runs. More than once changes nothing. */
    fun count(update: Current): Current {
        if (round != update.round) missing = 1
        val counted = update.copy(strikes = update.strikes + missing)
        missing = 0
        round = update.round
        return counted
    }

    /** No other process has worked since. */
    fun knows(update: Current) = round == update.round

    /** It is one of the bad runs that the memory has now. */
    fun isCounted(update: Current) = knows(update) && missing == 0

    /** The opposite of [count]: until the UI starts, it is no run at all. */
    fun takeBack(update: Current): Current {
        if (!isCounted(update)) return update
        missing = 1
        return update.copy(strikes = maxOf(0, update.strikes - 1))
    }

    /** It is no bad run. If it still crashes later, it is one together with those before it. */
    fun worked(update: Current): Current {
        if (round != update.round) before = 0
        missing = 1 + before
        round = update.round + 1
        return update.copy(worked = true, strikes = 0, round = round)
    }
}

internal fun Folder.keepOnly(files: Set<String>) = names().filter { it !in files }.forEach(::delete)

private fun fileOf(number: Long) = "$number.ovd"

/** How the names of its fonts begin. */
private fun fontsOf(number: Long) = "$number-"

/**
 * What an app knows about its updates, one line of text.
 *
 * @property build the app that all of this is for, and its keys. All numbers in here are those of
 *   [TrustedKeys.orderOf], with the place of the key.
 * @property newest the highest number the app has ever used. Older updates are not taken any more.
 * @property previous the last update that worked before the current one
 */
internal data class Memory(
    val build: String,
    val newest: Long = 0,
    val current: Current? = null,
    val previous: Long? = null,
) {
    override fun toString(): String {
        val c = current?.run { "$number ${if (worked) "worked" else "new"} $strikes:$round" }
        return "$VERSION $build $newest ${c ?: "- - -"} ${previous ?: "-"} $END"
    }

    companion object {
        private const val VERSION = "1"

        /** Shows that the line is complete. */
        private const val END = "end"
        private const val PARTS = 8

        /** A later version of Overdub has written it, in a way that this one does not know. */
        fun isLater(text: String): Boolean =
            (text.substringBefore(' ').toIntOrNull() ?: 0) > VERSION.toInt()

        /** Null if this is not a whole line of [toString]. */
        fun parse(text: String): Memory? {
            val p = text.split(' ')
            if (p.size != PARTS || p.first() != VERSION || p.last() != END) return null
            val number = p[3].toLongOrNull()
            val counts = p[5].split(':').map { it.toIntOrNull() ?: 0 }
            return Memory(
                build = p[1],
                newest = p[2].toLongOrNull() ?: return null,
                current =
                    number?.let {
                        Current(it, p[4] == "worked", counts[0], counts.getOrElse(1) { 0 })
                    },
                previous = p[6].toLongOrNull(),
            )
        }
    }
}

/**
 * @property strikes bad runs in a row, together with this one until it has worked
 * @property round how often the update has worked, so that a process sees that another one has
 *   begun to count again
 */
internal data class Current(
    val number: Long,
    val worked: Boolean,
    val strikes: Int,
    val round: Int = 0,
) {
    val file
        get() = fileOf(number)
}
