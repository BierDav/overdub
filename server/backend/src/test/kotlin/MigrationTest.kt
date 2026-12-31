package at.quickme.overdub.server

import at.quickme.overdub.console.State
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

/** The tables of 0.1.0-beta.5, as far as they have changed since. */
private const val BEFORE =
    """
    CREATE TABLE apps (
        id TEXT PRIMARY KEY, name TEXT NOT NULL, public_key TEXT NOT NULL, plan TEXT NOT NULL,
        repository TEXT, created_by TEXT NOT NULL, created_at BIGINT NOT NULL);
    CREATE TABLE rollouts (
        id TEXT PRIMARY KEY, app TEXT NOT NULL REFERENCES apps(id) ON DELETE CASCADE,
        title TEXT NOT NULL, number BIGINT NOT NULL, state TEXT NOT NULL, step INTEGER NOT NULL,
        step_since BIGINT NOT NULL, plan TEXT NOT NULL, reason TEXT,
        created_by TEXT NOT NULL, created_at BIGINT NOT NULL, UNIQUE (app, number));
    CREATE UNIQUE INDEX one_rollout_at_a_time ON rollouts (app)
        WHERE state IN ('RUNNING', 'WAITING', 'PAUSED');
    CREATE TABLE files (
        name TEXT NOT NULL, rollout TEXT NOT NULL REFERENCES rollouts(id) ON DELETE CASCADE,
        build TEXT NOT NULL, label TEXT NOT NULL, is_back INTEGER NOT NULL,
        content BLOB NOT NULL, PRIMARY KEY (rollout, build, is_back));
    CREATE TABLE apks (
        rollout TEXT PRIMARY KEY REFERENCES rollouts(id) ON DELETE CASCADE,
        name TEXT NOT NULL, size BIGINT NOT NULL, version_code BIGINT NOT NULL, certificate TEXT NOT NULL);
    CREATE TABLE tokens (
        hash TEXT PRIMARY KEY, id TEXT NOT NULL,
        app TEXT NOT NULL REFERENCES apps(id) ON DELETE CASCADE, name TEXT NOT NULL,
        created_at BIGINT NOT NULL, used_at BIGINT);
    """

private const val FEED = "apk/org.test.dev/development"

internal class MigrationTest {
    @Test
    fun `a server from before there were tracks keeps its rollouts and goes on`() = runBlocking {
        val postgres = System.getenv("OVERDUB_TEST_DATABASE")?.let(Settings::jdbc)
        val url =
            if (postgres == null) "jdbc:sqlite:${Files.createTempDirectory("overdub-old")}/old.db"
            else {
                DriverManager.getConnection(postgres).use {
                    it.createStatement()
                        .execute("DROP SCHEMA IF EXISTS old CASCADE; CREATE SCHEMA old")
                }
                "$postgres&currentSchema=old"
            }
        val step = """{"steps":[{"percent":100,"hours":1}],"stop":{"devices":0}}"""
        val bytes = if (postgres == null) "x'00'" else "'\\x00'"
        val rows =
            """
            INSERT INTO apps VALUES ('shop', 'Shop', 'key', '$step', NULL, 'jane', 1);
            INSERT INTO rollouts VALUES ('u', 'shop', 'Fix', 10, 'DONE', 0, 1, '$step', NULL, 'CI', 1);
            INSERT INTO rollouts VALUES ('a', 'shop', 'APK', 20, 'RUNNING', 0, 1, '$step', NULL, 'CI', 1);
            INSERT INTO files VALUES ('u.ovd', 'u', '$BUILD', '1.0', 0, $bytes);
            INSERT INTO files VALUES ('a.ovd', 'a', '$FEED', '2.0', 0, $bytes);
            INSERT INTO apks VALUES ('a', 'a.apk', 1, 7, 'c');
            INSERT INTO tokens VALUES ('hash', 'id', 'shop', 'CI', 1, NULL)
            """
        DriverManager.getConnection(url).use { connection ->
            for (sql in
                (BEFORE + rows).split(";").map(String::trim).filter(String::isNotEmpty)) connection
                .createStatement()
                .use {
                    it.execute(if (postgres == null) sql else sql.replace("BLOB", "BYTEA"))
                }
        }
        // a second start finds everything done
        repeat(2) {
            Database(url).use { db ->
                val rollouts = Rollouts(db) { 100 }
                val device = Report.parse("check-in 1\nid ${"1".padStart(32, '0')}")!!
                assertEquals("u.ovd", rollouts.checkIn("shop", BUILD, device))
                assertEquals("a.ovd", rollouts.checkIn("shop", FEED, device))
                assertEquals(
                    listOf("a" to "development", "u" to "main"),
                    rollouts.all("shop").map { it.id to it.track },
                )
                assertEquals(State.RUNNING, rollouts.all("shop").first().state)
                db.use {
                    assertEquals(0, count("SELECT tracks_only FROM tokens"))
                    // the key may have been changed already, so all of this is older than the next
                    assertEquals(1, count("SELECT key_since FROM apps"))
                    assertEquals(0, count("SELECT max(place) FROM rollouts"))
                    assertEquals(1, count("SELECT count(*) FROM tokens WHERE signing_key IS NULL"))
                    // an update can now go out while the APK does
                    if (count("SELECT count(*) FROM rollouts WHERE id = 'v'") == 0)
                        run(
                            """INSERT INTO rollouts (id, app, title, number, state, step, step_since, plan, created_by, created_at)
                            VALUES ('v', 'shop', 'Next', 5, 'RUNNING', 0, 1, ?, 'CI', 1)""",
                            step,
                        )
                    run("DELETE FROM rollouts WHERE id = 'v'")
                }
            }
        }
    }
}
