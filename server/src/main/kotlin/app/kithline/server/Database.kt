package app.kithline.server

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import java.nio.file.Files
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.Duration
import javax.sql.DataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.flywaydb.core.Flyway

class Database private constructor(
    private val dataSource: DataSource,
    private val closeActions: List<() -> Unit>,
) : AutoCloseable {

    /** Runs [block] in one transaction on an I/O thread. */
    suspend fun <T> tx(block: Connection.() -> T): T = withContext(Dispatchers.IO) { blockingTx(block) }

    fun <T> blockingTx(block: Connection.() -> T): T = dataSource.connection.use { connection ->
        connection.autoCommit = false
        try {
            val result = connection.block()
            connection.commit()
            result
        } catch (t: Throwable) {
            runCatching { connection.rollback() }
            throw t
        }
    }

    override fun close() = closeActions.forEach { runCatching(it) }

    companion object {
        fun open(config: ServerConfig): Database {
            val closers = mutableListOf<() -> Unit>()
            var url = config.dbUrl
            var user = config.dbUser
            var password = config.dbPassword
            if (url == null) {
                val directory = config.dataDir.resolve("postgres")
                Files.createDirectories(config.dataDir)
                val postgres = EmbeddedPostgres.builder()
                    .setDataDirectory(directory)
                    .setCleanDataDirectory(false)
                    .setServerConfig("listen_addresses", "127.0.0.1")
                    // The default of ten seconds is too short for a busy or slow computer.
                    .setPGStartupWait(Duration.ofMinutes(2))
                    .start()
                closers.add { postgres.close() }
                url = postgres.getJdbcUrl("postgres", "postgres")
                user = "postgres"
                password = ""
            }
            return connect(url, user, password, closers)
        }

        fun connect(url: String, user: String?, password: String?, closers: List<() -> Unit> = emptyList()): Database {
            Flyway.configure().dataSource(url, user, password).load().migrate()
            val pool = HikariDataSource(
                HikariConfig().apply {
                    jdbcUrl = url
                    username = user
                    this.password = password
                    maximumPoolSize = 10
                    poolName = "kithline"
                },
            )
            return Database(pool, listOf<() -> Unit>({ pool.close() }) + closers)
        }
    }
}

private fun PreparedStatement.bind(params: Array<out Any?>) {
    params.forEachIndexed { index, value -> setObject(index + 1, value) }
}

fun <T> Connection.query(sql: String, vararg params: Any?, map: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { statement ->
        statement.bind(params)
        statement.executeQuery().use { rows ->
            buildList { while (rows.next()) add(map(rows)) }
        }
    }

fun <T> Connection.queryOne(sql: String, vararg params: Any?, map: (ResultSet) -> T): T? =
    query(sql, *params, map = map).firstOrNull()

fun Connection.execute(sql: String, vararg params: Any?): Int =
    prepareStatement(sql).use { statement ->
        statement.bind(params)
        statement.executeUpdate()
    }
