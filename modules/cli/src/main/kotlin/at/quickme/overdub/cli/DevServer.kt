package at.quickme.overdub.cli

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Hands updates to running apps: `GET /<build>?after=<hash of the last update>` answers as soon as
 * there is another one, or with nothing after a while.
 */
internal class DevServer(
    port: Int,
    lan: Boolean,
    private val wait: Long = WAIT,
    private val log: (String) -> Unit,
) {
    private val server =
        HttpServer.create(
            if (lan) InetSocketAddress(port)
            else InetSocketAddress(InetAddress.getLoopbackAddress(), port),
            0,
        )
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val updates = HashMap<String, ByteArray>()
    private val greeted = HashSet<String>()

    /** When an update was ready that no app has shown yet, by build. */
    private val waiting = HashMap<String, Long>()

    val port: Int
        get() = server.address.port

    fun start() {
        // every waiting app keeps one thread
        server.executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.createContext("/") { it.use(::answer) }
        server.start()
    }

    fun stop() = server.stop(0)

    fun offer(build: String, update: ByteArray) = lock.withLock {
        // for example after a change in a comment
        if (update.contentEquals(updates[build])) return@withLock
        updates[build] = update
        waiting[build] = System.nanoTime()
        changed.signalAll()
    }

    private fun answer(exchange: HttpExchange) {
        val build = exchange.requestURI.path.trim('/')
        val after = exchange.requestURI.query.orEmpty().substringAfter("after=", "").toIntOrNull()
        val update = lock.withLock {
            if (greeted.add(build)) greet(build)
            // an app that has just started did not wait for what is already there
            if (after == null || after == 0) waiting.remove(build)
            // an app asks for the next update as soon as it shows the last one
            if (after != null && after == updates[build]?.contentHashCode())
                waiting.remove(build)?.let {
                    val time = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - it)
                    log("on the screen after $time ms")
                }
            next(build, after ?: 0)
        }
        try {
            exchange.sendResponseHeaders(OK, if (update.isEmpty()) -1 else update.size.toLong())
            if (update.isNotEmpty()) exchange.responseBody.write(update)
        } catch (_: IOException) {
            // the app is gone, it asks again after its next start
        }
    }

    private fun greet(build: String) {
        log(
            if (updates.isEmpty() || build in updates) "an app is connected"
            else "an app of another build is connected. Start the newest one to see changes."
        )
    }

    private fun next(build: String, after: Int): ByteArray {
        var left = TimeUnit.MILLISECONDS.toNanos(wait)
        while (left > 0) {
            updates[build]
                ?.takeIf { it.contentHashCode() != after }
                ?.let {
                    return it
                }
            left = changed.awaitNanos(left)
        }
        return ByteArray(0)
    }

    private companion object {
        const val WAIT = 25_000L
        const val OK = 200
    }
}
