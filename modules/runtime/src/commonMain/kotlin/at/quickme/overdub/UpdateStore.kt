@file:OptIn(ExperimentalAtomicApi::class)

package at.quickme.overdub

import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What [Updates] does, for one start of the app.
 *
 * The files in the [folder]:
 * - `memory`: what the app knows about its updates, see [Memory]. It is there before all others.
 * - `<number>.ovd`: the current update, and the last one before it that worked.
 * - `<number>-<index>.font`: a font of this update, only on Android, see [putOnDisk].
 * - `next`: an update that arrived while the app was running. Only downloads write it.
 * - `<sha256>.part`: verified pieces of universal updates, shared by current, previous and next.
 * - `latest`: what the server had to offer last, so that nothing is fetched twice.
 * - `id`, `failed`, `crash`, `signals`: only for a deployment server, see [Reports].
 * - `lock`: empty, see [Processes]. Another process may have changed any of the others.
 */
internal class UpdateStore(
    private val folder: Folder,
    private val publicKey: String,
    private val host: OverdubHost,
) {
    @Volatile private var memory = Memory(host.hostId)

    /** The files could be read, so [memory] is what they said last. */
    @Volatile private var isReady = false

    /** The update in this process. The current one may be newer, if another process took it. */
    @Volatile private var running: Current? = null

    private var isOpened = false

    /** An exception is about to end the app, which may take a moment. */
    @Volatile private var isEnding = false

    private val run = Run()

    private val isDownloading = AtomicBoolean(false)

    private val processes = folder.processes
    private val reports = Reports(folder)

    /** No other process needs the files of an older update. */
    private var isAlone = true

    @Volatile
    var problem: String? = null
        private set

    /** An earlier start has already taken it. */
    val hasUpdate: Boolean
        get() = memory.current != null

    /** [problem] is about the last download, so it is over when the next one works. */
    @Volatile private var isPassing = false

    fun start(withUi: Boolean) {
        try {
            val module =
                processes.oneAtATime(writes = false) {
                    try {
                        choose(withUi && !IS_SIDE_PROCESS)
                    } finally {
                        // before another start can look, as this one has not been counted
                        if (running == null || !isOpened) processes.decided()
                    }
                } ?: return
            onCrash(::crashed)
            Overdub.install(module)
        } catch (e: Unreadable) {
            // An iPhone keeps files locked until its owner has unlocked it once. Nothing is lost.
            isReady = false
            report("cannot read ${e.message}, so the app runs as shipped this time")
        }
    }

    /** The update for this process, null for the shipped app. */
    private fun choose(withUi: Boolean): Module? {
        memory = remembered()
        isReady = true
        isAlone = processes.enter()
        val tried = memory.current?.number
        val undecided = if (processes.tries()) 0 else 1
        giveUpOnBadUpdate(undecided)
        takeNext()
        val module = firstGood() ?: return null
        val update = checkNotNull(memory.current)
        if (!putOnDisk(module.files, update.number)) {
            report("cannot write the fonts of update ${update.number}, so the app runs as shipped")
            return null
        }
        isOpened = withUi
        run.begin(update, if (update.number == tried) undecided else 0)
        // An update may only run if the next start is sure to know about it.
        if (!note(if (withUi) run.count(update) else update)) {
            report("cannot write to the folder for updates, so the app runs as shipped")
            return null
        }
        running = memory.current
        return module
    }

    /** Only to [download]: another store runs in this process, and this one at the next start. */
    fun prepare() {
        try {
            memory = processes.oneAtATime(writes = false) { remembered() }
            isReady = true
        } catch (e: Unreadable) {
            report("cannot read ${e.message}")
        }
    }

    fun opened() {
        if (running == null || isOpened) return
        isOpened = true
        change {
            run.begin(it, undecided = if (processes.tries()) 0 else 1)
            run.count(it)
        }
    }

    fun worked() {
        val update = running
        if (update == null || isEnding) return
        isOpened = true
        // others may have failed since this process has looked
        change { if (it.worked && it.strikes == 0) it else run.worked(it) }
        processes.decided()
    }

    /**
     * What this process has to say about its update. That is of no use any more if another process
     * has gone on to the next one, or back.
     */
    private fun change(edit: (Current) -> Current) = inFolder {
        val update = memory.current?.takeIf { it.number == running?.number }
        if (update != null) {
            val new = edit(update)
            running = new
            memory = memory.copy(current = new)
            if (new != update) save()
        }
    }

    /** Does nothing if the files are not for this process any more, or cannot be read. */
    private fun inFolder(action: () -> Unit) {
        try {
            processes.oneAtATime { if (refresh()) action() }
        } catch (_: Unreadable) {
            // The phone is locked, and the next start knows no more than before. An app must not
            // crash because something could not be counted.
        }
    }

    /**
     * Reads what another process may have written.
     *
     * @return false if that is a newer version of the app, while this one is still open. Its files
     *   are none of our business.
     */
    private fun refresh(): Boolean {
        val now = folder.read(MEMORY)?.decodeToString()?.let(Memory::parse) ?: return true
        if (now.build != host.hostId) return false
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
        inFolder { reports.crash(update.number, exception) }
    }

    fun signal(name: String) {
        if (!isReady) return
        inFolder {
            // without it, the next start would think that all files are from another version
            if (folder.read(MEMORY) == null) save()
            if (!reports.signal(running?.number, name))
                report("'$name' is no name for a signal: use a-z, 0-9 and -, at most 40 of them")
        }
    }

    /** A failure on our worker must never count as a crash of the running update. */
    fun checkForUpdates(server: String, groups: Set<String>) {
        try {
            download(server, groups)
        } catch (e: Throwable) {
            offline("update check failed: ${e.message}", null)
        }
    }

    fun download(server: String, groups: Set<String> = emptySet()): Boolean {
        if (!isReady || !isDownloading.compareAndSet(expectedValue = false, newValue = true))
            return false
        return try {
            // the check-in, too, is only about our own version of the app
            if (!processes.oneAtATime(writes = false) { refresh() }) return false
            if (isPassing) problem = null
            fetch(server.trimEnd('/'), groups)
            processes.oneAtATime(writes = false) {
                // also one that an earlier download has brought
                refresh() && (folder.read(NEXT)?.let(::numberOf) ?: 0) > memory.newest
            }
        } catch (_: Unreadable) {
            false
        } finally {
            isDownloading.store(false)
        }
    }

    private fun fetch(server: String, groups: Set<String>) {
        val source = UpdateSource(host, ::checkIn, { inFolder { reports.arrived(it) } }, ::offline)
        val update = source.fetch(server, groups, folder.read(LATEST)?.decodeToString()) ?: return
        if (check(update.body, update.piece) == Answers.REFUSED) isPassing = true
        else
            inFolder {
                if (update.latest == null) folder.delete(LATEST)
                else folder.write(LATEST, update.latest.encodeToByteArray())
            }
    }

    /** Null if the files are those of a newer version of the app by now. */
    private fun checkIn(groups: Set<String>): Reports.Sent? = processes.oneAtATime {
        if (refresh()) reports.checkIn(running, groups) else null
    }

    fun accept(update: ByteArray): Boolean =
        try {
            isReady && check(update) == Answers.TAKEN
        } catch (_: Unreadable) {
            false
        }

    private enum class Answers {
        TAKEN,
        OLD,
        REFUSED,
    }

    private fun check(update: ByteArray, piece: (String) -> ByteArray? = { null }): Answers {
        // Keep new pieces in memory until the whole index has verified and linked.
        val fresh = mutableMapOf<String, ByteArray>()
        try {
            Overdub.open(update, publicKey, host) { hash ->
                val name = "$hash.part"
                fresh[name]
                    ?: folder.read(name)?.takeIf { digest(it) == hash }
                    ?: piece(hash)?.also { bytes -> fresh[name] = bytes }
            }
        } catch (e: PatchError) {
            report("refused an update: ${e.message}")
            return Answers.REFUSED
        }
        return processes.oneAtATime { keep(update, fresh) }
    }

    /** For the next start, together with the pieces that it needs. */
    private fun keep(update: ByteArray, fresh: Map<String, ByteArray>): Answers {
        if (!refresh()) return Answers.OLD
        val waiting = folder.read(NEXT)?.let(::numberOf) ?: 0
        if (numberOf(update) <= maxOf(memory.newest, waiting)) return Answers.OLD
        val isKept =
            (folder.read(MEMORY) != null || save()) &&
                fresh.all { (name, bytes) -> folder.write(name, bytes) } &&
                folder.write(NEXT, update)
        if (!isKept) {
            fresh.keys.forEach(folder::delete)
            report("cannot write to the folder for updates")
        }
        return if (isKept) Answers.TAKEN else Answers.REFUSED
    }

    private fun remembered(): Memory {
        val text = folder.read(MEMORY)?.decodeToString()
        val old = text?.let(Memory::parse)
        if (old?.build == host.hostId) return old
        // There were no updates yet, or only for another version of the app, or the file is damaged
        // after a power failure. Whatever else is there is of no use.
        folder.keepOnly(setOf(Reports.ID, Processes.FILE))
        return Memory(host.hostId)
    }

    /** @param undecided starts in other processes that have been counted, but may still work */
    private fun giveUpOnBadUpdate(undecided: Int) {
        val update = memory.current ?: return
        if (update.strikes - undecided < if (update.worked) LIMIT_WORKED else LIMIT_NEW) return
        report("went back from update ${update.number}, because the app did not run well with it")
        reports.failed(update.number)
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

    private fun takeNext() {
        val next = folder.read(NEXT) ?: return
        val new = Current(numberOf(next), worked = false, strikes = 0, round = nextRound())
        if (new.number > memory.newest) {
            // if the disk is full, it can stay where it is
            if (!folder.write(new.file, next)) return
            val isBack = SignedUpdate.of(next).isBack
            val last =
                if (isBack) null
                else memory.current?.takeIf { it.worked }?.number ?: memory.previous
            memory = memory.copy(newest = new.number, current = new, previous = last)
        }
        // It was whole when it arrived, so it may come again.
        if (new.number == 0L) folder.delete(LATEST)
        if (settle()) folder.delete(NEXT)
    }

    /** The current update, or an earlier one if its file is damaged. Null for the shipped app. */
    private fun firstGood(): Module? {
        while (true) {
            val update = memory.current ?: return null
            try {
                val file = folder.read(update.file) ?: throw PatchError("its file is gone")
                val module = Overdub.open(file, publicKey, host) { folder.read("$it.part") }
                if (!module.isEmpty) return module
                // `overdub withdraw`: what worked before is not wanted any more, either
                memory = memory.copy(current = null, previous = null)
                settle()
            } catch (e: PatchError) {
                report("update ${update.number} is lost: ${e.message}")
                // It was whole when it arrived, so it may come again.
                if (update.number == memory.newest) {
                    memory = memory.copy(newest = update.number - 1)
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
        folder.keepOnly(keep + pieces + fonts + MEMORY + LATEST + Processes.FILE + Reports.FILES)
        return true
    }

    private fun report(text: String) {
        problem = text
        isPassing = false
        println("[overdub] $text")
    }

    /** Less important than why the app went back, which only this start knows. */
    private fun offline(text: String, answer: Answer?) {
        if (problem != null) return
        report(text + answer?.run { ": $status" }.orEmpty())
        isPassing = true
    }

    private fun numberOf(update: ByteArray): Long =
        try {
            SignedUpdate.of(update).order
        } catch (_: PatchError) {
            0
        }

    private companion object {
        const val MEMORY = "memory"
        const val NEXT = "next"
        const val LATEST = "latest"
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
private class Run {
    /** Bad runs in a row before this one. */
    private var before = 0

    /** What a crash still has to add, as long as the memory is in the same [round]. */
    private var missing = 1
    private var round = 0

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

    /** It is no bad run. If it still crashes later, it is one together with those before it. */
    fun worked(update: Current): Current {
        missing = 1 + if (round == update.round) before else 0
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
 * @property build the app that all of this is for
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
