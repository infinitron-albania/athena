package al.infinitron.athena.spring

import org.springframework.boot.autoconfigure.condition.ConditionOutcome
import org.springframework.boot.autoconfigure.condition.SpringBootCondition
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.ConfigurationCondition
import org.springframework.core.type.AnnotatedTypeMetadata

/**
 * True when ATHENA has a database: its own `athena.datasource.url`, or the host's (its JDBC connection details, or its
 * DataSource: Boot always pairs one with connection details, and service connections only show up through it here).
 */
class OnAthenaDatabase : SpringBootCondition(), ConfigurationCondition {

    /** Checked once the host's beans are registered, like @ConditionalOnBean. */
    override fun getConfigurationPhase() = ConfigurationCondition.ConfigurationPhase.REGISTER_BEAN

    override fun getMatchOutcome(context: ConditionContext, metadata: AnnotatedTypeMetadata): ConditionOutcome {
        if (!context.environment.getProperty("athena.datasource.url").isNullOrBlank()) {
            return ConditionOutcome.match("athena.datasource.url is set")
        }
        val factory = context.beanFactory ?: return ConditionOutcome.noMatch("no bean factory")
        val types = listOf("org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails", "javax.sql.DataSource")
        val found = types.any { name ->
            val type = runCatching { Class.forName(name, false, context.classLoader) }.getOrNull()
            type != null && factory.getBeanNamesForType(type, true, false).isNotEmpty()
        }
        return if (found) ConditionOutcome.match("the host has a database")
        else ConditionOutcome.noMatch("no database for ATHENA: its incidents are not stored")
    }
}
