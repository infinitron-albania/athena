package al.infinitron.athena.spring

import al.infinitron.athena.KeyType
import org.springframework.http.server.PathContainer
import org.springframework.web.util.pattern.PathPattern
import org.springframework.web.util.pattern.PathPatternParser

/** Finds the rule that applies to a request: the first rule of the given key type whose method and path match. */
class RuleMatcher(rules: List<AthenaProperties.Rule>, exclude: List<String>) {

    private class Compiled(val rule: AthenaProperties.Rule, val methods: Set<String>, val patterns: List<PathPattern>)

    private val parser = PathPatternParser.defaultInstance
    private val compiled = rules.map { r -> Compiled(r, r.methods.map { it.uppercase() }.toSet(), r.paths.map(parser::parse)) }
    private val excluded = exclude.map(parser::parse)

    fun match(keyType: KeyType, method: String, path: String): AthenaProperties.Rule? {
        val container = PathContainer.parsePath(path)
        if (excluded.any { it.matches(container) }) return null
        val upper = method.uppercase()
        return compiled.firstOrNull { c ->
            c.rule.key == keyType && (c.methods.isEmpty() || upper in c.methods) && c.patterns.any { it.matches(container) }
        }?.rule
    }
}
