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
    private val pool =
        HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = url
                // SQLite has one writer at a time, so more connections would only wait for it
                maximumPoolSize = if (isSqlite) 1 else 10
                // most of the time only the loops ask, and others share the database
                minimumIdle = 1
                validationTimeout = 2.seconds.inWholeMilliseconds
                isAutoCommit = false
                if (isSqlite) {
                    // not as SQL: SQLite ignores it inside of a transaction
                    addDataSourceProperty("foreign_keys", "true")
                    addDataSourceProperty("journal_mode", "WAL")
                }
            }
        )

    init {
        pool.connection.use { connection ->
            for (table in SCHEMA.split(";").map(String::trim).filter(String::isNotEmpty)) {
                connection.createStatement().use {
                    it.execute(if (isSqlite) table else table.replace("BLOB", "BYTEA"))
                }
            }
            connection.commit()
        }
    }

    suspend fun <T> use(action: Transaction.() -> T): T =
        withContext(Dispatchers.IO) {
            pool.connection.use { connection ->
                try {
                    Transaction(connection).action().also { connection.commit() }
                } catch (e: Throwable) {
                    connection.rollback()
                    throw e
                }
            }
        }

    /** Whether it answers now. In [use], a connection may take half a minute to come. */
    suspend fun answers(): Boolean =
        withTimeoutOrNull(3.seconds) {
            runInterruptible(Dispatchers.IO) {
                try {
                    pool.connection.use { it.isValid(2) }
                } catch (_: SQLException) {
                    false
                }
            }
        } ?: false

    override fun close() = pool.close()

    private companion object {
        const val SCHEMA =
            """
            CREATE TABLE IF NOT EXISTS apps (
                id TEXT PRIMARY KEY, name TEXT NOT NULL, public_key TEXT NOT NULL, plan TEXT NOT NULL,
                repository TEXT, created_by TEXT NOT NULL, created_at BIGINT NOT NULL);
            CREATE TABLE IF NOT EXISTS rollouts (
                id TEXT PRIMARY KEY, app TEXT NOT NULL REFERENCES apps(id) ON DELETE CASCADE,
                title TEXT NOT NULL, number BIGINT NOT NULL, state TEXT NOT NULL, step INTEGER NOT NULL,
                step_since BIGINT NOT NULL, plan TEXT NOT NULL, reason TEXT,
                created_by TEXT NOT NULL, created_at BIGINT NOT NULL, UNIQUE (app, number));
            CREATE UNIQUE INDEX IF NOT EXISTS one_rollout_at_a_time ON rollouts (app)
                WHERE state IN ('RUNNING', 'WAITING', 'PAUSED');
            CREATE TABLE IF NOT EXISTS files (
                name TEXT NOT NULL, rollout TEXT NOT NULL REFERENCES rollouts(id) ON DELETE CASCADE,
                build TEXT NOT NULL, label TEXT NOT NULL, is_back INTEGER NOT NULL,
                content BLOB NOT NULL, PRIMARY KEY (rollout, build, is_back));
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
            CREATE TABLE IF NOT EXISTS releases (
                app TEXT NOT NULL REFERENCES apps(id) ON DELETE CASCADE, build TEXT NOT NULL,
                name TEXT NOT NULL, target TEXT NOT NULL, PRIMARY KEY (app, build));
            CREATE TABLE IF NOT EXISTS tokens (
                hash TEXT PRIMARY KEY, id TEXT NOT NULL,
                app TEXT NOT NULL REFERENCES apps(id) ON DELETE CASCADE, name TEXT NOT NULL,
                created_at BIGINT NOT NULL, used_at BIGINT);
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
    fun <T> query(sql: String, vararg values: Any?, row: (ResultSet) -> T): List<T> =
        prepared(sql, values).use { statement ->
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(row(rows)) }
            }
        }

    fun count(sql: String, vararg values: Any?): Int =
        query(sql, *values) { it.getInt(1) }.firstOrNull() ?: 0

    /** @return how many rows changed */
    fun run(sql: String, vararg values: Any?): Int =
        prepared(sql, values).use { it.executeUpdate() }

    private fun prepared(sql: String, values: Array<out Any?>) =
        connection.prepareStatement(sql).also { statement ->
            for ((i, value) in values.withIndex()) statement.setObject(i + 1, value)
        }
}

fun ResultSet.longOrNull(column: String): Long? = getLong(column).takeUnless { wasNull() }
