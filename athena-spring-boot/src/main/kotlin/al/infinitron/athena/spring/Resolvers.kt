package al.infinitron.athena.spring

import jakarta.servlet.http.HttpServletRequest
import org.springframework.security.authentication.AnonymousAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import java.net.InetAddress

/** The client's address. */
fun interface ClientIpResolver {
    fun resolve(request: HttpServletRequest): InetAddress?
}

/**
 * `request.remoteAddr`. Right whenever the servlet container already resolved the client IP from a trusted proxy (for
 * Tomcat: `server.forward-headers-strategy: native`). Never reads `X-Forwarded-For` itself: a header the client can
 * write would let an attacker dodge a limit or get someone else's IP recorded.
 */
class RemoteAddrClientIpResolver : ClientIpResolver {
    override fun resolve(request: HttpServletRequest): InetAddress? =
        runCatching { InetAddress.ofLiteral(request.remoteAddr) }.getOrNull()
}

/** The verified user a request belongs to, or null. Must never trust anything the client sent unverified. */
fun interface UserKeyResolver {
    fun resolve(request: HttpServletRequest): String?
}

/**
 * The name of the authenticated, non-anonymous Spring Security authentication. The user filter runs after the security
 * filter chain, so the authentication there was verified (an invalid token never gets this far).
 */
class SecurityContextUserKeyResolver : UserKeyResolver {
    override fun resolve(request: HttpServletRequest): String? {
        val auth = SecurityContextHolder.getContext().authentication ?: return null
        if (!auth.isAuthenticated || auth is AnonymousAuthenticationToken) return null
        return auth.name
    }
}

/** Without Spring Security: the servlet container's user principal. */
class PrincipalUserKeyResolver : UserKeyResolver {
    override fun resolve(request: HttpServletRequest): String? = request.userPrincipal?.name
}
