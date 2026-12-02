package al.infinitron.athena.spring.testapp

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName

/** The host's database, as a service connection: ATHENA must find it through the host's JDBC connection details. */
@TestConfiguration(proxyBeanMethods = false)
class Postgres {
    @Bean
    @ServiceConnection
    fun postgresContainer() = PostgreSQLContainer(DockerImageName.parse("postgres:16"))
}
