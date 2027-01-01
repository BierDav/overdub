package at.quickme.overdub.cli

import at.quickme.overdub.Overdub
import at.quickme.overdub.SignedUpdate
import at.quickme.overdub.apk.ApkBase
import at.quickme.overdub.apk.ApkDelta
import at.quickme.overdub.apk.ApkRelease
import com.github.ajalt.clikt.core.PrintMessage
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodyHandlers
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** An app on a deployment server, at an [address] such as `https://overdub.example.com/shop`. */
internal class DeploymentServer(
    address: String,
    private val environment: Map<String, String> = System.getenv(),
    private val short: Duration = Duration.ofSeconds(20),
) {
    private val address = address.trimEnd('/')
    private val client = HttpClient.newHttpClient()

    /**
     * Sends one rollout: the number of files, then each with its size.
     *
     * The server has no key. To take an update back it needs a file that was signed beforehand, so
     * every update comes with one of a higher number: the [old] update of the build, or nothing.
     */
    fun publish(
        title: String,
        files: List<UpdateFile>,
        key: SigningKey,
        old: Map<String, ByteArray>,
        undo: Boolean,
        number: Long,
    ): String {
        val signed = files.flatMap { file ->
            val back = old[file.build] ?: Overdub.nothing(file.build)
            listOf(key.signed(number, file.payload)) +
                if (undo) listOf(key.signed(number + 1 or SignedUpdate.BACK, back)) else emptyList()
        }
        return said(send("rollouts", title, signed))
    }

    /**
     * Stops if nothing could ever be sent, before somebody relies on it. Java puts the token into
     * its message, so that is not shown.
     */
    fun check() {
        val request = HttpRequest.newBuilder()
        val isAddress =
            try {
                request.uri(URI(address))
                true
            } catch (_: URISyntaxException) {
                false
            } catch (_: IllegalArgumentException) {
                false
            }
        if (!isAddress)
            throw PrintMessage(
                "$address is no address of an app, such as https://overdub.example.com/shop.",
                1,
                true,
            )
        val token = token()
        try {
            request.header("Authorization", "Bearer $token")
        } catch (_: IllegalArgumentException) {
            throw PrintMessage(
                "OVERDUB_TOKEN has something in it that no token has, such as a line break.",
                1,
                true,
            )
        }
    }

    /**
     * The apps of all [builds] run as they were shipped. There are no steps: everybody gets it.
     *
     * @param leaveOthers other builds keep their updates. Without it, the server stops if there are
     *   any.
     */
    fun withdraw(builds: List<String>, key: SigningKey, leaveOthers: Boolean): String {
        val number = nextNumber()
        val signed = builds.map { key.signed(number, Overdub.nothing(it)) }
        val others = if (leaveOthers) "&others=stay" else ""
        return said(send("withdrawals", "Back to the shipped app", signed, others))
    }

    /**
     * The time, or more if the clock of an earlier computer was ahead. That one can belong to a
     * thief, who must not keep the owner from publishing.
     */
    fun nextNumber(): Long {
        val request =
            HttpRequest.newBuilder(URI("$address/rollouts/last"))
                .header("Authorization", "Bearer ${token()}")
        // a server from before does not say it
        val last = send(request, isOptional = true)?.trim()?.toLongOrNull() ?: 0
        val time = System.currentTimeMillis()
        // Apps would take nothing below it from this key any more, so it is not up to the server.
        if (last > time + MAX_AHEAD)
            throw PrintMessage(
                "$address has an update from ${Instant.ofEpochMilli(last)}. Nothing was signed: either " +
                    "the clock of this computer is behind, or something is wrong with the server",
                1,
                true,
            )
        // the number after the last one is for taking it back
        return maxOf(time, last + 2)
    }

    private fun send(
        what: String,
        title: String,
        signed: List<ByteArray>,
        more: String = "",
    ): String =
        send(
            HttpRequest.newBuilder(
                    URI("$address/$what?title=${URLEncoder.encode(title, Charsets.UTF_8)}$more")
                )
                .header("Authorization", "Bearer ${token()}")
                .POST(
                    BodyPublishers.ofByteArrays(
                        listOf(bytesOf(signed.size)) +
                            signed.flatMap { listOf(bytesOf(it.size), it) }
                    )
                )
        )

    fun publishApk(metadata: ByteArray, file: java.nio.file.Path): String =
        said(
            send(
                HttpRequest.newBuilder(URI("$address/apk"))
                    .header("Authorization", "Bearer ${token()}")
                    .POST(
                        BodyPublishers.concat(
                            BodyPublishers.ofByteArray(bytesOf(metadata.size)),
                            BodyPublishers.ofByteArray(metadata),
                            BodyPublishers.ofFile(file),
                        )
                    )
            )
        )

    /** @param file of `overdub key save`. The server adds it to those that it has */
    fun keepKeys(file: String) {
        send(
            HttpRequest.newBuilder(URI("$address/keys"))
                .header("Authorization", "Bearer ${token()}")
                .POST(BodyPublishers.ofString(file))
        )
    }

    /** All copies of the encrypted keys, the newest one first. Empty if there is none. */
    fun keys(): String =
        send(
                HttpRequest.newBuilder(URI("$address/keys"))
                    .header("Authorization", "Bearer ${token()}"),
                isOptional = true,
            )
            .orEmpty()

    /**
     * @property current the public key that the app has on the server, empty for none
     * @property copies the public keys that each copy claims to have
     */
    class KeyClaims(val current: String, val copies: List<Set<String>>)

    /** Null if the server is one from before, or something else. */
    fun keyClaims(): KeyClaims? {
        val request =
            HttpRequest.newBuilder(URI("$address/keys/claims"))
                .header("Authorization", "Bearer ${token()}")
                // `publish` asks this when everything else is done, and must not hang here
                .timeout(short)
        val lines = send(request, isOptional = true)?.lines() ?: return null
        // it ends up in what this command says, so nothing but keys may be in it
        if (!CLAIMS.matches(lines.first())) return null
        return KeyClaims(
            lines.first().removePrefix("app").trim(),
            lines.drop(1).filter(CLAIMS::matches).map { it.split(' ').drop(1).toSet() },
        )
    }

    /** Keeps what live previews of this release need, see [ReleaseFiles]. */
    fun keepRelease(name: String, files: ByteArray): String =
        said(
            send(
                HttpRequest.newBuilder(URI("$address/releases/$name"))
                    .header("Authorization", "Bearer ${token()}")
                    .PUT(BodyPublishers.ofByteArray(files))
            )
        )

    /** The newest one first. */
    fun releases(): List<String> =
        send(
                HttpRequest.newBuilder(URI("$address/releases"))
                    .header("Authorization", "Bearer ${token()}")
            )
            .lines()
            .filter { it.isNotEmpty() }

    fun release(name: String): ByteArray {
        val request =
            HttpRequest.newBuilder(URI("$address/releases/$name"))
                .header("Authorization", "Bearer ${token()}")
        return checkNotNull(bytes(request, isOptional = false))
    }

    /**
     * Sends only what the server does not have from the build before.
     *
     * @param onSize with the bytes to send, before it does
     * @return the link to the track
     */
    fun uploadTrack(
        change: List<Pair<String, String>>,
        apk: Path,
        onSize: (Long) -> Unit = {},
    ): String {
        val base = base(change.first { it.first == "branch" })
        if (base == null) {
            onSize(Files.size(apk))
            return track("apk", change, BodyPublishers.ofFile(apk))
        }
        val delta = Files.createTempFile("overdub-", ".delta")
        try {
            Files.newOutputStream(delta).use { ApkDelta.write(apk.toFile(), base.parts, it) }
            onSize(Files.size(delta))
            val hash = "sha256" to ApkRelease.digest(apk.toFile())
            return track("apk", change + ("base" to base.id) + hash, BodyPublishers.ofFile(delta))
        } finally {
            Files.delete(delta)
        }
    }

    /** Null if there is no APK yet, or the server is one from before. */
    private fun base(branch: Pair<String, String>): ApkBase? {
        val request =
            HttpRequest.newBuilder(URI("$address/tracks/base?${queryOf(listOf(branch))}"))
                .header("Authorization", "Bearer ${token()}")
        return send(request, isOptional = true)?.let(ApkBase::of)
    }

    /** @param payloads without a signature, which only the server can make */
    fun uploadTrack(change: List<Pair<String, String>>, payloads: List<ByteArray>): String =
        track(
            "updates",
            change,
            BodyPublishers.ofByteArrays(
                listOf(bytesOf(payloads.size)) + payloads.flatMap { listOf(bytesOf(it.size), it) }
            ),
        )

    fun track(
        action: String,
        parameters: List<Pair<String, String>>,
        body: HttpRequest.BodyPublisher = BodyPublishers.noBody(),
    ): String =
        send(
            HttpRequest.newBuilder(URI("$address/tracks/$action?${queryOf(parameters)}"))
                .header("Authorization", "Bearer ${token()}")
                .POST(body)
        )

    private fun queryOf(parameters: List<Pair<String, String>>) =
        parameters.joinToString("&") { (name, value) ->
            "$name=" + URLEncoder.encode(value, Charsets.UTF_8)
        }

    fun setUpTracks(
        applicationId: String,
        versionCode: Long,
        keystore: ByteArray,
        alias: String,
        password: String,
        keyPassword: String,
        replace: Boolean,
    ): String {
        val setup = buildJsonObject {
            put("applicationId", applicationId)
            put("versionCode", versionCode)
            put("keystore", Base64.getEncoder().encodeToString(keystore))
            put("alias", alias)
            put("password", password)
            put("keyPassword", keyPassword)
        }
        return send(
            HttpRequest.newBuilder(URI("$address/signing?replace=$replace"))
                .header("Authorization", "Bearer ${token()}")
                .PUT(BodyPublishers.ofString(setup.toString()))
        )
    }

    /** @return a token with which another computer can publish tracks */
    fun tokenForTracks(name: String): String {
        val query = "name=" + URLEncoder.encode(name, Charsets.UTF_8)
        return send(
            HttpRequest.newBuilder(URI("$address/signing/tokens?$query"))
                .header("Authorization", "Bearer ${token()}")
                .POST(BodyPublishers.noBody())
        )
    }

    private fun send(request: HttpRequest.Builder): String =
        checkNotNull(send(request, isOptional = false))

    /** Null if there is nothing, and that [isOptional]. */
    private fun send(request: HttpRequest.Builder, isOptional: Boolean): String? =
        bytes(request, isOptional)?.let(::printable)

    /** Somebody may have taken the server over, and could write over what this command has said. */
    private fun printable(text: ByteArray) =
        text.decodeToString().filterNot { it != '\n' && it.category == CharCategory.CONTROL }

    /**
     * For people. Somebody who has taken the server over could ask for the recovery codes, right
     * after this command has. So each line says that it is from the server, and spaces do not push
     * the rest of one into a line of its own.
     */
    private fun said(text: String) =
        text
            .take(MAX_SAID)
            .lines()
            .map { it.trim().replace(SPACES, " ") }
            .filter { it.isNotEmpty() }
            .joinToString("\n") { "$address: $it" }

    private fun bytes(request: HttpRequest.Builder, isOptional: Boolean): ByteArray? =
        try {
            val answer = answer(request.build())
            when {
                answer.statusCode() in SUCCESS -> answer.body()
                isOptional && answer.statusCode() == NOT_FOUND -> null
                else ->
                    throw PrintMessage(
                        said(printable(answer.body()).ifBlank { "error ${answer.statusCode()}" }),
                        1,
                        true,
                    )
            }
        } catch (e: IOException) {
            throw noAnswer(e)
        } catch (e: IllegalArgumentException) {
            // Java, about a header that makes no sense
            throw noAnswer(e)
        }

    /** Only what kind of problem it is: Java also quotes what the server has sent. */
    private fun noAnswer(e: Exception) =
        PrintMessage(
            "$address gives no proper answer: " +
                generateSequence<Throwable>(e) { it.cause }
                    .take(3)
                    .map { it.javaClass.simpleName }
                    .distinct()
                    .joinToString(),
            1,
            true,
        )

    /** The time limit of a request ends when the first bytes are there. Here it is for all. */
    private fun answer(request: HttpRequest): HttpResponse<ByteArray> {
        val limit = request.timeout().orElse(null)
        if (limit == null) return client.send(request, BodyHandlers.ofByteArray())
        val answer = client.sendAsync(request, BodyHandlers.ofByteArray())
        try {
            return answer.get(limit.toMillis(), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            answer.cancel(true)
            throw IOException("it took too long")
        } catch (e: ExecutionException) {
            throw IOException(e.cause)
        }
    }

    /** A token of the app, or in GitHub Actions the identity of the job, which needs no secret. */
    private fun token(): String {
        environment["OVERDUB_TOKEN"]
            ?.takeIf { it.isNotBlank() }
            ?.let {
                return it
            }
        stored()?.let {
            return it
        }
        val url = environment["ACTIONS_ID_TOKEN_REQUEST_URL"]
        val pass = environment["ACTIONS_ID_TOKEN_REQUEST_TOKEN"]
        if (url == null || pass == null) throw PrintMessage(noToken(), 1, true)
        val origin = URI(address).run { "$scheme://$authority" }
        val answer =
            send(
                HttpRequest.newBuilder(
                        URI("$url&audience=" + URLEncoder.encode(origin, Charsets.UTF_8))
                    )
                    .header("Authorization", "Bearer $pass")
            )
        return answer.substringAfter("\"value\"").substringAfter('"').substringBefore('"')
    }

    private fun noToken(): String {
        return """
            this computer has no token for $address. For tracks, get one on the computer with the token of the setup:

              OVERDUB_TOKEN=… overdub track token <name of this computer> --server $address

            Put it into ${tokenFile("~")} here, readable only for you. For everything else, set OVERDUB_TOKEN to a token of the app. In GitHub Actions, `permissions: id-token: write` is enough.
            """
            .trimIndent()
    }

    private fun tokenFile(home: String) =
        URI(address).run { "$home/.config/overdub/tokens/$host$path" }

    /** For computers that publish often: `~/.config/overdub/tokens/<host>/<app>`. */
    private fun stored(): String? {
        val home = environment["HOME"] ?: return null
        return File(tokenFile(home))
            .takeIf { it.isFile }
            ?.readText()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun bytesOf(number: Int): ByteArray =
        ByteArray(Int.SIZE_BYTES) { (number shr (8 * (3 - it))).toByte() }

    private companion object {
        val SUCCESS = 200..299
        const val NOT_FOUND = 404
        /** `app` with the key of the app, or `copy` with those of a copy. */
        val CLAIMS = Regex("(app|copy)( [A-Za-z0-9+/]{87}=)* ?")
        /** More than the longest list of builds that a withdrawal leaves out. */
        const val MAX_SAID = 20_000
        /** Everything that leaves a gap, also what Unicode calls a letter or a symbol. */
        val SPACES =
            Regex(
                "(?:[^\\p{L}\\p{M}\\p{N}\\p{P}\\p{S}]|[\u115F\u1160\u2800\u3164\uFFA0\\x{1D159}\\x{13441}\\x{13442}])+"
            )
        /** A server takes one day, and the clock of this computer may be behind. */
        const val MAX_AHEAD = 2L * 24 * 60 * 60 * 1000
    }
}

private fun SigningKey.signed(number: Long, payload: ByteArray): ByteArray =
    SignedUpdate(sign(SignedUpdate.signedPart(number, payload)), number, payload).toByteArray()
