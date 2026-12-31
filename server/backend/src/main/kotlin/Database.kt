package at.quickme.overdub.server

import at.quickme.overdub.SignedUpdate
import at.quickme.overdub.console.State
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * SQLite in a file, or PostgreSQL. Both understand all of the SQL in here, so there is only one.
 * Times are milliseconds, and what nobody searches in is JSON.
 */
class Database(url: String) : AutoCloseable {
    private val isSqlite = url.startsWith("jdbc:sqlite:")
    // SQLite has one writer at a time, so more connections would only wait for it
    private val connections = if (isSqlite) 1 else 10
    private val pool =
        HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = url
                maximumPoolSize = connections
                // most of the time only the loops ask, and others share the database
                minimumIdle = 1
                validationTimeout = 2.seconds.inWholeMilliseconds
                // Then the database is away: nobody waits here for a connection that others have,
                // see [working]. A device asks again at its next start.
                connectionTimeout = 5.seconds.inWholeMilliseconds
                isAutoCommit = false
                if (isSqlite) {
                    // not as SQL: SQLite ignores it inside of a transaction
                    addDataSourceProperty("foreign_keys", "true")
                    addDataSourceProperty("journal_mode", "WAL")
                } else {
                    // Files come as they are from the first time on. As text, which is what the
                    // driver begins with, one takes three times its size.
                    addDataSourceProperty("prepareThreshold", "-1")
                }
            }
        )

    init {
        pool.connection.use { connection ->
            connection.migrate()
            for (table in SCHEMA.split(";").map(String::trim).filter(String::isNotEmpty)) {
                connection.createStatement().use {
                    it.execute(if (isSqlite) table else table.replace("BLOB", "BYTEA"))
                }
            }
            connection.commit()
            // each time some of them, or a server that is stopped while it starts would never end
            while (Transaction(connection).rejectSome() > 0) connection.commit()
        }
    }

    /**
     * Updates that this version would not take: those with a flag that no app knows, and those with
     * a number that is far ahead. An earlier server took them, and then no number was higher:
     * whoever had stolen a key could stop its owner that way. They stay, so that the owner sees
     * what has happened. With a negative number nobody gets them, and they block nothing.
     */
    private fun Transaction.rejectSome(): Int {
        // while one server replaces another, two may start at once and choose the same numbers
        if (!isSqlite) run("LOCK TABLE rollouts IN SHARE ROW EXCLUSIVE MODE")
        val time = System.currentTimeMillis()
        // The clock of the server may be behind now, but was right when it took the update.
        val rejected =
            query(
                """SELECT id, number, app FROM rollouts WHERE number >= ?
                OR number > ? AND number > created_at + ?
                OR number < 0 AND (state <> ? OR reason IS NULL) LIMIT 1000""",
                SignedUpdate.BACK,
                time + MAX_AHEAD,
                MAX_AHEAD,
                State.REPLACED.name,
            ) {
                Triple(it.getString(1), it.getLong(2), it.getString(3))
            }
        for ((id, number, app) in rejected) {
            // Its own may be taken: an earlier server that ran in between took the same update once
            // more. None ever took one from here to 0, so there is always room.
            val free =
                one(
                    """SELECT number + 1 AS free FROM rollouts WHERE app = ? AND number BETWEEN ? AND -1
                    ORDER BY number DESC LIMIT 1""",
                    app,
                    -SignedUpdate.BACK,
                ) {
                    it.getLong("free")
                } ?: -SignedUpdate.BACK
            val why =
                if (number in 0 until SignedUpdate.BACK)
                    "its number $number is far ahead, and nothing could follow it"
                else "no app knows what its number $number means"
            run(
                "UPDATE rollouts SET number = ?, state = ?, reason = ? WHERE id = ?",
                if (number > 0) free else number,
                State.REPLACED.name,
                "Rejected, nobody gets it: $why. If it is not yours, somebody has your key.",
                id,
            )
            run(
                "INSERT INTO events (rollout, happened_at, who, what) VALUES (?, ?, NULL, ?)",
                id,
                time,
                "rejected",
            )
        }
        return rejected.size
    }

    /**
     * Tables from before there were tracks. The way back to an older server needs a backup: it
     * wants its index on [ONE_AT_A_TIME] again, and that fails as soon as two tracks are active.
     */
    private fun Connection.migrate() {
        fun has(table: String, column: String) =
            metaData.getColumns(null, schema, table, column).use { it.next() }
        fun execute(sql: String) = createStatement().use { it.execute(sql) }
        if (!has("rollouts", "id")) return
        if (!has("rollouts", "track")) {
            execute("ALTER TABLE rollouts ADD COLUMN track TEXT NOT NULL DEFAULT 'main'")
            execute("ALTER TABLE rollouts ADD COLUMN feed TEXT NOT NULL DEFAULT ''")
            while (true) {
                val feeds =
                    Transaction(this).query(
                        """SELECT r.id, f.build FROM rollouts r JOIN files f ON f.rollout = r.id
                        WHERE r.feed = '' AND r.id IN (SELECT rollout FROM apks) LIMIT 1000"""
                    ) {
                        it.getString(1) to it.getString(2)
                    }
                if (feeds.isEmpty()) break
                for ((rollout, feed) in feeds) Transaction(this)
                    .run(
                        "UPDATE rollouts SET track = ?, feed = ? WHERE id = ?",
                        feed.substringAfterLast('/'),
                        feed,
                        rollout,
                    )
            }
        }
        if (!has("apps", "key_since"))
            execute("ALTER TABLE apps ADD COLUMN key_since BIGINT NOT NULL DEFAULT 0")
        if (!has("tokens", "tracks_only"))
            execute("ALTER TABLE tokens ADD COLUMN tracks_only INTEGER NOT NULL DEFAULT 0")
        if (!has("tokens", "signing_key")) execute("ALTER TABLE tokens ADD COLUMN signing_key TEXT")
        execute("DROP INDEX IF EXISTS $ONE_AT_A_TIME")
    }

    /**
     * Threads of their own, one for each connection. Whoever has to wait needs none, and without
     * the database all others go on: they send pages and files, and [answers] says how it is.
     */
    private val working = Dispatchers.IO.limitedParallelism(connections)
    private val asking = Dispatchers.IO.limitedParallelism(2)

    suspend fun <T> use(action: Transaction.() -> T): T =
        withContext(working) {
            pool.connection.use { connection ->
                try {
                    Transaction(connection).action().also { connection.commit() }
                } catch (e: Throwable) {
                    connection.rollback()
                    throw e
                }
            }
        }

    /** Whether it answers now. In [use], a connection may take some seconds to come. */
    suspend fun answers(): Boolean =
        withTimeoutOrNull(3.seconds) {
            runInterruptible(asking) {
                try {
                    pool.connection.use { it.isValid(2) }
                } catch (_: SQLException) {
                    false
                }
            }
        } ?: false

    override fun close() = pool.close()

    private companion object {
        const val ONE_AT_A_TIME = "one_rollout_at_a_time"
        const val SCHEMA =
            """
            CREATE TABLE IF NOT EXISTS apps (
                id TEXT PRIMARY KEY, name TEXT NOT NULL, public_key TEXT NOT NULL, plan TEXT NOT NULL,
                repository TEXT, created_by TEXT NOT NULL, created_at BIGINT NOT NULL,
                key_since BIGINT NOT NULL DEFAULT 0);
            CREATE TABLE IF NOT EXISTS rollouts (
                id TEXT PRIMARY KEY, app TEXT NOT NULL REFERENCES apps(id) ON DELETE CASCADE,
                title TEXT NOT NULL, number BIGINT NOT NULL, state TEXT NOT NULL, step INTEGER NOT NULL,
                step_since BIGINT NOT NULL, plan TEXT NOT NULL, reason TEXT,
                created_by TEXT NOT NULL, created_at BIGINT NOT NULL,
                track TEXT NOT NULL DEFAULT 'main', feed TEXT NOT NULL DEFAULT '',
                UNIQUE (app, number));
            CREATE UNIQUE INDEX IF NOT EXISTS one_rollout_per_track ON rollouts (app, track, feed)
                WHERE state IN ('RUNNING', 'WAITING', 'PAUSED');
            CREATE INDEX IF NOT EXISTS rollouts_by_feed ON rollouts (app, track, feed, number);
            CREATE TABLE IF NOT EXISTS tracks (
                app TEXT NOT NULL REFERENCES apps(id) ON DELETE CASCADE, name TEXT NOT NULL,
                branch TEXT NOT NULL, title TEXT NOT NULL, pull INTEGER, commit_id TEXT NOT NULL,
                changes INTEGER NOT NULL, machine TEXT NOT NULL, updated_at BIGINT NOT NULL,
                ended_at BIGINT, PRIMARY KEY (app, name));
            CREATE TABLE IF NOT EXISTS signing (
                app TEXT PRIMARY KEY REFERENCES apps(id) ON DELETE CASCADE, package TEXT NOT NULL,
                version_code BIGINT NOT NULL, certificate TEXT NOT NULL, public_key TEXT NOT NULL,
                secret TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS files (
                name TEXT NOT NULL, rollout TEXT NOT NULL REFERENCES rollouts(id) ON DELETE CASCADE,
                build TEXT NOT NULL, label TEXT NOT NULL, is_back INTEGER NOT NULL,
                content BLOB NOT NULL, PRIMARY KEY (rollout, build, is_back));
            CREATE INDEX IF NOT EXISTS files_by_build ON files (build);
            CREATE TABLE IF NOT EXISTS apks (
                rollout TEXT PRIMARY KEY REFERENCES rollouts(id) ON DELETE CASCADE,
                name TEXT NOT NULL, size BIGINT NOT NULL, version_code BIGINT NOT NULL, certificate TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS apk_parts (
                rollout TEXT NOT NULL REFERENCES apks(rollout) ON DELETE CASCADE,
                part INTEGER NOT NULL, content BLOB NOT NULL, PRIMARY KEY (rollout, part));
            CREATE TABLE IF NOT EXISTS devices (
                app TEXT NOT NULL REFERENCES apps(id) ON DELETE CASCADE, id TEXT NOT NULL,
                build TEXT NOT NULL, platform TEXT NOT NULL, number BIGINT NOT NULL,
                seen_at BIGINT NOT NULL, measured_at BIGINT NOT NULL, PRIMARY KEY (app, id));
            CREATE INDEX IF NOT EXISTS devices_by_build ON devices (app, build, seen_at);
            CREATE TABLE IF NOT EXISTS offers (
                rollout TEXT NOT NULL REFERENCES rollouts(id) ON DELETE CASCADE, device TEXT NOT NULL,
                build TEXT NOT NULL, offered_at BIGINT NOT NULL, running_at BIGINT, worked_at BIGINT,
                failed_at BIGINT, PRIMARY KEY (rollout, device));
            CREATE TABLE IF NOT EXISTS crashes (
                rollout TEXT NOT NULL REFERENCES rollouts(id) ON DELETE CASCADE, device TEXT NOT NULL,
                trace TEXT NOT NULL, crashed_at BIGINT NOT NULL, PRIMARY KEY (rollout, device));
            CREATE TABLE IF NOT EXISTS signals (
                rollout TEXT NOT NULL REFERENCES rollouts(id) ON DELETE CASCADE, name TEXT NOT NULL,
                has_update INTEGER NOT NULL, amount BIGINT NOT NULL,
                PRIMARY KEY (rollout, name, has_update));
            CREATE TABLE IF NOT EXISTS events (
                rollout TEXT NOT NULL REFERENCES rollouts(id) ON DELETE CASCADE,
                happened_at BIGINT NOT NULL, who TEXT, what TEXT NOT NULL);
            CREATE INDEX IF NOT EXISTS events_by_rollout ON events (rollout);
            CREATE TABLE IF NOT EXISTS releases (
                app TEXT NOT NULL REFERENCES apps(id) ON DELETE CASCADE, build TEXT NOT NULL,
                name TEXT NOT NULL, target TEXT NOT NULL, PRIMARY KEY (app, build));
            CREATE TABLE IF NOT EXISTS release_files (
                app TEXT NOT NULL REFERENCES apps(id) ON DELETE CASCADE, name TEXT NOT NULL,
                content BLOB NOT NULL, created_at BIGINT NOT NULL, PRIMARY KEY (app, name));
            CREATE TABLE IF NOT EXISTS tokens (
                hash TEXT PRIMARY KEY, id TEXT NOT NULL,
                app TEXT NOT NULL REFERENCES apps(id) ON DELETE CASCADE, name TEXT NOT NULL,
                created_at BIGINT NOT NULL, used_at BIGINT,
                tracks_only INTEGER NOT NULL DEFAULT 0, signing_key TEXT);
            CREATE TABLE IF NOT EXISTS hooks (
                app TEXT PRIMARY KEY REFERENCES apps(id) ON DELETE CASCADE, address TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS messages (
                id TEXT PRIMARY KEY, rollout TEXT NOT NULL REFERENCES rollouts(id) ON DELETE CASCADE,
                event TEXT NOT NULL, reason TEXT NOT NULL, created_at BIGINT NOT NULL,
                tries INTEGER NOT NULL, next_at BIGINT, problem TEXT);
            CREATE TABLE IF NOT EXISTS sessions (
                id TEXT PRIMARY KEY, secret TEXT NOT NULL, expires_at BIGINT NOT NULL)
            """
    }
}

/** Everything in one [Database.use] happens, or nothing. */
class Transaction(private val connection: Connection) {
    /**
     * All rows are in memory at the same time, and devices or somebody with a stolen token decide
     * how many there are. So [sql] needs a LIMIT, see `LimitsTest`. For a single row there is
     * [one].
     */
    fun <T> query(sql: String, vararg values: Any?, row: (ResultSet) -> T): List<T> =
        prepared(sql, values).use { statement ->
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(row(rows)) }
            }
        }

    /** The first row, null if there is none. */
    fun <T> one(sql: String, vararg values: Any?, row: (ResultSet) -> T): T? =
        prepared(sql, values).use { statement ->
            statement.maxRows = 1
            statement.executeQuery().use { rows -> if (rows.next()) row(rows) else null }
        }

    fun count(sql: String, vararg values: Any?): Int = one(sql, *values) { it.getInt(1) } ?: 0

    /** @return how many rows changed */
    fun run(sql: String, vararg values: Any?): Int =
        prepared(sql, values).use { it.executeUpdate() }

    private fun prepared(sql: String, values: Array<out Any?>) =
        connection.prepareStatement(sql).also { statement ->
            for ((i, value) in values.withIndex()) statement.setObject(i + 1, value)
        }
}

fun ResultSet.longOrNull(column: String): Long? = getLong(column).takeUnless { wasNull() }
