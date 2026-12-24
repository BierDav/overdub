package at.quickme.overdub.server

import java.io.IOException
import java.math.BigInteger
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.slf4j.LoggerFactory

/**
 * Tells people that a rollout needs them: a POST with JSON to the address in the settings of its
 * app, its hook.
 *
 * What there is to say is written down together with the change, see [tell], and [send] sends it
 * later. So it is not lost when the server stops, and no device waits for the server of a chat.
 *
 * Whoever can push to a repository can enter an address. So it only leads to the public internet,
 * except for what the owner of this server has allowed.
 */
class Messages(
    private val settings: Settings,
    private val db: Database,
    private val dns: Dns = Dns.SYSTEM,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /**
     * What arrives. A chat shows [text], and the rest is for programs. Its names must mean nothing
     * to a chat, as `username`, `channel` or `html` do.
     */
    @Serializable
    private class Message(
        val text: String,
        val event: String,
        val app: String,
        val id: String? = null,
        val rollout: String? = null,
        val title: String? = null,
        val reason: String? = null,
        val link: String? = null,
    )

    private class Due(val address: String, val id: String, val tries: Int, val message: Message)

    /**
     * Threads of their own, because the other side can keep them waiting. The database needs those
     * of [Dispatchers.IO] for the devices. People who try out an address do not delay messages.
     */
    private val sending = Dispatchers.IO.limitedParallelism(MAX_DUE)
    private val trying = Dispatchers.IO.limitedParallelism(MAX_TRYING)

    /** OkHttp only connects to what this returns, so nothing can change after the check. */
    private val publicDns = Dns { host ->
        dns.lookup(host).filter { it.isPublic() }.ifEmpty { throw UnknownHostException(host) }
    }
    private val anywhere =
        OkHttpClient.Builder()
            .dns(dns)
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(TIMEOUT, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .build()
    private val onlyPublic = anywhere.newBuilder().dns(publicDns).build()

    /** Sends what has to be sent now. Call it every now and then. */
    suspend fun send() {
        val due = db.use {
            query(
                    """SELECT m.*, h.address, r.title, a.id AS app, a.name FROM messages m
                    JOIN rollouts r ON r.id = m.rollout JOIN apps a ON a.id = r.app
                    JOIN hooks h ON h.app = a.id WHERE m.next_at <= ? ORDER BY m.next_at LIMIT $MAX_DUE""",
                    now(),
                ) {
                    val event = it.getString("event")
                    val title = it.getString("title")
                    val reason = it.getString("reason")
                    val link = "${settings.address}/#/rollouts/${it.getString("rollout")}"
                    val what = if (event == PAUSED) "has paused by itself" else "waits for you"
                    Due(
                        it.getString("address"),
                        it.getString("id"),
                        it.getInt("tries"),
                        Message(
                            "“$title” of ${it.getString("name")} $what. $reason $link".plain(),
                            event,
                            it.getString("app"),
                            it.getString("id"),
                            it.getString("rollout"),
                            title,
                            reason,
                            link,
                        ),
                    )
                }
                // It counts as tried before it is. So another server does not send it as well, and
                // if this one stops in the middle, it is sent again later.
                .filter {
                    val next = WAITS.getOrNull(it.tries)?.let { t -> now() + t.inWholeMilliseconds }
                    run(
                        "UPDATE messages SET tries = tries + 1, next_at = ? WHERE id = ? AND tries = ?",
                        next,
                        it.id,
                        it.tries,
                    ) > 0
                }
        }
        coroutineScope {
            for (one in due) launch {
                val problem = withContext(sending) { post(one.address, one.message) }
                try {
                    note(one.id, problem)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // it must not keep the others from being noted, or they are sent again
                    log.warn("could not note what became of a message", e)
                }
            }
        }
    }

    private suspend fun note(id: String, problem: String?) = db.use {
        if (problem != null) run("UPDATE messages SET problem = ? WHERE id = ?", problem, id)
        else run("UPDATE messages SET problem = NULL, next_at = NULL WHERE id = ?", id)
    }

    /** Refused if it does not arrive, with the reason. */
    suspend fun test(app: String) {
        val (address, name) =
            db.use {
                query(
                        "SELECT h.address, a.name FROM hooks h JOIN apps a ON a.id = h.app WHERE a.id = ?",
                        app,
                    ) {
                        it.getString(1) to it.getString(2)
                    }
                    .firstOrNull()
            } ?: throw Refused("Enter an address first.")
        val text =
            "This is a test of Overdub. When a rollout of $name pauses by itself or waits for approval, you read it here."
        withContext(trying) { post(address, Message(text.plain(), "test", app)) }
            ?.let {
                throw Refused("The test message has not arrived. $it")
            }
    }

    /** Refused if nothing may be sent there. */
    suspend fun check(address: String) {
        if (address.length > MAX_ADDRESS) throw Refused("The address for messages is too long.")
        withContext(trying) { way(address) }
    }

    private fun way(address: String): Pair<OkHttpClient, HttpUrl> {
        val url = address.toHttpUrlOrNull()
        if (url != null && url.origin in settings.internalHooks) return anywhere to url
        if (url?.isHttps != true)
            throw Refused("The address for messages has to begin with https://.")
        try {
            // OkHttp asks only for names, so numbers are checked here
            publicDns.lookup(url.host)
        } catch (e: UnknownHostException) {
            throw Refused(
                "The address for messages is not in the public internet. Only the owner of this server can allow it, see OVERDUB_INTERNAL_HOOKS.",
                cause = e,
            )
        }
        return onlyPublic to url
    }

    /**
     * @return what went wrong, null if it has arrived. People read it, so neither the address is in
     *   it, nor anything that the other side has said.
     */
    private fun post(address: String, message: Message): String? =
        try {
            val (http, url) = way(address)
            val body = Once(Json.encodeToString(message).toByteArray())
            http.newCall(Request.Builder().url(url).post(body).build()).execute().use {
                if (it.isSuccessful) null else "The other side answered with ${it.code}."
            }
        } catch (e: Refused) {
            e.message
        } catch (_: SSLException) {
            "The other side has no valid certificate."
        } catch (_: IOException) {
            "The other side does not answer."
        } catch (_: Exception) {
            // OkHttp has others for an answer that breaks the rules of HTTP
            "The other side gave an answer that makes no sense."
        }

    /** OkHttp does not send it a second time when it does not know whether it has arrived. */
    private class Once(private val content: ByteArray) : RequestBody() {
        override fun contentType() = "application/json".toMediaType()

        override fun contentLength() = content.size.toLong()

        override fun isOneShot() = true

        override fun writeTo(sink: BufferedSink) {
            sink.write(content)
        }
    }

    companion object {
        const val PAUSED = "paused"
        const val WAITING = "waiting"
        private const val TIMEOUT = 10L
        private const val MAX_ADDRESS = 2_000
        private const val MAX_DUE = 20
        private const val MAX_TRYING = 8
        private val log = LoggerFactory.getLogger(Messages::class.java)

        /** After each time that it has not arrived. Then it is over. */
        private val WAITS = listOf(1.minutes, 5.minutes, 15.minutes, 1.hours, 4.hours)
    }
}

/** Slack reads commands between these two, and the others would show them if they were escaped. */
private fun String.plain() = replace('<', '‹').replace('>', '›')

internal val HttpUrl.origin: String
    get() = "$scheme://$host:$port"

/**
 * For whoever has to know that a rollout stands still. It belongs into the transaction that has
 * stopped it. Nothing happens if the app has no hook.
 */
internal fun Transaction.tell(rollout: Row, event: String, reason: String, time: Long) =
    run(
        """INSERT INTO messages (id, rollout, event, reason, created_at, tries, next_at)
        SELECT ?, ?, ?, ?, ?, 0, ? FROM hooks WHERE app = ?""",
        UUID.randomUUID().toString(),
        rollout.id,
        event,
        reason,
        time,
        time,
        rollout.app,
    )

/** Somebody has dealt with the rollout, so what was still to be said is no longer true. */
internal fun Transaction.untell(rollout: String) =
    run("DELETE FROM messages WHERE rollout = ? AND next_at IS NOT NULL", rollout)

/** Why the last message about it has not arrived. Null if it has, or if there was none. */
internal fun Transaction.undelivered(rollout: String): String? =
    query(
            "SELECT problem, next_at FROM messages WHERE rollout = ? ORDER BY created_at DESC LIMIT 1",
            rollout,
        ) {
            val problem = it.getString(1)
            if (problem == null || it.longOrNull("next_at") == null) problem
            else "$problem It is sent again later."
        }
        .firstOrNull()

/** Empty if there is none. */
internal fun Transaction.hook(app: String): String =
    query("SELECT address FROM hooks WHERE app = ?", app) { it.getString(1) }
        .firstOrNull()
        .orEmpty()

internal fun Transaction.setHook(app: String, address: String) {
    val before = hook(app)
    if (address == before) return
    if (address.isEmpty()) run("DELETE FROM hooks WHERE app = ?", app)
    else
        run(
            """INSERT INTO hooks (app, address) VALUES (?, ?)
            ON CONFLICT (app) DO UPDATE SET address = excluded.address""",
            app,
            address,
        )
    // The new one gets what is still to be sent. What did not arrive says something about the old.
    run(
        """DELETE FROM messages WHERE (next_at IS NULL OR ? = '' OR ? = '')
        AND rollout IN (SELECT id FROM rollouts WHERE app = ?)""",
        address,
        before,
        app,
    )
}

/** A part of the internet, such as `10.0.0.0/8`. */
private class Block(text: String) {
    private val size = text.substringAfter('/').toInt()
    private val start = InetAddress.getByName(text.substringBefore('/')).address

    operator fun contains(other: InetAddress) =
        other.address.size == start.size && begin(other.address) == begin(start)

    private fun begin(address: ByteArray) =
        BigInteger(1, address).shiftRight(address.size * Byte.SIZE_BITS - size)
}

/** All of IPv6 that is handed out for the public internet until now. */
private val PUBLIC_6 = Block("2000::/3")

/** What the registries of IANA call special: for private networks, one computer, examples… */
private val SPECIAL =
    listOf(
            "0.0.0.0/8",
            "10.0.0.0/8",
            "100.64.0.0/10",
            "127.0.0.0/8",
            "169.254.0.0/16",
            "172.16.0.0/12",
            "192.0.0.0/24",
            "192.0.2.0/24",
            "192.88.99.0/24",
            "192.168.0.0/16",
            "198.18.0.0/15",
            "198.51.100.0/24",
            "203.0.113.0/24",
            "224.0.0.0/3",
            "2001::/23",
            "2001:db8::/32",
            "2002::/16",
            "3fff::/20",
        )
        .map(::Block)

private fun InetAddress.isPublic() =
    (address.size == Int.SIZE_BYTES || this in PUBLIC_6) && SPECIAL.none { this in it }
