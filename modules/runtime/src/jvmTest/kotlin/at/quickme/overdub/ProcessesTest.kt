package at.quickme.overdub

import java.io.File
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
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
    private inner class App(host: String, isPhone: Boolean) {
        private val process =
            ProcessBuilder(
                    ProcessHandle.current().info().command().get(),
                    "-cp",
                    System.getProperty("java.class.path"),
                    "at.quickme.overdub.ProcessesTestKt",
                    directory.path,
                    host,
                    "$isPhone",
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

    /** Runs that end without a word. */
    private fun badStarts(count: Int) = repeat(count) { start(isPhone = true).kill() }

    private fun start(withUi: Boolean = true, host: String = "host", isPhone: Boolean = false) =
        App(host, isPhone).also { it.ask("start $withUi") }

    private fun assertStrikes(number: Int) =
        assertContains(folder.read("memory")!!.decodeToString(), Regex(" worked $number\\b"))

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
    fun `a crash next to a UI that works is one bad run`() {
        start().apply { ask("accept 1") }.kill()
        val push = start(withUi = false, isPhone = true)
        val app = start(isPhone = true)
        val late = start(withUi = false, isPhone = true)
        app.ask("worked")
        push.ask("crashed")
        assertStrikes(1)
        late.ask("crashed")
        assertStrikes(2)
    }

    @Test
    fun `bad runs before one that worked are over for every process`() {
        history(1)
        badStarts(2)
        val push = start(withUi = false, isPhone = true)
        start(isPhone = true).ask("worked")
        push.ask("crashed")
        assertStrikes(1)
    }

    @Test
    fun `several exceptions in one process are one bad run`() {
        history(1)
        val app = start(isPhone = true)
        app.ask("worked")
        repeat(3) { app.ask("crashed") }
        assertStrikes(1)
        val push = start(withUi = false, isPhone = true)
        repeat(2) { push.ask("crashed") }
        assertStrikes(2)
    }

    @Test
    fun `a crash after another process has worked does not bring back the runs before`() {
        history(1)
        badStarts(2)
        val first = start(isPhone = true).apply { ask("worked") }
        repeat(3) { start(isPhone = true).apply { ask("worked") }.kill() }
        first.ask("crashed")
        assertStrikes(1)
    }

    @Test
    fun `every process counts only itself`() {
        history(1)
        val (first, second) = List(2) { start(isPhone = true) }
        first.ask("worked")
        second.ask("crashed")
        first.ask("crashed")
        assertStrikes(2)
        start(isPhone = true).ask("worked")
        val both = List(2) { start(isPhone = true) }
        both.forEach { it.ask("worked") }
        both.first().ask("crashed")
        assertStrikes(1)
    }

    @Test
    fun `a new update that works after a crash elsewhere can crash once more`() {
        history(1)
        start().apply { ask("accept 2") }.kill()
        val app = start(isPhone = true)
        start(withUi = false, isPhone = true).ask("crashed")
        app.ask("worked")
        app.ask("crashed")
        assertStrikes(1)
    }

    @Test
    fun `three bad runs are enough, also if two processes worked before`() {
        history(1)
        val (first, second) = List(2) { start(isPhone = true) }
        second.ask("worked")
        first.ask("worked")
        badStarts(1)
        first.ask("crashed")
        badStarts(1)
        assertEquals("shipped", start(isPhone = true).ask("running"))
    }

    @Test
    fun `a process that is older than the way back counts only itself`() {
        history(1)
        badStarts(2)
        val old = start(isPhone = true).apply { ask("worked") }
        old.ask("accept 2")
        start(withUi = false, isPhone = true).ask("crashed")
        repeat(2) { start(isPhone = true).apply { ask("worked") }.kill() }
        assertStrikes(0)
        old.ask("crashed")
        assertStrikes(1)
    }

    @Test
    fun `a bad run counts after the way back, too`() {
        history(1)
        val old = start(isPhone = true)
        old.ask("accept 2")
        start(withUi = false, isPhone = true).ask("crashed")
        start(isPhone = true).apply { ask("worked") }.kill()
        old.ask("crashed")
        assertStrikes(1)
    }

    @Test
    fun `an app that works says so also after other starts have failed`() {
        history(1)
        val app = start(withUi = false, isPhone = true)
        badStarts(2)
        app.ask("worked")
        assertStrikes(0)
    }

    @Test
    fun `the UI of a second process counts next to one that is still starting`() {
        history(1)
        start().apply { ask("accept 2") }.kill()
        val both = listOf(start(), start(withUi = false).apply { ask("opened") })
        both.forEach { it.kill() }
        assertEquals("1.4.1", start().ask("running"))
    }

    @Test
    fun `one crash is enough for a new update, also while another process tries it`() {
        history(1)
        start().apply { ask("accept 2") }.kill()
        start(isPhone = true)
        start(withUi = false, isPhone = true).ask("crashed")
        assertEquals("1.4.1", start(isPhone = true).ask("running"))
    }

    @Test
    fun `a window that works is not on trial any more, even after an exception`() {
        history(1)
        val first = start()
        start().ask("worked")
        first.ask("crashed")
        first.ask("worked")
        first.ask("accept 2")
        repeat(2) { start().kill() }
        assertEquals("1.4.1", start().ask("running"))
    }

    @Test
    fun `a crash does not take back what other processes have counted`() {
        history(1)
        val push = start(withUi = false, isPhone = true)
        badStarts(2)
        push.ask("crashed")
        assertStrikes(3)
    }

    @Test
    fun `an old version of the app leaves the files of the new one alone`() {
        start().apply { ask("accept 1") }.kill()
        val old = start()
        start(host = "newer").ask("signals 1")
        val files = folder.names().associateWith { folder.read(it)?.decodeToString() }
        for (command in listOf("worked", "accept 2", "signals 1", "crashed")) old.ask(command)
        assertEquals(files, folder.names().associateWith { folder.read(it)?.decodeToString() })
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
    val (directory, host, isPhone) = arguments
    if (isPhone.toBoolean()) System.setProperty("java.vm.name", "Dalvik")
    val store = UpdateStore(Folder(directory), Signed.KEY, TestHost(host))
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
