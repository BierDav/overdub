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
 * - `next`: an update that arrived while the app was running. Only downloads write it.
 * - `latest`: what the server had to offer last, so that nothing is fetched twice.
 */
internal class UpdateStore(
    private val folder: Folder,
    private val publicKey: String,
    private val host: OverdubHost,
) {
    @Volatile private var memory = Memory(host.hostId)

    /** The files could be read, so [memory] is right. */
    @Volatile private var isReady = false

    /** The current update is installed in this process, not only stored. */
    @Volatile private var isRunning = false

    private var isOpened = false

    /** An exception is about to end the app, which may take a moment. */
    @Volatile private var isEnding = false

    /** Bad runs in a row before this one. */
    private var strikes = 0

    private val isDownloading = AtomicBoolean(false)

    @Volatile
    var problem: String? = null
        private set

    fun start(withUi: Boolean) {
        try {
            memory = remembered()
            isReady = true
            giveUpOnBadUpdate()
            takeNext()
            val module = firstGood() ?: return
            strikes = checkNotNull(memory.current).strikes
            isOpened = withUi
            // An update may only run if the next start is sure to know about it.
            if (!note(if (withUi) strikes + 1 else strikes))
                return report("cannot write to the folder for updates, so the app runs as shipped")
            isRunning = true
            onCrash(::crashed)
            Overdub.install(module)
        } catch (e: Unreadable) {
            // An iPhone keeps files locked until its owner has unlocked it once. Nothing is lost.
            isReady = false
            report("cannot read ${e.message}, so the app runs as shipped this time")
        }
    }

    fun opened() {
        if (!isRunning || isOpened) return
        isOpened = true
        // not less than a crash in the meantime has noted
        note(maxOf(strikes + 1, memory.current?.strikes ?: 0))
    }

    fun worked() {
        val update = memory.current
        if (!isRunning || isEnding || update == null) return
        if (update.worked && update.strikes == 0) return
        isOpened = true
        memory = memory.copy(current = Current(update.number, worked = true, strikes = 0))
        save()
    }

    /** An exception that nobody has caught. */
    fun crashed() {
        val update = memory.current
        if (!isRunning || update == null) return
        isEnding = UNCAUGHT_ENDS_APP
        if (!update.worked) note(LIMIT_NEW) else if (UNCAUGHT_ENDS_APP) note(strikes + 1)
    }

    fun download(server: String): Boolean {
        if (!isReady || !isDownloading.compareAndSet(expectedValue = false, newValue = true))
            return false
        return try {
            val directory = "${server.trimEnd('/')}/${host.hostId}"
            val name = overdubFetch("$directory/$LATEST")?.decodeToString()?.trim().orEmpty()
            // Whatever else a server says, such as the login page of a hotel, is no name.
            if (!NAME.matches(name) || folder.read(LATEST)?.decodeToString() == name) return false
            val answer = overdubFetch("$directory/$name")?.let(::check) ?: return false
            // A damaged one may be whole next time.
            if (answer != Answer.REFUSED) folder.write(LATEST, name.encodeToByteArray())
            answer == Answer.TAKEN
        } catch (_: Unreadable) {
            false
        } finally {
            isDownloading.store(false)
        }
    }

    fun accept(update: ByteArray): Boolean =
        try {
            isReady && check(update) == Answer.TAKEN
        } catch (_: Unreadable) {
            false
        }

    private enum class Answer {
        TAKEN,
        OLD,
        REFUSED,
    }

    private fun check(update: ByteArray): Answer {
        try {
            Overdub.open(update, publicKey, host)
        } catch (e: PatchError) {
            report("refused an update: ${e.message}")
            return Answer.REFUSED
        }
        val waiting = folder.read(NEXT)?.let(::numberOf) ?: 0
        if (numberOf(update) <= maxOf(memory.newest, waiting)) return Answer.OLD
        val isKept = (folder.read(MEMORY) != null || save()) && folder.write(NEXT, update)
        if (!isKept) report("cannot write to the folder for updates")
        return if (isKept) Answer.TAKEN else Answer.REFUSED
    }

    private fun remembered(): Memory {
        val text = folder.read(MEMORY)?.decodeToString()
        val old = text?.let(Memory::parse)
        if (old?.build == host.hostId) return old
        // There were no updates yet, or only for another version of the app, or the file is damaged
        // after a power failure. Whatever else is there is of no use.
        folder.keepOnly(emptySet())
        return Memory(host.hostId)
    }

    private fun giveUpOnBadUpdate() {
        val update = memory.current ?: return
        if (update.strikes < if (update.worked) LIMIT_WORKED else LIMIT_NEW) return
        report("went back from update ${update.number}, because the app did not run well with it")
        goBack()
    }

    /** To the update before the current one, which worked. */
    private fun goBack() {
        val previous = memory.previous?.let { Current(it, worked = true, strikes = 0) }
        memory = memory.copy(current = previous, previous = null)
        settle()
    }

    private fun takeNext() {
        val next = folder.read(NEXT) ?: return
        val new = Current(numberOf(next), worked = false, strikes = 0)
        if (new.number > memory.newest) {
            // if the disk is full, it can stay where it is
            if (!folder.write(new.file, next)) return
            val last = memory.current?.takeIf { it.worked }?.number ?: memory.previous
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
                val module = Overdub.open(file, publicKey, host)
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

    private fun note(strikes: Int): Boolean {
        memory = memory.copy(current = memory.current?.copy(strikes = strikes))
        return save()
    }

    private fun save() = folder.write(MEMORY, memory.toString().encodeToByteArray())

    /** Writes down what has changed, and only then deletes the updates that nobody needs. */
    private fun settle(): Boolean {
        if (!save()) return false
        val updates = listOfNotNull(memory.current?.number, memory.previous).map(::fileOf)
        folder.keepOnly(updates.toSet() + MEMORY + LATEST + NEXT)
        return true
    }

    private fun report(text: String) {
        problem = text
        println("[overdub] $text")
    }

    private fun numberOf(update: ByteArray): Long =
        try {
            SignedUpdate.of(update).number
        } catch (_: PatchError) {
            0
        }

    private companion object {
        const val MEMORY = "memory"
        const val NEXT = "next"
        const val LATEST = "latest"
        val NAME = Regex("[0-9a-f]{32}\\.ovd")

        /** Bad runs in a row, for an update that never worked. A crash counts as this many. */
        const val LIMIT_NEW = 2

        /** The same for one that has worked. It takes more, as the reason may be another one. */
        const val LIMIT_WORKED = 3
    }
}

internal fun Folder.keepOnly(files: Set<String>) = names().filter { it !in files }.forEach(::delete)

private fun fileOf(number: Long) = "$number.ovd"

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
        val c = current?.run { "$number ${if (worked) "worked" else "new"} $strikes" }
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
            return Memory(
                build = p[1],
                newest = p[2].toLongOrNull() ?: return null,
                current = number?.let { Current(it, p[4] == "worked", p[5].toIntOrNull() ?: 0) },
                previous = p[6].toLongOrNull(),
            )
        }
    }
}

/** @property strikes bad runs in a row, together with this one until it has worked */
internal data class Current(val number: Long, val worked: Boolean, val strikes: Int) {
    val file
        get() = fileOf(number)
}
