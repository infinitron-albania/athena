package al.infinitron.athena.spring.testapp

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.context.annotation.Bean
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.security.web.SecurityFilterChain
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.Date
import javax.crypto.spec.SecretKeySpec

/** A tiny host application: a public login, a health check, and an API that needs a bearer token. */
@SpringBootApplication
class TestApp {

    @Bean
    fun jwtDecoder(): JwtDecoder = NimbusJwtDecoder.withSecretKey(SecretKeySpec(SECRET.toByteArray(), "HmacSHA256")).build()

    @Bean
    fun security(http: HttpSecurity): SecurityFilterChain = http
        .csrf { it.disable() }
        .authorizeHttpRequests {
            it.requestMatchers("/auth/login", "/health").permitAll()
            it.anyRequest().authenticated()
        }
        .oauth2ResourceServer { rs -> rs.jwt { } }
        .build()

    companion object {
        const val SECRET = "a-test-secret-that-is-long-enough-for-hs256"

        fun token(user: String): String = SignedJWT(
            JWSHeader(JWSAlgorithm.HS256),
            JWTClaimsSet.Builder().subject(user).expirationTime(Date.from(Instant.now().plusSeconds(600))).build(),
        ).apply { sign(MACSigner(SECRET.toByteArray())) }.serialize()
    }
}

@RestController
class TestController {
    @PostMapping("/auth/login") fun login() = mapOf("ok" to true)
    @GetMapping("/health") fun health() = mapOf("status" to "UP")
    @GetMapping("/api/things") fun things() = listOf("a", "b")
}
