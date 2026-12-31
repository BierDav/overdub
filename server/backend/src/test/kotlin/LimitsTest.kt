package at.quickme.overdub.server

import at.quickme.overdub.apk.ApkRelease
import at.quickme.overdub.console.App
import at.quickme.overdub.console.Plan
import at.quickme.overdub.console.State
import at.quickme.overdub.console.Step
import at.quickme.overdub.console.Stop
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import kotlin.time.measureTimedValue
import kotlinx.coroutines.runBlocking

/**
 * Anybody can make up devices, and whoever has stolen a key and a token can upload as much as they
 * like. The server has to go on, or nobody could end that key.
 */
internal class LimitsTest : TestServer() {
    private val sources =
        File("src/main/kotlin").listFiles().orEmpty().associate { it.name to it.readText() }

    /** Of one row there is only one, see [Transaction.one]. */
    @Test
    fun `every query has a limit`() {
        val sql =
            Regex("\\bquery\\(\\s*(\"{3}.*?\"{3}|\"SELECT .*?\")", RegexOption.DOT_MATCHES_ALL)
        val all = sources.flatMap { (file, text) ->
            sql.findAll(text).map { "$file: ${it.groupValues[1]}" }
        }
        assertTrue(all.size > 15, "$all")
        assertEquals(emptyList(), all.filter { "LIMIT" !in it })
        // of SQL in a variable, nobody would see it here
        val hidden = Regex("\\bquery\\((?!\\s*\"|name: String|sql: String)")
        assertEquals(emptyList(), sources.filterValues { hidden.containsMatchIn(it) }.keys.toList())
    }

    /** An earlier server has taken names of any length. That of an APK is short. */
    @Test
    fun `no query reads the whole name of an update`() {
        val allowed =
            listOf("substr(f.label", "octet_length(f.label)", "a.size AS size, f.label AS label")
        val rest =
            sources.values
                .flatMap { it.lines() }
                .map { line ->
                    allowed.fold(line) { left, one -> left.replace(one, "") }
                }
        assertEquals(emptyList(), rest.filter { "f.label" in it })
        // without its table it would not be found above
        val hidden = Regex("SELECT .*(?<!AS |substr\\()(?<![.a-z_])label\\b")
        assertEquals(emptyList(), rest.filter { hidden.containsMatchIn(it) })
    }

    @Test
    fun `a long name of an update is cut`() = test {
        connect()
        number += 10
        // the length has two bytes from 128 on
        val name = "a".repeat(300)
        val code =
            UPDATE.replace("05312e342e30", "ac02" + name.toByteArray().toHexString())
                .hexToByteArray()
        val answer = publish(listOf(signed(BUILD, number, code)))
        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
        assertEquals(name.take(200), rollout().builds.single().name)
        assertEquals(200, db.use { count("SELECT max(length(label)) FROM files") })
    }

    @Test
    fun `made-up signals leave room for those of the plan`() = test {
        val stop = Stop(devices = 0, signals = mapOf("sold" to 0.5))
        connect(Plan(listOf(Step(50, hours = 9), Step(100)), stop))
        publish()
        val id = rollout().id
        suspend fun signal(id: Int, names: List<String>) {
            // only what is ten minutes later counts
            device(id)
            time += 700_000
            device(id, *names.map { "signal - 1 $it" }.toTypedArray())
        }
        for (id in 1..12) signal(id, List(1_000) { "x$id-$it" })
        val before = db.use { count("SELECT count(*) FROM signals") }
        assertTrue(before in 1_000..1_100, "$before")
        signal(50, listOf("sold", "y"))
        assertEquals(1, db.use { count("SELECT count(*) FROM signals WHERE name = 'sold'") })
        assertEquals(0, db.use { count("SELECT count(*) FROM signals WHERE name = 'y'") })
        // an earlier server has taken all of them
        db.use {
            repeat(2_000) {
                run(
                    "INSERT INTO signals (rollout, name, has_update, amount) VALUES (?, ?, 0, 9)",
                    id,
                    "z$it",
                )
            }
        }
        val shown = rollout().signals
        assertTrue(shown.size <= 1_004, "${shown.size}")
        assertTrue(shown.single { it.name == "sold" }.without!! > 0, "the plan needs it")
    }

    @Test
    fun `made-up builds leave room for those of the releases`() = test {
        connect()
        device(1)
        repeat(210) { device(1_000 + it, build = it.toString().padStart(16, 'f')) }
        val app = ask<App>("GET", "/apps/shop")
        assertEquals(211, app.devices)
        assertEquals(201, app.releases.size)
        assertEquals("1.4", app.releases.single { it.build == BUILD }.name)
        assertEquals(1, app.releases.single { it.build == BUILD }.devices)
    }

    private suspend fun Server.apk(channel: String): HttpResponse {
        number += 10
        val apk = ByteArray(10)
        val hash = MessageDigest.getInstance("SHA-256").digest(apk).toHexString()
        val release = ApkRelease("a.b", channel, 1, "1", 26, 10, hash, "b".repeat(64), number)
        val metadata = signed(BUILD, number, release.payload())
        val body = ByteBuffer.allocate(4).putInt(metadata.size).array() + metadata + apk
        return post("/shop/apk", body, "Authorization" to "Bearer ${token()}")
    }

    @Test
    fun `a thief cannot take all channels of APKs`() = test {
        connect()
        repeat(100) { assertEquals(HttpStatusCode.OK, apk("x$it").status) }
        assertContains(apk("one-more").bodyAsText(), "100 channels")
        newKey()
        assertEquals(HttpStatusCode.OK, apk("mine").status)
    }

    /** They would hold up a withdrawal, and one that fails would undo what became of the others. */
    @Test
    fun `the timer looks at each rollout alone`() = test {
        connect()
        publish()
        db.use {
            for (i in 0..600) run(
                """INSERT INTO rollouts (id, app, track, feed, title, number, state, step, step_since, plan, created_by, created_at)
                SELECT ?, app, ?, ?, title, ?, state, step, step_since, plan, created_by, created_at
                FROM rollouts WHERE number = ?""",
                "a$i",
                "x$i",
                "apk/a.b/x$i",
                i + 1L,
                number,
            )
            run("UPDATE rollouts SET plan = '' WHERE id = 'a10'")
        }
        assertTrue(runCatching { pass(2) }.isFailure)
        // it is in one batch with the broken one
        assertEquals(
            1,
            db.use { count("SELECT count(*) FROM rollouts WHERE id = 'a0' AND state = 'DONE'") },
        )
        assertEquals(State.DONE, rollout().state)
        db.use { run("DELETE FROM rollouts WHERE id = 'a10'") }
        pass(1)
        val left = db.use { count("SELECT count(*) FROM rollouts WHERE state <> 'DONE'") }
        assertEquals(0, left)
    }

    /** An earlier server has taken any length, and SQLite reads a text to compare it. */
    @Test
    fun `very long names of a thief slow nothing down`() = test {
        connect()
        publish()
        val long = "x".repeat(1_000_000)
        // PostgreSQL stores long texts apart, and most of such builds do not fit into its index
        val isSqlite = System.getenv("OVERDUB_TEST_DATABASE") == null
        db.use {
            for (i in 1..120) {
                run(
                    """INSERT INTO rollouts (id, app, title, number, state, step, step_since, plan, created_by, created_at)
                    SELECT 'x$i', app, title, number - ${2 * i}, 'REPLACED', 0, 1, plan, 'x', created_at
                    FROM rollouts WHERE id NOT LIKE 'x%'"""
                )
                val isBuild = isSqlite && i % 6 == 0
                run(
                    """INSERT INTO files (name, rollout, build, label, is_back, content)
                    SELECT 'x$i', 'x$i', ?, ?, 0, content FROM files WHERE name NOT LIKE 'x%' AND is_back = 0""",
                    if (isBuild) "$BUILD$i$long" else BUILD,
                    if (isBuild) "x" else long,
                )
            }
        }
        // the new server starts
        Database(url).close()
        newKey()
        number += 1_000
        val time = measureTime {
            withdraw()
            for (i in 1..50) assertEquals(number, device(i))
        }
        // some seconds more if each check-in reads them
        assertTrue(time < 5.seconds, "$time")
        val (label, build) =
            db.use {
                count("SELECT max(length(label)) FROM files") to
                    count("SELECT max(length(build)) FROM files")
            }
        assertEquals(200 to BUILD.length, label to build)
    }

    /** SQLite cuts a text at a zero byte, and only the shipped app has no name. */
    @Test
    fun `a very long name never becomes that of the shipped app`() = test {
        if (System.getenv("OVERDUB_TEST_DATABASE") != null) return@test // it takes no zero byte
        connect()
        publish()
        for (length in listOf(3, 10_000)) {
            db.use { run("UPDATE files SET label = ?", "\u0000" + "x".repeat(length)) }
            Database(url).close()
            assertEquals("without a name", rollout().builds.single().name)
        }
        number += 10
        val code = UPDATE.replace("05312e342e30", "0500322e342e").hexToByteArray()
        publish(listOf(signed(BUILD, number, code)))
        assertEquals("2.4.", rollout().builds.single().name)
    }

    /** With PostgreSQL an earlier server may still run, and take the next one meanwhile. */
    @Test
    fun `a thief who goes on uploading does not hold up the start`() = test {
        if (System.getenv("OVERDUB_TEST_DATABASE") != null) return@test // the trigger is for SQLite
        connect()
        publish()
        db.use {
            run(
                """CREATE TRIGGER thief AFTER UPDATE OF label ON files WHEN (SELECT count(*) FROM files) < 500 BEGIN
                INSERT INTO rollouts (id, app, title, number, state, step, step_since, plan, created_by, created_at)
                SELECT '0' || hex(randomblob(9)), app, title, (SELECT min(number) FROM rollouts) - 1, 'REPLACED', 0, 1, plan, 'x', 1
                FROM rollouts WHERE id = NEW.rollout;
                INSERT INTO files (name, rollout, build, label, is_back, content)
                SELECT id, id, NEW.build, OLD.label, 0, NEW.content FROM rollouts ORDER BY number LIMIT 1; END"""
            )
            run("UPDATE files SET label = ? WHERE is_back = 0", "x".repeat(10_000))
        }
        Database(url).close()
        val files = db.use { count("SELECT count(*) FROM files") }
        assertTrue(files < 20, "$files")
    }

    /**
     * PostgreSQL expects what it has counted, and nobody may depend on that. Of the [updates] of a
     * thief, only [forBuild] are for the build of the devices.
     */
    private fun flood(
        updates: Int = 40_000,
        forBuild: Int = updates,
        isUpgrade: Boolean = true,
        then: suspend Server.() -> Unit = {},
        count: suspend Server.() -> Unit,
    ) = test {
        if (System.getenv("OVERDUB_TEST_DATABASE") == null) return@test
        // what other tests have deleted still takes room, and then it does not plan as for a new
        // one
        db.use { run("TRUNCATE apps CASCADE") }
        connect()
        publish(listOf(signed(BUILD, number, update(BUILD))))
        val update = number
        // otherwise it may count in the middle of this
        for (table in listOf("rollouts", "files")) db.use {
            run("ALTER TABLE $table SET (autovacuum_enabled = false)")
        }
        count()
        // an earlier server has taken them, and has none of these
        val indexes = listOf("files_by_build", "rollouts_by_feed")
        db.use {
            if (isUpgrade) for (index in indexes) run("DROP INDEX $index")
            run(
                """INSERT INTO rollouts (id, app, title, number, state, step, step_since, plan, created_by, created_at)
                SELECT 'x' || i, app, title, number - 5 * i, 'DONE', 0, 1, ?, 'x', created_at
                FROM rollouts, generate_series(1, $updates) AS s(i) WHERE app = 'shop'""",
                AT_ONCE,
            )
            run(
                """INSERT INTO files (name, rollout, build, label, is_back, content)
                SELECT 'x' || i, 'x' || i, CASE WHEN i <= $forBuild THEN '$BUILD' ELSE lpad(to_hex(i), 16, '0') END,
                'x', 0, '' FROM generate_series(1, $updates) AS s(i)"""
            )
        }
        // the start makes them, and then the number of rows is right, but all else is old
        Database(url).close()
        val took = mutableListOf<String>()
        suspend fun <T> quickly(
            what: String,
            limit: Duration = 2.seconds,
            action: suspend () -> T,
        ): T {
            val (result, time) = measureTimedValue { action() }
            took += "$what $time"
            println("$what $time")
            assertTrue(time < limit, "$took")
            return result
        }
        // more than once, because the database may keep a plan
        repeat(7) { assertEquals(update, quickly("check-in") { device(1 + it) }) }
        newKey()
        number += 10
        quickly("withdrawal", limit = 10.seconds) { withdraw(more = "&others=stay") }
        repeat(7) { assertEquals(number, quickly("check-in") { device(11 + it) }) }
        then()
    }

    @Test fun `it has counted one update before a new index`() = flood { db.use { run("ANALYZE") } }

    @Test fun `it has never counted`() = flood {}

    @Test
    fun `it has counted those of another app`() = flood {
        others("SELECT 'other' FROM generate_series(1, 300)")
        db.use { run("ANALYZE") }
    }

    @Test
    fun `it has counted many apps with one update each`() =
        flood(forBuild = 900) {
            others("SELECT 'app' || i FROM generate_series(1, 1000) AS s(i)")
            db.use { run("ANALYZE") }
        }

    @Test
    fun `it has a plan from before the flood`() =
        flood(updates = 200_000, forBuild = 900, isUpgrade = false) {

            // until then it plans as if there were more
            db.use { run("ANALYZE") }
            repeat(20) { device(100 + it) }
        }

    @Test
    fun `a connection whose first transaction fails keeps its settings`() = test {
        if (System.getenv("OVERDUB_TEST_DATABASE") == null) return@test
        Database(url).use { fresh ->
            // the first connection is in use, so this one is new
            suspend fun <T> second(action: Transaction.() -> T): T = fresh.use {
                runBlocking { fresh.use(action) }
            }
            assertFailsWith<IllegalStateException> { second { error("it fails") } }
            for ((name, value) in
                listOf("plan_cache_mode" to "force_custom_plan", "jit" to "off")) assertEquals(
                value,
                second { one("SHOW $name") { it.getString(1) } },
            )
        }
    }

    /** A device finds its few offers among millions. */
    @Test
    fun `only the queries about updates read whole tables`() {
        fun Transaction.isOn() = one("SHOW enable_nestloop") { it.getString(1) } == "on"
        flood(
            updates = 2_000,
            then = {
                db.use {
                    assertEquals(number, end("shop", BUILD)?.rollout?.number)
                    assertTrue(isOn())
                    withUpdates("shop")
                    assertTrue(isOn())
                    assertFalse(readOnce { isOn() })
                    assertTrue(isOn())
                }
            },
        ) {}
    }

    /** One update of a build of its own for each row of [apps]. */
    private suspend fun Server.others(apps: String) = db.use {
        run(
            """INSERT INTO apps (id, name, public_key, plan, created_by, created_at)
            SELECT DISTINCT o.id, o.id, public_key, plan, created_by, created_at FROM apps, ($apps) AS o(id)"""
        )
        run(
            """INSERT INTO rollouts (id, app, title, number, state, step, step_since, plan, created_by, created_at)
            SELECT 'o' || row_number() OVER (), o.id, title, row_number() OVER (), 'DONE', 0, 1, plan, 'x', created_at
            FROM rollouts, ($apps) AS o(id)"""
        )
        run(
            """INSERT INTO files (name, rollout, build, label, is_back, content)
            SELECT id, id, lpad(substr(id, 2), 16, 'e'), 'x', 0, '' FROM rollouts WHERE id LIKE 'o%'"""
        )
    }

    /** Two files for each rollout: there are fewer of these, and that is no reason to count. */
    @Test
    fun `no check-in counts all tables again and again`() = test {
        if (System.getenv("OVERDUB_TEST_DATABASE") == null) return@test
        connect()
        publish()
        db.use {
            run(
                """INSERT INTO rollouts (id, app, title, number, state, step, step_since, plan, created_by, created_at)
                SELECT 'x' || i, app, title, number - 5 * i, 'REPLACED', 0, 1, plan, 'x', created_at
                FROM rollouts, generate_series(1, 600) AS s(i)"""
            )
            run(
                """INSERT INTO files (name, rollout, build, label, is_back, content)
                SELECT id, id, '$BUILD', 'x', b, '' FROM rollouts, generate_series(0, 1) AS s(b)
                WHERE id LIKE 'x%'"""
            )
        }
        // whatever another test has left
        db.use { run("ANALYZE") }
        device(1)
        suspend fun counted() = db.use {
            one("SELECT pg_stat_force_next_flush()") {}
            count(
                "SELECT sum(analyze_count) FROM pg_stat_user_tables WHERE relname IN ('files', 'rollouts')"
            )
        }
        val before = counted()
        for (i in 2..20) device(i)
        assertEquals(before, counted())
    }

    /** Each of them has the only connection to SQLite, and the owner waits. */
    @Test
    fun `very many updates of a thief slow nothing down`() = test {
        connect()
        // only one, and without a way back
        publish(listOf(signed(BUILD, number, update(BUILD))))
        val update = number
        // PostgreSQL does that by itself now and then. From here on it expects one of everything.
        if (System.getenv("OVERDUB_TEST_DATABASE") != null) db.use { run("ANALYZE") }
        val many = 40_000
        db.use {
            run(
                """INSERT INTO rollouts (id, app, title, number, state, step, step_since, plan,
                created_by, created_at, key_since)
                WITH RECURSIVE s(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM s WHERE i < $many)
                SELECT 'x' || i, app, title, number + 9 + i, 'REPLACED', 0, 1, plan, 'x', created_at,
                key_since FROM rollouts, s"""
            )
            run(
                """INSERT INTO files (name, rollout, build, label, is_back, content)
                SELECT id, id, '$BUILD', 'x', 0, content FROM rollouts r,
                (SELECT content FROM files LIMIT 1) c WHERE id LIKE 'x%'"""
            )
        }
        // what nobody gets is not lost behind them
        db.use {
            run("UPDATE rollouts SET number = ?, key_since = NULL WHERE id = 'x7'", 1L shl 57)
        }
        val last = ask<App>("GET", "/apps/shop").rollouts.last()
        assertEquals("x7", last.id)
        assertContains(last.reason.orEmpty(), "Nobody gets it")
        // before the owner knows anything
        val before = measureTime { for (i in 151..170) device(i) }
        assertTrue(before < 20.seconds, "$before")
        newKey()
        number = update + 1_000_000
        val time = measureTime {
            withdraw()
            tracks.cleanUp()
            for (i in 1..50) assertEquals(number, device(i))
            // builds that have none, or only the withdrawal
            for (i in 51..100) assertNull(device(i, build = OTHER))
            number += 10
            withdraw(OTHER, more = "&others=stay")
            for (i in 101..150) assertEquals(number, device(i, build = OTHER))
        }
        // a minute or more without that, and a busy computer needs some seconds
        assertTrue(time < 20.seconds, "$time")
    }
}
