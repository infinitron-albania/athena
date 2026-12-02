package al.infinitron.athena.spring.store

import al.infinitron.athena.spring.AthenaProperties
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import org.slf4j.LoggerFactory
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails

/** ATHENA's own small pool. Never a `DataSource` bean, so the host's single DataSource stays the only one. */
object AthenaDataSource {

    fun create(props: AthenaProperties.DataSource, host: JdbcConnectionDetails?): HikariDataSource {
        val config = HikariConfig().apply {
            poolName = "athena"
            jdbcUrl = props.url ?: host?.jdbcUrl ?: error("ATHENA has no database: set athena.datasource.url or spring.datasource.*")
            username = props.username ?: host?.username.takeIf { props.url == null }
            password = props.password ?: host?.password.takeIf { props.url == null }
            maximumPoolSize = props.poolSize
            minimumIdle = 0
            connectionTimeout = 2_000
            validationTimeout = 1_000
            // Do not fail at startup when the database is unreachable: ATHENA must never stop the host from starting.
            initializationFailTimeout = -1
        }
        return HikariDataSource(config)
    }
}

/** The pool plus the schema migration, run once, lazily (the database may be down at startup). */
class AthenaStorage(val dataSource: HikariDataSource, private val migrate: Boolean) : AutoCloseable {

    private val log = LoggerFactory.getLogger(AthenaStorage::class.java)

    @Volatile private var ready = !migrate

    /** Migrates on first use; throws while the database is unreachable, so the caller retries later. */
    fun ensureReady() {
        if (ready) return
        synchronized(this) {
            if (ready) return
            Flyway.configure()
                .dataSource(dataSource)
                .schemas("athena")
                .table("flyway_schema_history")
                .locations("classpath:athena/db/migration")
                .load()
                .migrate()
            ready = true
            log.info("ATHENA schema is ready")
        }
    }

    override fun close() = dataSource.close()
}
