package at.quickme.overdub.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.NoOpCliktCommand
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import java.io.File
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readText

internal fun key(terminal: () -> Terminal): CliktCommand =
    Key()
        .subcommands(SaveKey(terminal), CheckKey(terminal), RestoreKey(terminal), NextKey(terminal))

private class Key : NoOpCliktCommand(name = "key") {
    override fun help(context: Context) =
        "Keeps the signing keys safe: encrypted in one file, each with a recovery code of its own."
}

/** How many codes there are, and which key each of them opens, is decided only here. */
private fun codesFor(places: Set<Int>): Map<Int, RecoveryCode> = places.associateWith {
    RecoveryCode.make()
}

internal fun nameOf(place: Int) =
    if (place == KeyFile.FIRST) "the key that signs every update" else "the backup key"

/**
 * Encrypts the [keys] into the [file] and proves that the codes open it, also as it comes back from
 * the [server]. If anything goes wrong, there is no file, and nobody relies on it.
 *
 * @param terminal null if all codes go into [stores]
 */
internal fun keep(
    keys: Map<Int, SigningKey>,
    file: Path,
    terminal: Terminal?,
    server: DeploymentServer? = null,
    stores: Map<Int, CodeStore> = emptyMap(),
) {
    // A token without the right is better found before a store has a code that opens nothing.
    if (stores.isNotEmpty()) server?.keys()
    stores.values.forEach { it.mustBeEmpty() }
    val codes = codesFor(keys.keys)
    val sealed = "${KeyFile.seal(keys.mapValues { (place, key) -> key to codes.getValue(place) })}"
    val typed = terminal?.let { typed(codes, codes - stores.keys, file, it) }.orEmpty()
    unlessInterrupted(stores) {
        val kept = typed + putAway(codes, stores)
        try {
            writePrivately(file, sealed)
        } catch (_: IOException) {
            val places = mayBeIn(stores)
            fail((listOf("$file cannot be written.", NOTHING) + places).joinToString("\n"))
        }
        proveAll(kept, sealed, file, server, stores)
    }
}

/** With Ctrl+C, somebody should still hear where the codes are. */
private fun unlessInterrupted(stores: Map<Int, CodeStore>, action: () -> Unit) {
    val say = Thread {
        mayBeIn(stores).forEach(System.err::println)
        System.err.println("Keep the codes if the file or the copy on the server is there.")
    }
    val system = Runtime.getRuntime()
    system.addShutdownHook(say)
    try {
        action()
    } finally {
        try {
            system.removeShutdownHook(say)
        } catch (_: IllegalStateException) {
            // It is running already.
        }
    }
}

/** Whatever goes wrong now, the codes are somewhere, and somebody has to hear where. */
private fun proveAll(
    kept: Map<Int, RecoveryCode>,
    sealed: String,
    file: Path,
    server: DeploymentServer?,
    stores: Map<Int, CodeStore>,
) {
    var isDone = false
    try {
        prove(kept, file.readText(), "$file")
        if (server != null) {
            server.keepKeys(sealed)
            prove(kept, server.keys(), "The copy on the server")
        }
        isDone = true
    } catch (e: Exception) {
        // Only the kind of another problem: its text could have the token in it.
        val problem =
            (e as? PrintMessage)?.message ?: "Something went wrong: ${e::class.simpleName}."
        val advice =
            if (server == null) "Nothing was kept, so these codes open nothing. Throw them away."
            else
                "Your keys are not safe yet. The server may have the file all the same, so keep these codes until this has worked once. If the server takes no more copies, do it without --server and add the file in the console."
        fail((listOf(problem, advice) + stores.map(::isIn)).joinToString("\n"))
    } finally {
        if (!isDone) file.deleteIfExists()
    }
}

/** The [codes] as they come back from their [stores]. */
private fun putAway(
    codes: Map<Int, RecoveryCode>,
    stores: Map<Int, CodeStore>,
): Map<Int, RecoveryCode> {
    val tried = mutableMapOf<Int, CodeStore>()
    try {
        for ((place, store) in stores) {
            tried[place] = store
            store.put(codes.getValue(place))
        }
        // Only now: the second one could have taken the place of the first.
        return stores.mapValues { (place, store) ->
            val code = store.read()
            if (code.text != codes.getValue(place).text)
                fail("The code of ${nameOf(place)} did not come back from its store, but another.")
            code
        }
    } catch (e: PrintMessage) {
        fail((listOf(e.message, NOTHING) + mayBeIn(tried)).joinToString("\n"))
    }
}

private const val NOTHING = "Nothing was kept, so the codes of this try open nothing."

private fun mayBeIn(stores: Map<Int, CodeStore>) = stores.map { (place, store) ->
    "The code of ${nameOf(place)} may be where ${store.option} puts it. Use another name for it next time."
}

private fun isIn(store: Map.Entry<Int, CodeStore>) =
    "The code of ${nameOf(store.key)} is where ${store.value.option} has put it. It was read back from there."

private fun prove(codes: Map<Int, RecoveryCode>, text: String, where: String) {
    val copies = KeyFile.readAll(text)
    for ((place, code) in codes) if (copies.none { it.open(place, code)?.isOtherIntact == true })
        fail("$where did not open with the code of ${nameOf(place)}. Do not rely on it.")
}

/** For the end of a command that has kept keys. */
internal fun whereKept(
    file: Path,
    server: String?,
    places: Set<Int>,
    stores: Map<Int, CodeStore>,
): String {
    val copy =
        if (server == null)
            "Keep a copy of $file in another place, for example with your backups. This computer alone is not enough."
        else
            "The server has the same file, so it is in every backup of its database. You need a sign-in to its console that works without this computer, or a copy of $file in another place."
    if (stores.isEmpty()) return copy
    val risk =
        "Whoever controls this computer while both stores are open can get both codes, and with them both keys."
            .takeIf { stores.size > 1 }
    val checks =
        places.sorted().joinToString(" and ") {
            if (it == KeyFile.BACKUP) "`overdub key check --backup-key`" else "`overdub key check`"
        }
    val proof =
        "A store that exists only on this computer is lost with it. Before the store release, try $file on another computer you trust with $checks."
    return (listOf(copy) + stores.map(::isIn) + listOfNotNull(risk, proof, ifLost(places.size)))
        .joinToString("\n")
}

private fun ifLost(codes: Int) =
    "If you lose this computer and ${if (codes > 1) "both codes" else "the code"}, nobody can ever update the installed apps again."

/** Those of the [codes] that somebody keeps [byHand], as they have typed them. */
private fun typed(
    codes: Map<Int, RecoveryCode>,
    byHand: Map<Int, RecoveryCode>,
    file: Path,
    terminal: Terminal,
): Map<Int, RecoveryCode> {
    val shown = codesText(byHand, codes.size, file)
    terminal.show(shown)
    return byHand.mapValues { (place, code) -> typed(place, code, shown, terminal) }
}

/** The [code] as somebody has typed it from where they keep it. */
private fun typed(place: Int, code: RecoveryCode, shown: String, terminal: Terminal): RecoveryCode {
    var question = "Type the code of ${nameOf(place)}, from where you keep it now."
    while (true) {
        val answer = terminal.ask(question) ?: fail("Nothing was kept: nobody typed the codes.")
        val read = RecoveryCode.read(answer)
        if (read?.text == code.text) return read
        if (answer.isBlank()) terminal.show(shown)
        question =
            "That is not the code of ${nameOf(place)}. Type it again, or press Enter to see the codes once more."
    }
}

private fun codesText(codes: Map<Int, RecoveryCode>, all: Int, file: Path) = buildString {
    appendLine("Keep these codes now. Nobody can show them to you again.")
    for ((place, code) in codes) {
        appendLine()
        appendLine(
            if (place == KeyFile.FIRST)
                "The key that signs every update. Into your password manager:"
            else "The backup key, for the day when the first one is lost or stolen. On paper:"
        )
        appendLine()
        appendLine("    ${code.text}")
    }
    appendLine()
    appendLine(ifLost(all))
    appendLine("A code opens only $file, so you also need that file or a copy of it.")
    append("Type a code only into the overdub command, never into a web page.")
}

internal fun publicKeysLine(keys: Map<Int, SigningKey>) =
    keys.toSortedMap().values.joinToString(prefix = "publicKeys = listOf(", postfix = ")") {
        "\"${it.publicKey}\""
    }

/** Nothing is lost if this does not work: the key can be made or opened again. */
internal fun writeOrFail(file: Path, text: String) =
    try {
        writePrivately(file, text)
    } catch (_: IOException) {
        fail("$file cannot be written. Does its folder exist?")
    }

private fun fail(text: String): Nothing = throw PrintMessage(text, 1, true)

/** Which keys the apps trust, as far as this project knows. */
private class Trusted(private val project: File) {
    private val kept = ReleaseKeys(project)
    private val releases = kept.trusted
    private val buildFiles = BuildFileKeys(project)
    private val configured by lazy {
        buildFiles.found
            .flatMap { it.lists }
            .ifEmpty { listOf(buildFiles.any) }
            .filter { it.isNotEmpty() }
    }

    /** @property note what the user should know about where this comes from */
    class Place(val place: Int, val note: String?)

    /** Null if nothing is known here. */
    fun placeOf(key: String): Place? {
        val known = releases.ifEmpty { configured }
        if (known.isEmpty()) return null
        val places = known.map { it.indexOf(key) }.filter { it >= 0 }
        val where = if (releases.isEmpty()) "the build file" else "a release in overdub/"
        if (places.isEmpty()) {
            configured
                .find { key in it }
                ?.let {
                    return Place(placeIn(it, key), NOT_IN_RELEASE)
                }
            fail("$key is not a key of $where, so it would update no app.")
        }
        // after an emergency, the backup key is the first one of the next release
        val place = if (0 in places) KeyFile.FIRST else KeyFile.BACKUP
        return Place(place, NOT_CHECKED.takeIf { releases.isEmpty() })
    }

    /** The two keys of one app, in the order of a release that has both. */
    fun order(keys: List<SigningKey>): List<SigningKey>? =
        (releases + configured)
            .find { release -> keys.all { it.publicKey in release } }
            ?.let { release -> keys.sortedBy { release.indexOf(it.publicKey) } }

    /** Those that the apps, or the next ones, trust after this one. They can end it. */
    fun backupsOf(key: SigningKey): Set<String> =
        (releases + configured)
            .mapNotNull { keys -> keys.dropWhile { it != key.publicKey }.getOrNull(1) }
            .toSet()

    private fun placeIn(keys: List<String>, key: String) =
        if (keys.indexOf(key) == 0) KeyFile.FIRST else KeyFile.BACKUP

    /** Whether it is known that these apps do not take it. */
    fun isWrong(key: String) =
        releases.isNotEmpty() && releases.none { key in it } && configured.none { key in it }

    /** The releases that take nothing of [keys]. Maybe a trial of long ago, maybe a mistake. */
    fun releasesWithout(keys: List<String>): List<String> =
        kept.recorded
            .filterValues { trusted -> trusted.isNotEmpty() && keys.none { it in trusted } }
            .keys
            .map { it.relativeTo(project).invariantSeparatorsPath }

    enum class Difference {
        WRONG,
        ROTATION,
        UNKNOWN,
    }

    /** A matching build file identifies the app in a project that contains several. */
    fun newest(
        next: Next,
        last: String,
        matches: (List<String>) -> Boolean,
    ): Pair<Difference, Map<String, List<String>>> {
        val modules = (next as? Next.Same)?.files?.associateBy { File(project, it.path).parentFile }
        val newest = kept.newest
        val local = newest.filterKeys { modules == null || it.parentFile.parentFile in modules }
        val candidates = local.ifEmpty { newest }
        val different = candidates.filterValues { !matches(it) }
        val reason =
            when {
                local.isEmpty() || different.size < candidates.size -> Difference.UNKNOWN
                next == Next.Unknown &&
                    different.all { (folder, keys) ->
                        keys.isEmpty() &&
                            kept.recorded.none { (old, list) ->
                                old.parentFile == folder.parentFile && list.isNotEmpty()
                            }
                    } -> Difference.UNKNOWN
                // After key next, the signer before the new backup must be known to this app.
                modules != null &&
                    releases.none { last in it } &&
                    different.all { (folder, keys) ->
                        modules.getValue(folder.parentFile.parentFile).lists.any { list ->
                            matches(list) && list.getOrNull(list.indexOf(last) - 1) in keys
                        }
                    } -> Difference.ROTATION
                else -> Difference.WRONG
            }
        return reason to
            different.mapKeys { (folder, _) ->
                folder.relativeTo(project).invariantSeparatorsPath + "/keys"
            }
    }

    /**
     * Compares with what the next store release will trust. Nobody can change that later.
     *
     * @param isRight whether a list in a build file is what it should be
     */
    fun next(isRight: (List<String>) -> Boolean): Next {
        val found = buildFiles.found
        val others = found.filter { file -> file.lists.any { !isRight(it) } }
        val good = found.filter { file -> file.lists.any(isRight) }
        return when {
            good.isNotEmpty() -> Next.Same(good, others.map { it.path })
            others.isEmpty() -> Next.Unknown
            else -> Next.Other(others)
        }
    }

    sealed interface Next {
        class Same(val files: List<BuildFileKeys.Found>, val others: List<String>) : Next

        class Other(val files: List<BuildFileKeys.Found>) : Next

        /** No build file says it in a way that can be read here. */
        data object Unknown : Next
    }

    /** For a key that a file has. A wrong one is better found today. */
    fun say(key: String): String =
        when {
            releases.any { key in it } -> "A release in overdub/ trusts it."
            isWrong(key) -> "No release in overdub/ trusts it, so it is not the key of these apps."
            configured.any { key in it } -> NOT_CHECKED
            configured.isNotEmpty() -> "It is not in the build file, and there is no release here."
            else ->
                "Nothing here says whether the installed apps trust it. Run this in the project."
        }

    private companion object {
        const val NOT_CHECKED =
            "It is in the build file. That was not checked against the installed app."
        const val NOT_IN_RELEASE = "It is in the build file, but in no release yet."
    }
}

/** For commands that work with `overdub.keys`. */
private abstract class KeyCommand(name: String) : CliktCommand(name = name) {
    protected val file by
        option(help = "the file with the encrypted keys").path().default(Path.of("overdub.keys"))
    protected val project by
        option(help = "folder of the Gradle project, which knows the keys of every release")
            .path(mustExist = true, canBeFile = false)
            .default(Path.of("."))
    protected val trusted by lazy { Trusted(project.toFile().canonicalFile) }

    protected val server by
        option(help = "also on a deployment server, such as https://overdub.example.com/shop")

    protected fun mustBeNew(file: Path, option: String) {
        if (file.exists()) throw UsageError("$file exists. Move it away, or pass $option.")
    }
}

private class SaveKey(private val terminal: () -> Terminal) : KeyCommand("save") {
    override fun help(context: Context) =
        "Keeps keys that you have in overdub.keys, encrypted. The files stay where they are. With - it reads one key from standard input."

    private val keys by argument(help = "the private keys, or -").path().multiple(required = true)
    private val codes by CodeStores()

    override fun run() {
        mustBeNew(file, "--file")
        val read = keys.map(::read)
        if (read.size > 2 || read.distinctBy { it.publicKey }.size < read.size)
            throw UsageError("Pass one key, or the one that signs and the backup key.")
        val placed = if (read.size == 1) mapOf(placeOf(read.single())) else inOrder(read)
        val stores = codes.of(placed.keys)
        val terminal = if (stores.keys == placed.keys) null else terminal()
        keep(placed, file, terminal, server?.let(::DeploymentServer), stores)
        echo("$file has ${placed.keys.joinToString(" and ", transform = ::nameOf)}, encrypted.")
        echo("The codes open it, that was tried just now.")
        echo(whereKept(file, server, placed.keys, stores))
        if (KeyFile.BACKUP in placed)
            echo("The backup key is still in plain text where you had it. Delete that.")
        else if (trusted.backupsOf(placed.values.single()).isNotEmpty())
            echo(
                "The backup key of this app is not in it. Keep the older file that has it, and its code: nothing else can end this key if it is stolen."
            )
        else
            echo(
                "This app has no backup key. The next store release should have one: `overdub key next`."
            )
    }

    private fun read(file: Path): SigningKey {
        if ("$file" != "-") {
            if (!file.exists()) throw UsageError("$file does not exist.")
            return SigningKey.read(file)
        }
        val text = System.`in`.readBytes().decodeToString().trim()
        // `security` on a Mac prints a text of several lines like that
        val isHex = text.isNotEmpty() && text.length % 2 == 0 && text.all { it in HEX }
        return SigningKey.parse(
            if (isHex) text.hexToByteArray().decodeToString() else text,
            "What came from standard input",
        )
    }

    private fun placeOf(key: SigningKey): Pair<Int, SigningKey> {
        val place = trusted.placeOf(key.publicKey)
        if (place == null) echo(trusted.say(key.publicKey), err = true)
        else place.note?.let { echo(it, err = true) }
        return (place?.place ?: KeyFile.FIRST) to key
    }

    private fun inOrder(keys: List<SigningKey>): Map<Int, SigningKey> {
        // stops if one of them belongs to another app
        val places = keys.map(::placeOf)
        val order = trusted.order(keys) ?: places.sortedBy { it.first }.map { it.second }
        return mapOf(KeyFile.FIRST to order[0], KeyFile.BACKUP to order[1])
    }

    private companion object {
        const val HEX = "0123456789abcdefABCDEF"
    }
}

/** For commands that open a key. */
private abstract class OpeningCommand(name: String, private val terminal: () -> Terminal) :
    KeyCommand(name) {
    protected val backup by
        option("--backup-key", help = "the backup key. Type its code only if you have to").flag()
    private val codeFile by
        option(help = "a file with the code, for tests of your backups").path(mustExist = true)
    private val readCode by
        option(
            metavar = "command",
            help = "prints the code of this key, for one that --store-code has put into a store",
        )
    protected val isTyped
        get() = codeFile == null && readCode == null

    protected val place
        get() = if (backup) KeyFile.BACKUP else KeyFile.FIRST

    protected val where
        get() = server?.let { "the copy on $it" } ?: "$file"

    /** All that were there, for [open]. */
    protected var copies = emptyList<KeyFile>()
        private set

    protected fun open(): KeyFile.Opened {
        val text =
            server?.let { DeploymentServer(it).keys() }
                ?: file.takeIf { it.exists() }?.readText()
                ?: throw UsageError(
                    "$file does not exist. Take it from your backups or from the console of your server, or pass --server."
                )
        copies = KeyFile.readAll(text)
        if (copies.isEmpty())
            fail(
                if (server != null) "There is no copy of the keys on $server."
                else "$file is not a file of `overdub key save`."
            )
        if (copies.none { place in it.claims })
            fail(
                "$where has only ${nameOf(KeyFile.FIRST + KeyFile.BACKUP - place)}." +
                    if (backup) "" else " Pass --backup-key for that one."
            )
        val code = code()
        // junk of somebody else hides nothing: each copy is tried
        val opened = copies.mapNotNull { it.open(place, code) }
        val best =
            opened.find { it.isOtherIntact }
                ?: opened.firstOrNull()
                ?: fail(
                    "The code does not open ${nameOf(place)} in $where. Either it is the code of " +
                        "another key or file, or somebody has changed the file. Try another copy of it."
                )
        if (!best.isOtherIntact)
            echo(
                "The backup key in $where was changed or removed. This one is good, but look for " +
                    "another copy, and find out who can write to this one.",
                err = true,
            )
        return best
    }

    private fun code(): RecoveryCode {
        readCode?.let {
            if (codeFile != null) throw UsageError("Pass --read-code or --code-file, not both.")
            return CodeSource("--read-code", it).read()
        }
        codeFile?.let {
            return RecoveryCode.read(it.readText()) ?: fail("$it has no recovery code.")
        }
        val terminal = terminal()
        var question = "Type the code of ${nameOf(place)}."
        while (true) {
            val answer = terminal.ask(question) ?: fail("No code was typed.")
            RecoveryCode.read(answer)?.let {
                return it
            }
            question = "There is a typing error in it. Type the code of ${nameOf(place)} again."
        }
    }
}

private class CheckKey(terminal: () -> Terminal) : OpeningCommand("check", terminal) {
    override fun help(context: Context) =
        "Proves that a recovery code still opens its key. Do this before each store release."

    override fun run() {
        val opened = open()
        echo("The code opens ${nameOf(place)} in $where, and the key signs.")
        echo(trusted.say(opened.key.publicKey))
        if (!backup)
            echo(
                "The code of the backup key was not tried. " +
                    if (isTyped) "Look whether you still have the paper."
                    else "Do that with --backup-key, or look whether you still have the paper."
            )
        val hasBackup = backup || !opened.isOtherIntact || hasBackup(opened)
        // A key without its backup key is no advice for the build file.
        val isNext = (!hasBackup && opened.backup == null) || isForNextRelease(opened)
        val isGood = opened.isOtherIntact && hasBackup && isNext
        // so that a test of the backups that runs by itself notices it
        if (!isGood || trusted.isWrong(opened.key.publicKey)) throw ProgramResult(1)
    }

    /** Whether the apps that are built now would take what this copy signs, as far as is known. */
    private fun isForNextRelease(opened: KeyFile.Opened): Boolean {
        val own = opened.key.publicKey
        // what somebody has changed says nothing about the backup key
        val keys = listOfNotNull(own, opened.backup.takeIf { opened.isOtherIntact })
        val older = trusted.releasesWithout(keys)
        if (older.isNotEmpty() && !trusted.isWrong(own))
            echo(
                "Release ${older.joinToString()} trusts none of the keys in this copy. If that is " +
                    "not an old one, build it again before it goes to the store.",
                err = true,
            )
        if (!opened.isOtherIntact) return true
        fun matches(list: List<String>) = if (backup) own in list else list == keys
        val next = trusted.next(::matches)
        when (next) {
            is Trusted.Next.Same -> {
                val paths = next.files.map { it.path } - next.others.toSet()
                if (paths.isNotEmpty())
                    echo(
                        "The next store release trusts ${if (backup) "it" else "the same keys"}, says ${paths.joinToString()}."
                    )
                if (next.others.isNotEmpty())
                    echo(
                        "Other keys are in ${next.others.joinToString()}. If those are for the " +
                            "same app, correct them before you build.",
                        err = true,
                    )
            }
            is Trusted.Next.Other -> {
                echo(whatDiffers(keys, next.files), err = true)
                return false
            }
            Trusted.Next.Unknown ->
                echo(
                    "No build file here says in plain text which keys the next store release " +
                        "trusts. Compare its `publicKeys` with the `public` lines in this copy."
                )
        }
        val (reason, different) = trusted.newest(next, keys.last(), ::matches)
        if (different.isEmpty()) return true
        echo(
            buildString {
                appendLine("These latest release files have different keys or a different order.")
                for ((path, list) in different) appendLine(
                    "$path: ${list.joinToString().ifEmpty { "no public keys" }}"
                )
                appendLine("Checked: ${keys.joinToString()}")
                append(
                    when (reason) {
                        Trusted.Difference.ROTATION ->
                            "This can happen after `key next`. Check again after `overdub release`."
                        Trusted.Difference.UNKNOWN ->
                            "Could not verify which keys your release uses. Check the exact release before uploading."
                        Trusted.Difference.WRONG ->
                            "Check the copy and the release before uploading it to the store."
                    }
                )
            },
            err = true,
        )
        return reason != Trusted.Difference.WRONG
    }

    private fun whatDiffers(keys: List<String>, files: List<BuildFileKeys.Found>) = buildString {
        appendLine(
            if (backup) "The next store release would not trust this key."
            else "The next store release would trust other keys, or these in another order."
        )
        for (file in files) for (list in file.lists) {
            appendLine("In ${file.path}:")
            list.forEach { appendLine("    $it") }
        }
        appendLine(if (backup) "This key:" else "In this copy:")
        keys.forEach { appendLine("    $it") }
        appendLine("Nobody can correct that in an app that is out.")
        append(
            "If this copy is for the next release, " +
                (if (backup) "run this without --backup-key to see both of its keys. "
                else "put its keys into the build file, in this order. ") +
                "If it is only for older apps, keep it, and check the newer one before you build."
        )
    }

    /** Whether the key that could end this one is here as well. That needs no code of its own. */
    private fun hasBackup(opened: KeyFile.Opened): Boolean {
        val wanted = trusted.backupsOf(opened.key)
        if (wanted.isEmpty()) return true
        val claimed = copies.mapNotNull { it.claims[KeyFile.BACKUP] }.toSet()
        if (opened.backup in wanted) {
            val whose = trusted.say(opened.backup.orEmpty())
            echo("The backup key is in it as well, unchanged. $whose")
            if (wanted.size > 1)
                echo(
                    "Another release, or the next one in your build file, has another backup key. " +
                        if (claimed.containsAll(wanted))
                            "Another copy here says that it has that one. Only --backup-key and its own code can prove that."
                        else "It is not here. Keep the file that has that one, and its code.",
                    err = true,
                )
            return true
        }
        val what = if (opened.backup == null) "no backup key" else "a backup key of something else"
        val advice =
            if (claimed.any { it in wanted })
                "Another copy here says that it has that of these apps. Only --backup-key and its own code can prove that."
            else
                "If you have just made a new one, put it into the build file first. Otherwise look for the file that has that of these apps, and try it with --backup-key. Without it, nothing can end this key if it is stolen."
        echo("This copy has $what. $advice", err = true)
        return false
    }
}

private class RestoreKey(terminal: () -> Terminal) : OpeningCommand("restore", terminal) {
    override fun help(context: Context) =
        "Writes a key from overdub.keys, for example on a new computer."

    private val to by option(help = "where the private key goes").path()

    override fun run() {
        val to = to ?: Path.of(if (backup) "overdub.backup.key" else "overdub.key")
        mustBeNew(to, "--to")
        val key = open().key
        writeOrFail(to, key.pem)
        echo("$to is ${nameOf(place)}. Keep it secret, and do not commit it.")
        echo(trusted.say(key.publicKey))
    }
}

private class NextKey(private val terminal: () -> Terminal) : KeyCommand("next") {
    override fun help(context: Context) =
        "Makes the next backup key for a key that signs from now on, and keeps both in overdub.keys, encrypted."

    private val key by
        argument(help = "the private key that signs from now on").path(mustExist = true)
    private val codes by CodeStores()

    override fun run() {
        mustBeNew(file, "--file")
        val keys =
            mapOf(
                KeyFile.FIRST to SigningKey.read(key),
                KeyFile.BACKUP to SigningKey(newKeyPair().private),
            )
        val stores = codes.of(keys.keys)
        val terminal = if (stores.keys == keys.keys) null else terminal()
        keep(keys, file, terminal, server?.let(::DeploymentServer), stores)
        echo("$file has both keys, encrypted. The codes open it, that was tried just now.")
        echo(whereKept(file, server, keys.keys, stores))
        echo("$key stays where it is, and signs your updates.")
        echo(trusted.say(keys.getValue(KeyFile.FIRST).publicKey))
        echo()
        echo("For overdub { } in the build file of the next store release:")
        echo(publicKeysLine(keys))
    }
}
