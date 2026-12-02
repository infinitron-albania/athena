package al.infinitron.athena.spring

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse

/**
 * Writes the body of a refused request. The filter has already set status 429 and `Retry-After`. A host replaces it to
 * answer in its own error format.
 */
fun interface RateLimitResponder {
    fun reject(request: HttpServletRequest, response: HttpServletResponse, rule: AthenaProperties.Rule, retryAfterSeconds: Long)
}

/** An RFC 9457 problem. */
class ProblemJsonResponder : RateLimitResponder {
    override fun reject(request: HttpServletRequest, response: HttpServletResponse, rule: AthenaProperties.Rule, retryAfterSeconds: Long) {
        response.contentType = "application/problem+json"
        response.characterEncoding = "UTF-8"
        response.writer.write(
            """{"type":"about:blank","title":"Too Many Requests","status":429,"detail":"Too many requests, try again later"}""",
        )
    }
}
