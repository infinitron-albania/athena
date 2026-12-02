package al.infinitron.athena.spring

import org.springframework.boot.autoconfigure.condition.ConditionOutcome
import org.springframework.boot.autoconfigure.condition.SpringBootCondition
import org.springframework.context.annotation.ConditionContext
import org.springframework.core.type.AnnotatedTypeMetadata

/** True when ATHENA has a database: its own `athena.datasource.url`, or the host's JDBC connection details. */
class OnAthenaDatabase : SpringBootCondition() {
    override fun getMatchOutcome(context: ConditionContext, metadata: AnnotatedTypeMetadata): ConditionOutcome {
        if (!context.environment.getProperty("athena.datasource.url").isNullOrBlank()) {
            return ConditionOutcome.match("athena.datasource.url is set")
        }
        val names = context.beanFactory?.getBeanNamesForType(
            Class.forName("org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails", false, context.classLoader),
            true, false,
        ).orEmpty()
        return if (names.isNotEmpty()) ConditionOutcome.match("the host has JDBC connection details")
        else ConditionOutcome.noMatch("no database for ATHENA: its incidents are not stored")
    }
}
