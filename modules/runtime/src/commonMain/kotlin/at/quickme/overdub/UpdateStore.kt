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

    private val reports = Reports(folder)

    @Volatile
    var problem: String? = null
        private set

    /** [problem] is about the last download, so it is over when the next one works. */
    @Volatile private var isPassing = false

    fun start(withUi: Boolean) {
        try {
            memory = remembered()
            isReady = true
            giveUpOnBadUpdate()
            takeNext()
            val module = firstGood() ?: return
            val update = checkNotNull(memory.current)
            if (!putOnDisk(module.files, update.number))
                return report(
                    "cannot write the fonts of update ${update.number}, so the app runs as shipped"
                )
            strikes = update.strikes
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
    fun crashed(exception: Throwable) {
        val update = memory.current
        if (!isRunning || update == null) return
        isEnding = UNCAUGHT_ENDS_APP
        if (!update.worked) note(LIMIT_NEW) else if (UNCAUGHT_ENDS_APP) note(strikes + 1)
        reports.crash(update.number, exception)
    }

    fun signal(name: String) {
        if (!isReady) return
        try {
            // without it, the next start would think that all files are from another version
            if (folder.read(MEMORY) == null) save()
            val update = memory.current?.number.takeIf { isRunning }
            if (!reports.signal(update, name))
                report("'$name' is no name for a signal: use a-z, 0-9 and -, at most 40 of them")
        } catch (_: Unreadable) {
            // The phone is locked. An app must not crash because something could not be counted.
        }
    }

    fun download(server: String, groups: Set<String> = emptySet()): Boolean {
        if (!isReady || !isDownloading.compareAndSet(expectedValue = false, newValue = true))
            return false
        return try {
            if (isPassing) problem = null
            fetch(server.trimEnd('/'), groups)
            // also one that an earlier download has brought
            (folder.read(NEXT)?.let(::numberOf) ?: 0) > memory.newest
        } catch (_: Unreadable) {
            false
        } finally {
            isDownloading.store(false)
        }
    }

    /** A prelinked static site can answer in one request. Other hosts serve the family index. */
    private fun exact(directory: String): Boolean {
        val key = digest(directory.encodeToByteArray()) + " "
        val saved = folder.read(LATEST)?.decodeToString()
        val tag = saved?.takeIf { it.startsWith(key) }?.removePrefix(key)
        val current = ask("$directory/current.ovd", tag = tag)
        when (current?.status) {
            Answer.NOT_FOUND -> return false
            Answer.UNCHANGED -> return true
            Answer.OK -> {
                if (check(current.body) == Answers.REFUSED) isPassing = true
                else
                    current.tag
                        ?.takeIf { it.none { c -> c == '\n' || c == '\r' } }
                        ?.let {
                            folder.write(LATEST, (key + it).encodeToByteArray())
                        } ?: folder.delete(LATEST)
            }
            else -> offline("no answer from the server", current)
        }
        return true
    }

    private fun fetch(server: String, groups: Set<String>) {
        val build = "$server/${host.hostId}"
        if (host.updateTarget != host.hostId && exact(build)) return
        var directory = "$server/${host.updateTarget}"
        val latest = ask("$directory/$LATEST")
        var name = latest?.text
        if (name == Reports.CHECK_IN) {
            directory = build
            name = checkIn("$directory/check-in", groups)
        } else if (latest == null || latest.status !in setOf(Answer.OK, Answer.NOT_FOUND))
            offline("no answer from the server", latest)
        if (name.isNullOrEmpty()) return
        // Whatever else a server says, such as the login page of a hotel, is no name.
        if (!NAME.matches(name)) return offline("the answer of the server is no update", null)
        if (folder.read(LATEST)?.decodeToString() == name) return
        val answer = ask("$directory/$name")
        if (answer?.status != Answer.OK)
            return offline("the update could not be downloaded", answer)
        // A damaged one may be whole next time.
        if (check(answer.body, directory) == Answers.REFUSED) isPassing = true
        else folder.write(LATEST, name.encodeToByteArray())
    }

    /** The server answers with the name of the update for this installation, if there is one. */
    private fun checkIn(address: String, groups: Set<String>): String? {
        val current = memory.current?.takeIf { isRunning }
        val sent = reports.checkIn(current, groups) ?: return null
        val answer = ask(address, sent.text.encodeToByteArray())
        val name = answer?.text
        if (name == null) offline("the server did not take the check-in", answer)
        // a login page is no receipt, and what the app has to tell must not get lost
        else if (name.isEmpty() || NAME.matches(name)) reports.arrived(sent)
        return name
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

    private fun check(update: ByteArray, directory: String? = null): Answers {
        // Keep new pieces in memory until the whole index has verified and linked.
        val fresh = mutableMapOf<String, ByteArray>()
        try {
            Overdub.open(update, publicKey, host) { hash ->
                val name = "$hash.part"
                fresh[name]
                    ?: folder.read(name)?.takeIf { digest(it) == hash }
                    ?: directory?.let {
                        val path =
                            if (hash == host.inventoryHash)
                                "${it.substringBeforeLast('/')}/${host.hostId}/inventory"
                            else "$it/$name"
                        ask(path)
                            ?.takeIf { response -> response.status == Answer.OK }
                            ?.body
                            ?.also { bytes -> fresh[name] = bytes }
                    }
            }
        } catch (e: PatchError) {
            report("refused an update: ${e.message}")
            return Answers.REFUSED
        }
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
        folder.keepOnly(setOf(Reports.ID))
        return Memory(host.hostId)
    }

    private fun giveUpOnBadUpdate() {
        val update = memory.current ?: return
        if (update.strikes < if (update.worked) LIMIT_WORKED else LIMIT_NEW) return
        report("went back from update ${update.number}, because the app did not run well with it")
        reports.failed(update.number)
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

    private fun note(strikes: Int): Boolean {
        memory = memory.copy(current = memory.current?.copy(strikes = strikes))
        return save()
    }

    private fun save() = folder.write(MEMORY, memory.toString().encodeToByteArray())

    /** Writes down what has changed, and only then deletes the updates that nobody needs. */
    private fun settle(): Boolean {
        if (!save()) return false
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
        folder.keepOnly(keep + pieces + fonts + MEMORY + LATEST + Reports.FILES)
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
        val NAME = Regex("[0-9a-f]{32}\\.ovd")

        /** Bad runs in a row, for an update that never worked. A crash counts as this many. */
        const val LIMIT_NEW = 2

        /** The same for one that has worked. It takes more, as the reason may be another one. */
        const val LIMIT_WORKED = 3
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
