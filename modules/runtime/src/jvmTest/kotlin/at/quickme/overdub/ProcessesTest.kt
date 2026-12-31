package at.quickme.overdub

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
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
        App(host, isPhone).also {
            it.ask("start")
            if (!withUi) it.ask("survived")
        }

    private fun assertStrikes(number: Int) =
        assertContains(folder.read("memory")!!.decodeToString(), Regex(" worked $number\\b"))

    /** The app has worked with these updates. */
    private fun history(vararg numbers: Int) {
        for (number in numbers) {
            start().apply { ask("accept $number") }.kill()
            start().apply { ask("confirm") }.kill()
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
        app.ask("confirm")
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
        old.ask("confirm")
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
        app.ask("confirm")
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
        start(isPhone = true).ask("confirm")
        push.ask("crashed")
        assertStrikes(1)
    }

    @Test
    fun `several exceptions in one process are one bad run`() {
        history(1)
        val app = start(isPhone = true)
        app.ask("confirm")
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
        val first = start(isPhone = true).apply { ask("confirm") }
        repeat(3) { start(isPhone = true).apply { ask("confirm") }.kill() }
        first.ask("crashed")
        assertStrikes(1)
    }

    @Test
    fun `every process counts only itself`() {
        history(1)
        val (first, second) = List(2) { start(isPhone = true) }
        first.ask("confirm")
        second.ask("crashed")
        first.ask("crashed")
        assertStrikes(2)
        start(isPhone = true).ask("confirm")
        val both = List(2) { start(isPhone = true) }
        both.forEach { it.ask("confirm") }
        both.first().ask("crashed")
        assertStrikes(1)
    }

    @Test
    fun `a new update that works after a crash elsewhere can crash once more`() {
        history(1)
        start().apply { ask("accept 2") }.kill()
        val app = start(isPhone = true)
        start(withUi = false, isPhone = true).ask("crashed")
        app.ask("confirm")
        app.ask("crashed")
        assertStrikes(1)
    }

    @Test
    fun `three bad runs are enough, also if two processes worked before`() {
        history(1)
        val (first, second) = List(2) { start(isPhone = true) }
        second.ask("confirm")
        first.ask("confirm")
        badStarts(1)
        first.ask("crashed")
        badStarts(1)
        assertEquals("shipped", start(isPhone = true).ask("running"))
    }

    @Test
    fun `a process that is older than the way back counts only itself`() {
        history(1)
        badStarts(2)
        val old = start(isPhone = true).apply { ask("confirm") }
        old.ask("accept 2")
        start(withUi = false, isPhone = true).ask("crashed")
        repeat(2) { start(isPhone = true).apply { ask("confirm") }.kill() }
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
        start(isPhone = true).apply { ask("confirm") }.kill()
        old.ask("crashed")
        assertStrikes(1)
    }

    @Test
    fun `two processes that work do not bring back the bad runs before them`() {
        history(1)
        badStarts(2)
        val both = List(2) { start(isPhone = true) }
        both.forEach { it.ask("confirm") }
        both.first().ask("crashed")
        assertStrikes(1)
    }

    @Test
    fun `whoever works twice does not bring back what another process has cleared`() {
        history(1)
        badStarts(2)
        val both = List(2) { start(isPhone = true) }
        both.reversed().forEach { it.ask("confirm") }
        badStarts(1)
        both.first().ask("confirm")
        both.first().ask("crashed")
        assertStrikes(1)
    }

    @Test
    fun `an old process does not touch the files of a later Overdub`() {
        history(1)
        val old = start()
        val later = "2 what this version cannot know"
        folder.write("memory", later.encodeToByteArray())
        for (command in listOf("confirm", "accept 2", "signals 1", "crashed")) old.ask(command)
        assertEquals(later, folder.read("memory")?.decodeToString())
        assertFalse("next" in folder.names())
    }

    @Test
    fun `an app that works says so also after other starts have failed`() {
        history(1)
        val app = start(withUi = false, isPhone = true)
        badStarts(2)
        app.ask("confirm")
        assertStrikes(0)
    }

    @Test
    fun `a process without a UI leaves nothing behind next to one that is still starting`() {
        history(1)
        val app = start(isPhone = true)
        repeat(3) { start(withUi = false, isPhone = true).kill() }
        assertStrikes(1)
        app.ask("confirm")
        assertStrikes(0)
    }

    @Test
    fun `a UI that is faster than the start counts once`() {
        history(1)
        val app = start(isPhone = true)
        app.ask("ui")
        app.ask("survived")
        assertStrikes(1)
        app.ask("confirm")
        app.ask("crashed")
        assertStrikes(1)
    }

    @Test
    fun `a start that takes long does not take back the bad run of another process`() {
        history(1)
        val slow = start(isPhone = true)
        start(isPhone = true).ask("confirm")
        badStarts(1)
        slow.ask("survived")
        assertStrikes(1)
    }

    @Test
    fun `other processes do not wait for what the app does with an event`() {
        history(1)
        badStarts(3)
        var isFree = false
        val events = { _: UpdateEvent ->
            val other = kotlin.concurrent.thread { folder.processes.oneAtATime { isFree = true } }
            other.join(1_000)
        }
        UpdateStore(folder, TrustedKeys(listOf(Signed.KEY)), TestHost("host"), events).start()
        assertTrue(isFree)
    }

    @Test
    fun `the UI of a second process counts next to one that is still starting`() {
        history(1)
        start().apply { ask("accept 2") }.kill()
        val both = listOf(start(), start(withUi = false).apply { ask("ui") })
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
        start().ask("confirm")
        first.ask("crashed")
        first.ask("confirm")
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
        start(host = "newer")
        val files = folder.names().associateWith { folder.read(it)?.decodeToString() }
        for (command in listOf("confirm", "accept 2", "signals 1", "crashed")) old.ask(command)
        assertEquals(files, folder.names().associateWith { folder.read(it)?.decodeToString() })
    }

    @Test
    fun `an app says later that it works if it could not at once`() {
        history(1)
        start().apply { ask("accept 2") }.kill()
        val app = start()
        whileLocked { app.ask("confirm") }
        assertEquals("OFFLINE", app.ask("check http://localhost:1"))
        app.ask("crashed")
        app.kill()
        assertEquals("1.4.2", start().ask("running"))
    }

    @Test
    fun `a run that works takes the bad ones before it back, also if it has to wait`() {
        history(1)
        badStarts(2)
        val app = start(isPhone = true)
        whileLocked { app.ask("confirm") }
        assertStrikes(3)
        app.ask("check http://localhost:1")
        assertStrikes(0)
    }

    /** Three, like without the full disk: the two before it and this one. */
    @Test
    fun `a crash counts as before if the disk was full when the app worked`() {
        history(1)
        badStarts(2)
        val app = start(isPhone = true)
        whileFull { app.ask("confirm") }
        app.ask("crashed")
        assertStrikes(3)
    }

    @Test
    fun `a crash counts as before if the app could say later that it works`() {
        history(1)
        badStarts(2)
        val app = start(isPhone = true)
        whileFull { app.ask("confirm") }
        app.ask("check http://localhost:1")
        assertStrikes(0)
        app.ask("crashed")
        assertStrikes(3)
    }

    private fun whileFull(action: () -> Unit) {
        val inTheWay = File(directory, "memory.new/file")
        inTheWay.parentFile.mkdirs()
        inTheWay.writeText("")
        action()
        inTheWay.parentFile.deleteRecursively()
    }

    @Test
    fun `a process that had to wait leaves the files of a newer version alone`() {
        history(1)
        val old = whileLocked { start() }
        start(host = "newer").ask("accept 2")
        val files = folder.names()
        assertEquals("WARNING", old.ask("check http://localhost:1"))
        assertEquals(files, folder.names())
    }

    @Test
    fun `nobody gives the app a name while another process has the lock`() {
        history(1)
        val app = start()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") {
            val answer = Reports.CHECK_IN.encodeToByteArray()
            it.sendResponseHeaders(200, answer.size.toLong())
            it.responseBody.write(answer)
            it.close()
        }
        server.start()
        val check = "check http://127.0.0.1:${server.address.port}"
        assertEquals("STORAGE", whileLocked { app.ask(check) })
        assertFalse(Reports.ID in folder.names())
        app.ask(check)
        assertTrue(Reports.ID in folder.names())
        server.stop(0)
    }

    private fun <T> whileLocked(action: () -> T): T {
        val locks = FileLocks(directory.path)
        assertTrue(locks.take(0, shared = false, 0))
        return action().also { locks.giveBack(0) }
    }

    /** The one with the lock could write over all that others change in the meantime. */
    @Test
    fun `while a frozen process has the lock, others run as shipped and change nothing`() {
        history(1)
        val old = start()
        old.ask("accept 2")
        fun files() = folder.names().associateWith { folder.read(it)?.toList() }
        val before = files()
        val app = whileLocked {
            for (command in listOf("signals 1", "confirm", "crashed")) old.ask(command)
            assertEquals("STORAGE", old.ask("accept 3"))
            start().also {
                assertEquals("shipped", it.ask("running"))
                assertEquals("STORAGE", it.ask("accept 3"))
            }
        }
        assertEquals(before, files())
        assertEquals("READY", app.ask("accept 3"))
        assertEquals("1.4.3", start().ask("running"))
    }
}

/** One process of the app. */
fun main(arguments: Array<String>) {
    val (directory, host, isPhone) = arguments
    if (isPhone.toBoolean()) System.setProperty("java.vm.name", "Dalvik")
    val store =
        UpdateStore(Folder(directory), TrustedKeys(listOf(Signed.KEY)), TestHost(host), ::println)
    for (line in generateSequence(::readlnOrNull)) {
        val argument = line.substringAfter(' ', "")
        val result: Any =
            when (line.substringBefore(' ')) {
                "start" -> store.start()
                "survived" -> store.survivedStart()
                "accept" -> store.accept(Signed.update(argument.toInt())).kind
                "confirm" -> store.confirm()
                "ui" -> store.uiStarted()
                "check" -> store.check(argument, emptySet()).kind
                "crashed" -> store.crashed(IllegalStateException())
                "signals" -> repeat(argument.toInt()) { store.signal("done") }
                "running" -> Overdub.active?.label ?: "shipped"
                else -> error(line)
            }
        println("> $result")
    }
}
