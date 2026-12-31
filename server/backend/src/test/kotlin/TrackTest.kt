package at.quickme.overdub.server

import at.quickme.overdub.Overdub
import at.quickme.overdub.SignedUpdate
import at.quickme.overdub.apk.ApkBase
import at.quickme.overdub.apk.ApkDelta
import at.quickme.overdub.apk.ApkInfo
import at.quickme.overdub.apk.ApkRelease
import at.quickme.overdub.apk.TrackInfo
import at.quickme.overdub.apk.trackOf
import at.quickme.overdub.console.App
import at.quickme.overdub.console.State
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.close
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writeInt
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.interfaces.RSAPrivateKey
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json

private const val SHOP = "at.quickme.shop"
private const val BRANCH = "t3/new-camera"
private val TRACK = trackOf(BRANCH)
private const val CODE = 2_000_000_000L

internal class TrackTest : TestServer() {
    private lateinit var trackKey: String
    private lateinit var certificate: String

    /** Of the first setup. It opens the keys, and makes the tokens of the computers. */
    private lateinit var owner: String

    private suspend fun Server.setUp(
        token: String = owner,
        code: Long = CODE,
        id: String = SHOP,
        query: String = "",
    ): HttpResponse {
        val keystore = java.util.Base64.getEncoder().encodeToString(testKeystore)
        val setup = SigningSetup(id, code, keystore, "password", "app")
        val answer =
            put(
                "/shop/signing$query",
                Json.encodeToString(setup),
                "Authorization" to "Bearer $token",
            )
        if (answer.status == HttpStatusCode.OK) {
            val keys = Json.decodeFromString<SigningAnswer>(answer.bodyAsText())
            trackKey = keys.publicKey
            certificate = keys.certificate
        }
        return answer
    }

    private suspend fun Server.begin() {
        connect(everybody)
        owner = token()
        assertEquals(HttpStatusCode.OK, setUp().status)
    }

    /** What a computer that builds branches gets. */
    private suspend fun Server.device(with: String = owner): HttpResponse =
        post("/shop/signing/tokens?name=CI", "", "Authorization" to "Bearer $with")

    private fun apk(name: String, main: String = publicKey, track: String = trackKey) =
        testApk(name, main, track)

    private suspend fun Server.uploadApk(
        apk: ByteArray,
        branch: String = BRANCH,
        token: String? = null,
        more: String = "",
    ) =
        post(
            "/shop/tracks/apk?branch=${branch.encoded()}&commit=abcdef0123$more",
            apk,
            "Authorization" to "Bearer ${token ?: device().bodyAsText()}",
        )

    private suspend fun Server.tracks(query: String = ""): List<TrackInfo> =
        TrackInfo.list(get("/shop/tracks$query").bodyAsText())

    /** The signed descriptor that a device gets on a track. */
    private suspend fun Server.offered(track: String, id: Int = 1): ByteArray? {
        val feed = "apk/$SHOP/$track"
        val name = checkIn(id, build = feed)
        return if (name.isEmpty()) null else get("/shop/$feed/$name").bodyAsBytes()
    }

    private fun info(name: String): Pair<File, ApkInfo> {
        val file = Files.createTempFile("main", ".apk").toFile()
        file.writeBytes(apk(name))
        return file to ApkInfo.of(file)
    }

    private suspend fun Server.publishMain(
        channel: String = "main",
        name: String = "good",
        signer: String = certificate,
    ): ApkRelease {
        number += 10
        val (file, info) = info(name)
        val release = info.release(file, signer, channel, number, commit = "abcdef0")
        val metadata = signed(BUILD, number, release.payload())
        val body =
            ByteBuffer.allocate(4).putInt(metadata.size).array() + metadata + file.readBytes()
        val answer = post("/shop/apk", body, "Authorization" to "Bearer ${token()}")
        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
        return release
    }

    @Test
    fun `the server signs the APK of a branch with keys that are not those of Main`() = test {
        begin()
        val answer = uploadApk(apk("good"), more = "&changes=true&title=New+camera")
        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
        assertEquals("https://overdub.test/shop/track/$TRACK", answer.bodyAsText())

        val signed = checkNotNull(offered(TRACK))
        val release = ApkRelease.verify(signed, trackKey)
        assertTrue(runCatching { ApkRelease.verify(signed, publicKey) }.isFailure)
        assertTrue(release.switchable)
        assertEquals(CODE, release.versionCode)
        assertEquals(setOf("00000000000000aa", "00000000000000bb"), release.migrations)
        assertEquals("abcdef0123", release.commit)

        val file = Files.createTempFile("track", ".apk").toFile()
        file.writeBytes(get("/shop/${release.feed}/${release.fileName}").bodyAsBytes())
        release.checkFile(file)
        assertEquals(release.certificate, ApkInfo.certificate(file))

        val track = tracks().single { it.name == TRACK }
        assertEquals("New camera", track.title)
        assertEquals("New camera", track.label, "there is no pull request yet")
        assertEquals("CI", track.machine)
        assertTrue(track.changes)
        assertEquals(release.publishedAt, track.apk?.publishedAt)
    }

    @Test
    fun `a computer sends only what the server does not have`() = test {
        begin()
        val token = device().bodyAsText()
        suspend fun base(token: String) =
            get(
                "/shop/tracks/base?branch=${BRANCH.encoded()}",
                "Authorization" to "Bearer $token",
            )
        assertEquals(HttpStatusCode.Unauthorized, base("wrong").status)
        assertEquals(HttpStatusCode.NotFound, base(token).status, "nothing is there yet")
        assertEquals(HttpStatusCode.OK, uploadApk(apk("good"), "other").status)

        val next = Files.createTempFile("next", ".apk").toFile()
        next.writeBytes(apk("good"))
        // the database needs long for a large APK, so the server keeps a copy
        db.use { run("UPDATE apk_parts SET content = ?", ByteArray(1)) }
        val known = ApkBase.of(base(token).bodyAsText())
        assertTrue(
            known.parts.isNotEmpty(),
            "the signed APK of another branch has the same content",
        )
        val out = ByteArrayOutputStream()
        ApkDelta.write(next, known.parts, out)
        assertTrue(out.size() < next.length() / 2, "${out.size()} of ${next.length()}")
        val hash = ApkRelease.digest(next)
        val damaged =
            uploadApk(out.toByteArray(), more = "&base=${known.id}&sha256=${"0".repeat(64)}")
        assertEquals(HttpStatusCode.BadRequest, damaged.status)
        val gone = uploadApk(out.toByteArray(), more = "&base=none&sha256=$hash")
        assertEquals(HttpStatusCode.Conflict, gone.status)
        val answer = uploadApk(out.toByteArray(), more = "&base=${known.id}&sha256=$hash")
        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
        val name = answer.bodyAsText().substringAfterLast('/')
        val release = ApkRelease.verify(checkNotNull(offered(name)), trackKey)
        val installed = get("/shop/${release.feed}/${release.fileName}").bodyAsBytes()
        next.writeBytes(installed)
        assertEquals(release.sha256, ApkRelease.digest(next))
        next.delete()
        assertEquals(name, release.channel)
    }

    @Test
    fun `an APK that could not find its way back is not signed`() = test {
        begin()
        suspend fun refused(apk: ByteArray, why: String) {
            val answer = uploadApk(apk)
            assertEquals(HttpStatusCode.BadRequest, answer.status, why)
            assertContains(answer.bodyAsText(), why)
        }
        refused(apk("higher"), "versionCode is 2000000001")
        refused(apk("debuggable"), "it is debuggable")
        refused(apk("package"), "it is at.quickme.other")
        refused(apk("server"), "asks another server")
        refused(apk("shizuku"), "uses Shizuku")
        refused(apk("good", main = trackKey), "another publicKey")
        refused(apk("good", track = publicKey), "another trackKey")
        refused(apk("good").copyOf(500), "no complete APK")
        refused("hello".toByteArray(), "no complete APK")
        val main = uploadApk(apk("good"), branch = "main")
        assertContains(main.bodyAsText(), "Main gets its builds")
        assertEquals(listOf("main"), tracks().map { it.name })
        assertNull(offered(TRACK))
    }

    @Test
    fun `a token for tracks reaches no other place, and a job signs nothing`() = test {
        connect(everybody)
        owner = token()
        assertContains(device().bodyAsText(), "no signing key yet")
        assertContains(
            uploadApk("x".toByteArray(), token = owner).bodyAsText(),
            "no signing key yet",
        )
        assertEquals(HttpStatusCode.OK, setUp().status)
        val device = device().bodyAsText()
        assertEquals(HttpStatusCode.Forbidden, setUp(device).status)
        assertEquals(HttpStatusCode.Forbidden, device(with = device).status)

        val main = publish(listOf(signed(BUILD, number)), device)
        assertEquals(HttpStatusCode.Forbidden, main.status, main.bodyAsText())
        val mainApk = post("/shop/apk", "x", "Authorization" to "Bearer $device")
        assertEquals(HttpStatusCode.Forbidden, mainApk.status)

        val job =
            JWT.create()
                .withKeyId("1")
                .withIssuer("https://token.actions.githubusercontent.com")
                .withAudience(settings.address)
                .withClaim("repository", "jane/shop")
                .withExpiresAt(Date(System.currentTimeMillis() + 60_000))
                .sign(Algorithm.RSA256(null, github.private as RSAPrivateKey))
        assertEquals(HttpStatusCode.Forbidden, uploadApk(apk("good"), token = job).status)
        assertEquals(HttpStatusCode.Forbidden, setUp(job).status)
        assertEquals(HttpStatusCode.Forbidden, device(with = job).status)

        assertEquals(HttpStatusCode.OK, uploadApk(apk("good"), token = device).status)
        suspend fun change(what: String) =
            post(
                "/shop/tracks/$what&branch=${BRANCH.encoded()}",
                "",
                "Authorization" to "Bearer $job",
            )
        assertEquals(HttpStatusCode.OK, change("pull?number=42&title=Take+photos").status)
        val named = tracks().single { it.name == TRACK }
        assertEquals("PR #42" to "Take photos", named.label to named.title)
        assertEquals(HttpStatusCode.OK, change("end?x").status)
        assertEquals(listOf("main"), tracks().map { it.name })

        val app = ask<App>("GET", "/apps/shop")
        for (t in app.tokens.filter { it.tracksOnly }) send("DELETE", "/apps/shop/tokens/${t.id}")
        assertEquals(HttpStatusCode.Unauthorized, uploadApk(apk("good"), token = device).status)
    }

    @Test
    fun `computers get the files of the last releases, and only the owner brings them`() = test {
        begin()
        val device = device().bodyAsText()
        suspend fun keep(name: String, content: String, token: String = owner) =
            put("/shop/releases/$name", content, "Authorization" to "Bearer $token").status
        suspend fun read(path: String, token: String = device) =
            get("/shop/releases$path", "Authorization" to "Bearer $token")
        assertEquals("", read("").bodyAsText())
        assertEquals(HttpStatusCode.Forbidden, keep("1.0", "files", device))
        assertEquals(HttpStatusCode.Unauthorized, get("/shop/releases").status)
        assertEquals(HttpStatusCode.Unauthorized, get("/shop/releases/1.0").status)
        for (i in 1..11) assertEquals(HttpStatusCode.OK, keep("1.$i", "files $i"))
        assertEquals(HttpStatusCode.OK, keep("1.2", "other files"))
        assertEquals(
            listOf("1.2") + (11 downTo 3).map { "1.$it" },
            read("").bodyAsText().lines(),
        )
        assertEquals("other files", read("/1.2").bodyAsText())
        assertEquals(HttpStatusCode.NotFound, read("/1.1").status)
        assertEquals(HttpStatusCode.BadRequest, keep(".hidden", "files"))
        assertEquals(HttpStatusCode.BadRequest, keep("1.0", ""))
    }

    @Test
    fun `Main and two branches go on next to each other`() = test {
        begin()
        val update = publish()
        val main = publishMain()
        uploadApk(apk("good"))
        uploadApk(apk("good"), "other")
        val first = ApkRelease.verify(checkNotNull(offered(TRACK)), trackKey)
        val other = ApkRelease.verify(checkNotNull(offered("other")), trackKey)
        assertNotEquals(first.publishedAt, other.publishedAt)
        assertEquals(main, ApkRelease.verify(checkNotNull(offered("main")), publicKey))
        assertEquals(update, device(1), "an APK of Main leaves its update alone")

        uploadApk(apk("good"))
        val second = ApkRelease.verify(checkNotNull(offered(TRACK)), trackKey)
        assertTrue(second.publishedAt > first.publishedAt)
        assertEquals(other, ApkRelease.verify(checkNotNull(offered("other")), trackKey))
        val app = ask<App>("GET", "/apps/shop")
        assertEquals(2, app.rollouts.size, "the console shows only Main there")
        assertEquals(setOf(BRANCH, "other"), app.tracks.map { it.branch }.toSet())
        assertTrue(app.rollouts.all { it.state == State.RUNNING })
    }

    @Test
    fun `an update on a track is signed by the server and stays there`() = test {
        begin()
        suspend fun send(build: String) =
            Overdub.nothing(build).let { file ->
                post(
                    "/shop/tracks/updates?branch=other",
                    ByteBuffer.allocate(8).putInt(1).putInt(file.size).array() + file,
                    "Authorization" to "Bearer ${device().bodyAsText()}",
                )
            }
        val answer = send(BUILD)
        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
        assertEquals(HttpStatusCode.BadRequest, send("no build").status)
        assertNull(device(1), "Main has none")

        val report = "check-in 1\nid ${"1".padStart(32, '0')}\nplatform android"
        val name = post("/shop/track/other/$BUILD/check-in", report).bodyAsText()
        val update = SignedUpdate.of(get("/shop/track/other/$BUILD/$name").bodyAsBytes())
        assertTrue(update.isFrom(trackKey) && !update.isFrom(publicKey))
        assertEquals(update.number, tracks("?build=$BUILD&name=other").single().patch)
        assertNull(tracks("?build=$OTHER&name=other").single().patch)
        val app = ask<App>("GET", "/apps/shop")
        assertEquals(1, app.devices, "a device on a track is none of Main")
    }

    @Test
    fun `whoever leaves a track gets what Main has`() = test {
        begin()
        val main = publish()
        val file = Overdub.nothing(BUILD)
        val body = ByteBuffer.allocate(8).putInt(1).putInt(file.size).array() + file
        val token = "Authorization" to "Bearer ${device().bodyAsText()}"
        assertEquals(
            HttpStatusCode.OK,
            post("/shop/tracks/updates?branch=other", body, token).status,
        )
        val report = "check-in 1\nid ${"1".padStart(32, '0')}\nplatform android"
        val newer = post("/shop/track/other/$BUILD/check-in", report).bodyAsText()
        assertTrue(newer.isNotEmpty())
        assertEquals(main, device(1), "the newer update of the track is none of Main")
        assertEquals(main, tracks("?build=$BUILD").first().patch, "everybody gets it already")
    }

    @Test
    fun `an ended track takes nobody new, and its devices are none of Main`() = test {
        begin()
        uploadApk(apk("good"))
        val number = ApkRelease.verify(checkNotNull(offered(TRACK)), trackKey).publishedAt
        assertEquals(0, ask<App>("GET", "/apps/shop").devices)
        tracks.end("shop", BRANCH)
        assertNull(offered(TRACK, 2))
        val feed = "apk/$SHOP/$TRACK"
        assertEquals(number, device(1, "running $number", build = feed), "it already has it")
    }

    @Test
    fun `Main stays an app that a track can return to`() = test {
        begin()
        suspend fun refused(why: String, name: String = "good", signer: String = certificate) {
            val error = runCatching { publishMain(name = name, signer = signer) }.exceptionOrNull()
            assertContains(error?.message.orEmpty(), why)
        }
        refused("keep the versionCode $CODE", "higher")
        refused("are for $SHOP", "package")
        refused("needs a release build", "debuggable")
        refused("needs the signer that the tracks have", signer = "b".repeat(64))
        publishMain()
        val other = setUp(code = CODE + 1)
        assertEquals(HttpStatusCode.BadRequest, other.status)
        assertContains(other.bodyAsText(), "Main has the versionCode $CODE")
        assertContains(setUp(id = "at.quickme.other").bodyAsText(), "are for $SHOP")
        assertEquals(HttpStatusCode.OK, setUp().status)
    }

    @Test
    fun `an app from before tracks can read what is for it`() = test {
        begin()
        val (file, debug) = info("debuggable")
        val old = debug.release(file, certificate, debug.channel, 1, commit = "abcdef0")
        assertEquals("development", old.channel)
        val text = old.payload().decodeToString()
        assertTrue(listOf("switchable", "migrations", "commit").none { it in text }, text)
        assertEquals("main", info("good").second.channel)
    }

    @Test
    fun `the last finished APK of Main stays for whoever needs it`() = test {
        begin()
        val first = publishMain()
        val later = List(22) { publishMain() }
        suspend fun set(state: State, of: List<ApkRelease>) = db.use {
            for (release in of) run(
                "UPDATE rollouts SET state = ? WHERE number = ?",
                state.name,
                release.publishedAt,
            )
        }
        set(State.DONE, listOf(first))
        set(State.REPLACED, later.dropLast(1))
        set(State.PAUSED, later.takeLast(1))
        assertEquals(HttpStatusCode.OK, get("/shop/main.apk").status)
        pass(2)
        tracks.cleanUp()
        val left = db.use {
            query("SELECT r.number FROM rollouts r JOIN apks a ON a.rollout = r.id") {
                it.getLong(1)
            }
        }
        assertEquals((later.takeLast(2) + first).map { it.publishedAt }.toSet(), left.toSet())
        assertEquals(HttpStatusCode.OK, get("/shop/main.apk").status)
    }

    @Test
    fun `files go when nobody needs them, and what happened stays`() = test {
        begin()
        val mains = List(3) { publishMain() }
        uploadApk(apk("good"))
        val old = ApkRelease.verify(checkNotNull(offered(TRACK)), trackKey)
        uploadApk(apk("good"))
        val new = ApkRelease.verify(checkNotNull(offered(TRACK)), trackKey)
        suspend fun isThere(release: ApkRelease) =
            get("/shop/${release.feed}/${release.fileName}").status == HttpStatusCode.OK
        suspend fun later(hours: Int) {
            pass(hours)
            tracks.cleanUp()
        }
        // both APKs have the same content here, so the older rollout is what tells them apart
        suspend fun files() = db.use {
            query(
                "SELECT r.number FROM rollouts r JOIN apks a ON a.rollout = r.id ORDER BY r.number"
            ) {
                it.getLong(1)
            }
        }
        tracks.cleanUp()
        assertContains(files(), old.publishedAt, "somebody may be loading it")
        later(2)
        assertEquals(
            (mains.drop(1) + new).map { it.publishedAt }.toSet(),
            files().toSet(),
        )

        assertTrue(tracks.end("shop", BRANCH))
        assertTrue(isThere(new))
        later(25)
        assertTrue(!isThere(new))
        assertNull(offered(TRACK))
        assertTrue(tracks("?name=$TRACK").single().endedAt != null)
        val kept = db.use {
            count("SELECT count(*) FROM rollouts WHERE app = 'shop' AND track = ?", TRACK)
        }
        assertEquals(2, kept)

        assertEquals(HttpStatusCode.OK, uploadApk(apk("good")).status, "it was opened again")
        assertTrue(offered(TRACK) != null)
        later(15 * 24)
        assertTrue(tracks("?name=$TRACK").single().endedAt != null, "it was forgotten")
        assertEquals(mains.last(), ApkRelease.verify(checkNotNull(offered("main")), publicKey))
    }

    @Test
    fun `a track cannot take the name of a channel, nor a channel that of a track`() = test {
        begin()
        publishMain("staff")
        assertContains(uploadApk(apk("good"), "staff").bodyAsText(), "already a channel")
        uploadApk(apk("good"), "beta")
        assertTrue(runCatching { publishMain("beta") }.isFailure)
    }

    @Test
    fun `the page behind a link opens the app or installs Main`() = test {
        begin()
        assertEquals(HttpStatusCode.NotFound, get("/shop/track/nothing").status)
        uploadApk(apk("good"), more = "&title=" + "<script>alert(1)</script>".encoded())
        var page = get("/shop/track/$TRACK").bodyAsText()
        assertContains(page, "href=\"overdub://$SHOP/track/$TRACK\"")
        assertContains(page, "&lt;script&gt;")
        assertTrue("<script" !in page && "main.apk" !in page)
        assertEquals(HttpStatusCode.NotFound, get("/shop/main.apk").status)

        publishMain()
        page = get("/shop/track/$TRACK").bodyAsText()
        assertContains(page, "href=\"/shop/main.apk\"")
        assertContentEquals(apk("good"), get("/shop/main.apk").bodyAsBytes())
        val dev = get("/shop/dev").bodyAsText()
        assertContains(dev, "href=\"overdub://$SHOP/dev/\"")
        assertContains(dev, "<script src=\"/dev-link.js\"></script>")
        assertContains(get("/dev-link.js").bodyAsText(), "location.hash")
        assertEquals(HttpStatusCode.NotFound, get("/other/dev").status)
        tracks.end("shop", BRANCH)
        page = get("/shop/track/$TRACK").bodyAsText()
        assertTrue("overdub://" !in page)

        val links = get("/.well-known/assetlinks.json").bodyAsText()
        assertContains(links, "\"package_name\":\"$SHOP\"")
        assertTrue(Regex("\"([0-9A-F]{2}:){31}[0-9A-F]{2}\"").containsMatchIn(links))
    }

    @Test
    fun `the server can sign only for a token that opens the keys`() = test {
        begin()
        val device = device().bodyAsText()
        assertEquals(HttpStatusCode.OK, uploadApk(apk("good"), token = owner).status)
        assertEquals(HttpStatusCode.OK, uploadApk(apk("good"), token = device).status)
        val other = token()
        val answer = uploadApk(apk("good"), token = other)
        assertEquals(HttpStatusCode.Forbidden, answer.status)
        assertContains(answer.bodyAsText(), "This token cannot sign")
        assertEquals(HttpStatusCode.Forbidden, device(with = other).status)

        // all that somebody with a copy of the database has
        val texts = db.use {
            query("SELECT secret, public_key FROM signing") { it.getString(1) } +
                query("SELECT signing_key FROM tokens WHERE signing_key IS NOT NULL") {
                    it.getString(1)
                }
        }
        assertEquals(3, texts.size)
        val hashes = db.use { query("SELECT hash FROM tokens") { it.getString(1) } }
        for (known in hashes + hashes.map { "signing $it" } + texts) for (text in texts) assertNull(
            Secrets(known).open(text)
        )
    }

    @Test
    fun `another token replaces the keys only on purpose`() = test {
        begin()
        val before = trackKey
        val device = device().bodyAsText()
        assertEquals(HttpStatusCode.OK, setUp().status)
        assertEquals(before, trackKey, "apps in use know it")

        val other = token()
        val refused = setUp(other)
        assertEquals(HttpStatusCode.BadRequest, refused.status)
        assertContains(refused.bodyAsText(), "--replace")
        assertEquals(HttpStatusCode.OK, uploadApk(apk("good"), token = device).status)

        val main = publishMain()

        val body = ByteChannel()
        // the server reads the body after it has opened the keys
        val slow =
            object : ByteReadChannel by body {
                override suspend fun awaitContent(min: Int): Boolean {
                    if (trackKey == before) {
                        val old = apk("good")
                        val answer = setUp(other, query = "?replace=true")
                        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
                        body.writeFully(old)
                        body.close()
                    }
                    return body.awaitContent(min)
                }
            }
        val change = Change("slow", "", "", false)
        val late = runCatching { tracks.uploadApk("shop", device, "CI", change, slow) }
        assertContains(late.exceptionOrNull()?.message.orEmpty(), "The keys of shop are new")
        assertNotEquals(before, trackKey)
        assertNull(offered(TRACK), "the app would refuse it")
        assertNull(tracks("?name=$TRACK").single().apk)
        assertEquals(listOf("main"), tracks().map { it.name })
        assertEquals(main, ApkRelease.verify(checkNotNull(offered("main")), publicKey))
        assertEquals(HttpStatusCode.Unauthorized, uploadApk(apk("good"), token = device).status)
        assertEquals(HttpStatusCode.Forbidden, uploadApk(apk("good"), token = owner).status)
        val new = device(with = other).bodyAsText()
        val answer = uploadApk(apk("good"), token = new)
        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
    }

    /** Whoever has stolen a token can make more with it, and each could keep the owner waiting. */
    @Test
    fun `one button ends all tokens and the uploads that wait with them`() = test {
        begin()
        val made = List(3) { device().bodyAsText() }
        coroutineScope {
            val bodies = List(2) { ByteChannel(autoFlush = true) }
            val others = bodies.map { async { upload(it, owner).status } }
            bodies.forEach { it.writeInt(1) }
            delay(500.milliseconds)
            val waiting = async { uploadApk(apk("good"), token = made[0]).status }
            delay(500.milliseconds)
            assertFalse(waiting.isCompleted)
            assertEquals(HttpStatusCode.NoContent, send("DELETE", "/apps/shop/tokens").status)
            bodies.forEach { it.flushAndClose() }
            assertEquals(HttpStatusCode.Unauthorized, withTimeout(10.seconds) { waiting.await() })
            others.awaitAll()
        }
        for (token in made + owner) assertEquals(
            HttpStatusCode.Unauthorized,
            uploadApk(apk("good"), token = token).status,
        )
        assertEquals(emptyList(), ask<App>("GET", "/apps/shop").tokens)
        assertEquals(HttpStatusCode.OK, publish(listOf(signed(BUILD, 5))).status)
    }
}
