package at.quickme.overdub.ui

import androidx.compose.runtime.*
import at.quickme.overdub.PatchError
import at.quickme.overdub.SignedUpdate
import kotlin.io.encoding.Base64

internal data class Server(val key: String, val name: String, val computer: String = "") {
    val shortKey
        get() = key.take(8) + "…" + key.takeLast(6)

    val identity
        get() =
            if (computer.isEmpty()) key
            else fingerprint(computer.encodeToByteArray()).take(12).chunked(4).joinToString("-")
}

internal class DevServers(
    stored: String = "",
    private val save: (String) -> Unit = {},
) {
    var active by mutableStateOf<Server?>(null)
        private set

    var pending by mutableStateOf<Server?>(null)
        private set

    var saved by
        mutableStateOf(
            stored
                .lines()
                .mapNotNull { line ->
                    val parts = line.split('\t')
                    if (parts.size == 3 && KEY.matches(parts[0]) && parts[1].isNotBlank())
                        Server(parts[0], parts[1], parts[2])
                    else null
                }
                .take(LIMIT)
        )
        private set

    private var hasStarted = false

    fun review(text: String, name: String): Boolean {
        val link = text.trim()
        val key = link.removePrefix("overdub://dev/")
        pending =
            when {
                KEY.matches(key) ->
                    saved.find { it.key == key }
                        ?: Server(
                            key,
                            name
                                .filterNot { it.isISOControl() }
                                .trim()
                                .take(40)
                                .ifEmpty { "Dev server" },
                        )
                link.startsWith("https://") && "/dev#" in link ->
                    signedServer(link.substringAfter("/dev#"))
                else -> null
            }
        return pending != null
    }

    fun known(server: Server) =
        server in saved ||
            server.computer.isNotEmpty() && saved.any { it.computer == server.computer }

    /** True once. Android keeps this object for a new activity, so a stop outlives that. */
    fun isFirstStart() = !hasStarted.also { hasStarted = true }

    fun cancel() {
        pending = null
    }

    fun stop() {
        active = null
        cancel()
    }

    fun connect() {
        val server = pending ?: return
        active = server
        cancel()
        keep((listOf(server) + saved.filterNot { it.key == server.key }).take(LIMIT))
    }

    fun forget(server: Server) {
        if (active?.key != server.key) keep(saved - server)
    }

    private fun keep(list: List<Server>) {
        saved = list
        save(list.joinToString("\n") { "${it.key}\t${it.name}\t${it.computer}" })
    }
}

private const val LIMIT = 5
private val KEY = Regex("[0-9a-f]{64}")
private val SIGNED =
    Regex("([0-9a-f]{64})\\.([A-Za-z0-9_-]{87})\\.([A-Za-z0-9_-]{80,100})\\.([A-Za-z0-9_-]{1,400})")

/** Same signed checkout statement as OverdubLink.Dev. No URL is fetched. */
private fun signedServer(text: String): Server? {
    val (key, computer, signature, encoded) = SIGNED.matchEntire(text)?.destructured ?: return null
    val decoder = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)
    return try {
        val name = decoder.decode(encoded).decodeToString(throwOnInvalidSequence = true)
        val point = Base64.Default.encode(decoder.decode(computer))
        val statement = "overdub dev $key $name".encodeToByteArray()
        if (
            name.isBlank() ||
                name.any(Char::isISOControl) ||
                !SignedUpdate(decoder.decode(signature), 0, statement).isFrom(point)
        )
            null
        else Server(key, name.take(60), computer)
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: PatchError) {
        null
    } catch (_: CharacterCodingException) {
        null
    }
}

@Composable internal expect fun rememberServers(scope: String): DevServers

internal expect fun fingerprint(bytes: ByteArray): String
