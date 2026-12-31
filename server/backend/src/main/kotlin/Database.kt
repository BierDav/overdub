package at.quickme.overdub.server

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
                // commits what the pool asks by itself. Without it, a connection whose first
                // transaction fails loses connectionInitSql.
                isIsolateInternalQueries = true
                if (isSqlite) {
                    // not as SQL: SQLite ignores it inside of a transaction
                    addDataSourceProperty("foreign_keys", "true")
                    addDataSourceProperty("journal_mode", "WAL")
                } else {
                    // Files come as they are from the first time on. As text, which is what the
                    // driver begins with, one takes three times its size.
                    addDataSourceProperty("prepareThreshold", "-1")
                    // It would keep a plan from when there was little. And to compile one that it
                    // thinks is expensive takes longer than any query here.
                    connectionInitSql = "SET plan_cache_mode = force_custom_plan; SET jit = off"
                }
            }
        )

    init {
        pool.connection.use { connection ->
            connection.shorten()
            connection.migrate()
            for (table in SCHEMA.split(";").map(String::trim).filter(String::isNotEmpty)) {
                connection.createStatement().use {
                    it.execute(dialect(table))
                }
            }
            connection.commit()
        }
    }

    /**
     * beta.9 has taken a name and a build of any length, and SQLite reads all of a text whenever a
     * query touches it. So somebody could slow everything down. At every start, because an earlier
     * server may have run in between. No app has such a build.
     *
     * One rollout at a time: it can be gigabytes, and a start that was stopped goes on there.
     * Before the tables get a new index, which would only copy the builds. Once through all of them
     * and not again: with PostgreSQL, somebody can still upload more to an earlier server.
     */
    private fun Connection.shorten() {
        if (!has("files", "build")) return
        val transaction = Transaction(this)
        var last = ""
        do {
            val rollouts =
                transaction.query(
                    """SELECT DISTINCT rollout FROM files WHERE rollout > ? AND
                    (octet_length(build) > $MAX_BUILD OR $IS_BAD_LABEL) ORDER BY rollout LIMIT $AT_ONCE""",
                    last,
                ) {
                    it.getString(1)
                }
            for (id in rollouts) {
                transaction.run(
                    "DELETE FROM files WHERE rollout = ? AND octet_length(build) > $MAX_BUILD",
                    id,
                )
                // never empty: that is the name of the shipped app
                transaction.run(
                    """UPDATE files SET label = coalesce(nullif(substr(label, 1, $MAX_LABEL), ''), 'without a name')
                    WHERE rollout = ? AND ($IS_BAD_LABEL)""",
                    id,
                )
                commit()
                last = id
            }
        } while (rollouts.size == AT_ONCE)
        commit()
    }

    private fun Connection.has(table: String, column: String) =
        metaData.getColumns(null, schema, table, column).use { it.next() }

    /**
     * Tables from before there were tracks. The way back to an older server needs a backup: it
     * wants its index on [ONE_AT_A_TIME] again, and that fails as soon as two tracks are active.
     */
    private fun Connection.migrate() {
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
        if (!has("apps", "key_since")) {
            execute("ALTER TABLE apps ADD COLUMN key_since BIGINT NOT NULL DEFAULT 0")
            // The key may have been changed there already. So everything from before is older than
            // what comes now, also if the clock was ahead.
            execute("UPDATE apps SET key_since = 1")
        }
        if (!has("rollouts", "key_since")) {
            execute("ALTER TABLE rollouts ADD COLUMN key_since BIGINT")
            execute(dialect("ALTER TABLE rollouts ADD COLUMN $PLACE"))
        }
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

    /**
     * SQLite can add only a column that it computes each time, PostgreSQL only one that it keeps.
     */
    private fun dialect(sql: String) =
        if (isSqlite) sql else sql.replace("BLOB", "BYTEA").replace(" VIRTUAL", " STORED")

    private companion object {
        const val ONE_AT_A_TIME = "one_rollout_at_a_time"
        /** The feed of an APK is the longest. */
        const val MAX_BUILD = 1_000
        const val AT_ONCE = 1_000
        /** For SQLite a text ends at a zero byte, so one that begins with it looks empty. */
        const val IS_BAD_LABEL =
            "octet_length(label) > ${4 * MAX_LABEL} OR octet_length(label) > 0 AND substr(label, 1, 1) = ''"

        /**
         * Apps compare the keys of two updates first and their numbers only after that, and so does
         * everything here: by `place` and then by `number`. The place is the time since when the
         * app has had the key of the rollout, see `apps.key_since`.
         *
         * An earlier server leaves `key_since` empty, also while this one already runs. Then the
         * place is 0, before every key that was changed since. Or it is -1, if the number is more
         * than a day ahead of the time when the server took it: nobody gets that one, and nothing
         * has to be higher.
         */
        const val PLACE =
            "place BIGINT GENERATED ALWAYS AS (coalesce(key_since, " +
                "CASE WHEN number <= created_at + $MAX_AHEAD THEN 0 ELSE -1 END)) VIRTUAL"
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
                key_since BIGINT, $PLACE, UNIQUE (app, number));
            CREATE UNIQUE INDEX IF NOT EXISTS one_rollout_per_track ON rollouts (app, track, feed)
                WHERE state IN ('RUNNING', 'WAITING', 'PAUSED');
            CREATE INDEX IF NOT EXISTS rollouts_by_feed ON rollouts (app, track, feed, place, number);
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
            CREATE INDEX IF NOT EXISTS files_by_build ON files (build, name);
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
            CREATE TABLE IF NOT EXISTS key_copies (
                id TEXT PRIMARY KEY, app TEXT REFERENCES apps(id) ON DELETE SET NULL,
                app_id TEXT NOT NULL, app_name TEXT NOT NULL, app_since BIGINT NOT NULL,
                repository TEXT, owner TEXT NOT NULL, content TEXT NOT NULL, who TEXT NOT NULL,
                by_token INTEGER NOT NULL, created_at BIGINT NOT NULL, removed_at BIGINT, removed_by TEXT);
            CREATE INDEX IF NOT EXISTS key_copies_by_app ON key_copies (app);
            CREATE INDEX IF NOT EXISTS key_copies_by_removed ON key_copies (app_id, app_since);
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

    val isPostgres: Boolean
        get() = connection.metaData.databaseProductName == "PostgreSQL"

    /**
     * A query in the [action] reads each table at most once, if it [isNeeded].
     *
     * PostgreSQL plans with what it has counted some time ago. If somebody has left very many rows
     * since then, it still expects one, and compares all rollouts with all files. That takes
     * minutes. No count is safe from that: a new index makes an old one look fresh, and so do the
     * rows of another app. So it must never plan like that where there can be many. SQLite does
     * not.
     *
     * Only for these queries: others find a few rows in a table that is far larger.
     */
    fun <T> readOnce(isNeeded: Boolean = true, action: () -> T): T {
        if (!isNeeded || !isPostgres) return action()
        run("SET LOCAL enable_nestloop = off")
        return action().also { run("SET LOCAL enable_nestloop = on") }
    }

    private fun prepared(sql: String, values: Array<out Any?>) =
        connection.prepareStatement(sql).also { statement ->
            for ((i, value) in values.withIndex()) statement.setObject(i + 1, value)
        }
}

fun ResultSet.longOrNull(column: String): Long? = getLong(column).takeUnless { wasNull() }
