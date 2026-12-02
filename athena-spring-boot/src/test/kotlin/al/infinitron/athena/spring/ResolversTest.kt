package al.infinitron.athena.spring

import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.authentication.AnonymousAuthenticationToken
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.AuthorityUtils
import org.springframework.security.core.context.SecurityContextHolder
import java.net.InetAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ResolversTest {

    @AfterTest
    fun clear() = SecurityContextHolder.clearContext()

    @Test
    fun `remote addr is used, X-Forwarded-For is ignored`() {
        val request = MockHttpServletRequest().apply {
            remoteAddr = "198.51.100.4"
            addHeader("X-Forwarded-For", "1.2.3.4")
            addHeader("CF-Connecting-IP", "5.6.7.8")
        }
        assertEquals(InetAddress.ofLiteral("198.51.100.4"), RemoteAddrClientIpResolver().resolve(request))
    }

    @Test
    fun `an unparsable remote addr is null`() {
        val request = MockHttpServletRequest().apply { remoteAddr = "not-an-ip" }
        assertNull(RemoteAddrClientIpResolver().resolve(request))
    }

    @Test
    fun `the user is the authenticated name`() {
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken.authenticated("user-1", null, AuthorityUtils.NO_AUTHORITIES)
        assertEquals("user-1", SecurityContextUserKeyResolver().resolve(MockHttpServletRequest()))
    }

    @Test
    fun `anonymous and missing authentication give no user`() {
        assertNull(SecurityContextUserKeyResolver().resolve(MockHttpServletRequest()))
        SecurityContextHolder.getContext().authentication =
            AnonymousAuthenticationToken("k", "anonymousUser", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"))
        assertNull(SecurityContextUserKeyResolver().resolve(MockHttpServletRequest()))
    }

    @Test
    fun `an unauthenticated token gives no user`() {
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken.unauthenticated("forged", null)
        assertNull(SecurityContextUserKeyResolver().resolve(MockHttpServletRequest()))
    }
}
