package at.quickme.overdub.cli

import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.options.option
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * A command of the owner that prints a recovery code, for example from a password manager.
 *
 * Nobody sees what such a command says, also not when it fails: it could be the code. So a message
 * names only the option, and the owner has to run the command to learn more.
 */
internal class CodeSource(
    private val option: String,
    private val command: String,
    private val patience: Duration = 2.minutes,
) {
    fun read(): RecoveryCode {
        val printed = print() ?: fail("The command of $option failed. Is the store open?")
        return RecoveryCode.read(printed)
            ?: fail("The command of $option printed no recovery code. It has to print only that.")
    }

    /** Whether there is something, of whatever kind. */
    fun hasAny(): Boolean = !print().isNullOrBlank()

    private fun print(): String? {
        val process = start(option, command, ProcessBuilder.Redirect.PIPE)
        val printed = CompletableFuture.supplyAsync { firstOf(process.inputStream) }
        process.outputStream.close()
        val isGood = process.ends(option, patience)
        return try {
            // Something that it has started can hold the other end for longer.
            printed.get(patience.inWholeMilliseconds, TimeUnit.MILLISECONDS).takeIf { isGood }
        } catch (_: TimeoutException) {
            fail("The command of $option does not end.")
        } catch (_: ExecutionException) {
            fail("What the command of $option prints cannot be read.")
        }
    }

    private fun firstOf(stream: InputStream): String {
        val first = stream.readNBytes(LIMIT)
        stream.transferTo(OutputStream.nullOutputStream())
        return first.decodeToString()
    }

    private companion object {
        const val LIMIT = 1_000
    }
}

/** Keeps a recovery code without anybody seeing it. */
internal class CodeStore(
    val option: String,
    private val command: String,
    private val source: CodeSource,
    private val patience: Duration = 2.minutes,
) {
    /** What is there could be the only code of an older file. */
    fun mustBeEmpty() {
        if (source.hasAny())
            fail(
                "There is something already where $option would put the code. It may open an older " +
                    "file or copy, so nothing was changed. Use another name for it in both commands."
            )
    }

    /** It gets the code on its standard input, because others can see arguments and variables. */
    fun put(code: RecoveryCode) {
        val process = start(option, command, ProcessBuilder.Redirect.DISCARD)
        try {
            process.outputStream.use { it.write("${code.text}\n".toByteArray()) }
        } catch (_: IOException) {
            // It did not want it. Reading it back shows whether that matters.
        }
        if (!process.ends(option, patience))
            fail("The command of $option failed. Is the store open?")
    }

    fun read(): RecoveryCode = source.read()
}

private fun start(option: String, command: String, output: ProcessBuilder.Redirect): Process {
    if (File.separatorChar == '\\') fail("$option needs a Mac or Linux.")
    return try {
        ProcessBuilder("/bin/sh", "-c", command)
            .redirectOutput(output)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
    } catch (_: IOException) {
        fail("The command of $option did not start.")
    }
}

/** Whether it says that all is well. */
private fun Process.ends(option: String, patience: Duration): Boolean {
    if (waitFor(patience.inWholeMilliseconds, TimeUnit.MILLISECONDS)) return exitValue() == 0
    descendants().forEach { it.destroyForcibly() }
    destroyForcibly()
    fail("The command of $option does not end. Open the store first, so that it asks nothing.")
}

private fun fail(text: String): Nothing = throw PrintMessage(text, 1, true)

/** For commands that make new codes. */
internal class CodeStores :
    OptionGroup(
        name = "Codes that nobody sees",
        help =
            "By default a terminal shows the codes. With these, a command of yours puts a code into a safe store and another one reads it back. Whoever can run them on this computer gets the code as well.",
    ) {
    private val storeCode by
        option(
            metavar = "command",
            help = "gets the code of the key that signs every update on its standard input",
        )
    private val readCode by option(metavar = "command", help = "prints that code again")
    private val storeBackupCode by
        option(metavar = "command", help = "gets the code of the backup key. Use another store")
    private val readBackupCode by option(metavar = "command", help = "prints that code again")

    /** Those of the keys that are kept now. The codes of the other [places] need a terminal. */
    fun of(places: Set<Int>): Map<Int, CodeStore> {
        val stores =
            listOfNotNull(
                    pair(KeyFile.FIRST, "code", storeCode, readCode),
                    pair(KeyFile.BACKUP, "backup-code", storeBackupCode, readBackupCode),
                )
                .toMap()
        if (storeCode.isSame(storeBackupCode) || readCode.isSame(readBackupCode))
            throw UsageError(
                "Both codes would go to the same place, and one of them would be lost. Use two stores, or at least two names."
            )
        (stores.keys - places).firstOrNull()?.let {
            throw UsageError(
                "${stores.getValue(it).option} has nothing to keep: " +
                    (places.singleOrNull()?.let { only -> "this is only about ${nameOf(only)}." }
                        ?: "--one makes no code.")
            )
        }
        return stores
    }

    private fun pair(place: Int, name: String, store: String?, read: String?) =
        when {
            store == null && read == null -> null
            store == null || read == null ->
                throw UsageError(
                    "--store-$name and --read-$name belong together: a code that nobody has read back is not safe."
                )
            else -> place to CodeStore("--store-$name", store, CodeSource("--read-$name", read))
        }

    private fun String?.isSame(other: String?) =
        this != null && other != null && trim() == other.trim()
}
