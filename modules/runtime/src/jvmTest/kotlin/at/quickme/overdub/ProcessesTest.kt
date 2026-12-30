package at.quickme.overdub

import java.io.File
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Several processes of one app share the folder with its updates: one for push messages on Android,
 * or a desktop app that somebody opens twice. Each of these is a real process.
 */
class ProcessesTest {
    private val directory = File("build/tmp/processes/${Random.nextLong().toULong()}")
    private val folder = Folder(directory.path)
    private val processes = mutableListOf<App>()

    /** A process of the app. It does what it is told, one line at a time. */
    private inner class App {
        private val process =
            ProcessBuilder(
                    ProcessHandle.current().info().command().get(),
                    "-cp",
                    System.getProperty("java.class.path"),
                    "at.quickme.overdub.ProcessesTestKt",
                    directory.path,
                )
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
        private val input = process.outputWriter()
        private val output = process.inputReader()

        init {
            processes += this
        }

        fun send(command: String) = apply {
            input.write(command + "\n")
            input.flush()
        }

        /** What the process answers to the last command. */
        fun answer(): String =
            output.lineSequence().first { it.startsWith("> ") }.removePrefix("> ")

        fun ask(command: String) = send(command).answer()

        /** As if the system stopped it. */
        fun kill() {
            process.destroyForcibly().waitFor()
        }
    }

    @AfterTest
    fun clean() {
        processes.forEach { it.kill() }
        directory.deleteRecursively()
    }

    private fun start(withUi: Boolean = true) = App().also { it.ask("start $withUi") }

    /** The app has worked with these updates. */
    private fun history(vararg numbers: Int) {
        for (number in numbers) {
            start().apply { ask("accept $number") }.kill()
            start().apply { ask("worked") }.kill()
        }
    }

    @Test
    fun `no signal is lost if two processes count at the same time`() {
        val both = List(2) { start() }
        both.forEach { it.send("signals 200") }
        both.forEach { it.answer() }
        assertEquals("- 400 done", folder.read("signals")?.decodeToString())
    }

    @Test
    fun `a start that is not over yet is no failed one`() {
        history(1)
        start().apply { ask("accept 2") }.kill()
        start().kill() // the first start of update 2 ends without a word
        val app = start()
        val push = start(withUi = false)
        assertEquals("1.4.2", push.ask("running"))
        app.ask("worked")
        assertEquals("1.4.2", start().ask("running"))
    }

    @Test
    fun `an old process does not bring its update back`() {
        start().apply { ask("accept 1") }.kill()
        val old = start()
        old.ask("accept 2")
        val new = start(withUi = false)
        assertEquals("1.4.2", new.ask("running"))
        // the user comes back to the process that still has the old one
        old.ask("worked")
        old.ask("crashed")
        assertEquals("1.4.2", start().ask("running"))
    }

    @Test
    fun `two failed starts are still enough while another process runs`() {
        history(1)
        start().apply { ask("accept 2") }.kill()
        start(withUi = false)
        repeat(2) { start().kill() }
        assertEquals("1.4.1", start().ask("running"))
    }

    @Test
    fun `an app that hangs with the lock does not stop another start`() {
        history(1)
        val locks = FileLocks(directory.path)
        assertTrue(locks.take(0, shared = false, 0))
        assertEquals("1.4.1", start().ask("running"))
        locks.giveBack(0)
    }

    @Test
    fun `the name of a process on Android says whether it is the one with the UI`() {
        assertFalse(isSideProcess("at.quickme.counter\u0000\u0000"))
        assertTrue(isSideProcess("at.quickme.counter:push\u0000\u0000"))
        assertFalse(isSideProcess(""))
    }
}

/** One process of the app. */
fun main(arguments: Array<String>) {
    val store = UpdateStore(Folder(arguments.single()), Signed.KEY, TestHost())
    for (line in generateSequence(::readlnOrNull)) {
        val argument = line.substringAfter(' ', "")
        val result: Any =
            when (line.substringBefore(' ')) {
                "start" -> store.start(argument.toBoolean())
                "accept" -> store.accept(Signed.update(argument.toInt()))
                "worked" -> store.worked()
                "opened" -> store.opened()
                "crashed" -> store.crashed(IllegalStateException())
                "signals" -> repeat(argument.toInt()) { store.signal("done") }
                "running" -> Overdub.active?.label ?: "shipped"
                else -> error(line)
            }
        println("> $result")
    }
}
