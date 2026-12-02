package al.infinitron.athena.spring

import al.infinitron.athena.Athena
import al.infinitron.athena.KeyType
import al.infinitron.athena.limit.BucketStore
import al.infinitron.athena.limit.CaffeineBucketStore
import al.infinitron.athena.report.EventBuffer
import al.infinitron.athena.report.UsageTracker
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

@AutoConfiguration
@ConditionalOnProperty(prefix = "athena", name = ["enabled"], havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(AthenaProperties::class)
class AthenaAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    fun athenaClock(): Clock = Clock.systemUTC()

    @Bean
    @ConditionalOnMissingBean
    fun athenaEventBuffer(props: AthenaProperties) = EventBuffer(props.reporting.queueCapacity)

    @Bean
    @ConditionalOnMissingBean
    fun athenaUsageTracker(clock: Clock) = UsageTracker(clock)

    @Bean
    @ConditionalOnMissingBean
    fun athena(buffer: EventBuffer, clock: Clock) = Athena(buffer, clock)

    @Bean
    @ConditionalOnMissingBean
    fun athenaBucketStore(props: AthenaProperties): BucketStore = CaffeineBucketStore(props.rateLimit.maxKeys)

    @Bean
    @ConditionalOnMissingBean
    fun athenaRuleMatcher(props: AthenaProperties) = RuleMatcher(props.rateLimit.rules, props.rateLimit.exclude)

    @Bean
    @ConditionalOnMissingBean
    fun athenaClientIpResolver(): ClientIpResolver = RemoteAddrClientIpResolver()

    @Bean
    @ConditionalOnMissingBean
    fun athenaRateLimitResponder(): RateLimitResponder = ProblemJsonResponder()

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = ["org.springframework.security.core.context.SecurityContextHolder"])
    class SecurityUsers {
        @Bean
        @ConditionalOnMissingBean
        fun athenaUserKeyResolver(): UserKeyResolver = SecurityContextUserKeyResolver()
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnMissingClass("org.springframework.security.core.context.SecurityContextHolder")
    class PrincipalUsers {
        @Bean
        @ConditionalOnMissingBean
        fun athenaUserKeyResolver(): UserKeyResolver = PrincipalUserKeyResolver()
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    class Filters {

        @Bean
        fun athenaIpRateLimitFilter(
            props: AthenaProperties, matcher: RuleMatcher, store: BucketStore, ips: ClientIpResolver, users: UserKeyResolver,
            responder: RateLimitResponder, athena: Athena, usage: UsageTracker,
        ) = registration(
            RateLimitFilter(KeyType.IP, props, matcher, store, ips, users, responder, athena, usage),
            "athenaIpRateLimitFilter", RateLimitFilter.IP_FILTER_ORDER,
        )

        @Bean
        fun athenaUserRateLimitFilter(
            props: AthenaProperties, matcher: RuleMatcher, store: BucketStore, ips: ClientIpResolver, users: UserKeyResolver,
            responder: RateLimitResponder, athena: Athena, usage: UsageTracker,
        ) = registration(
            RateLimitFilter(KeyType.USER, props, matcher, store, ips, users, responder, athena, usage),
            "athenaUserRateLimitFilter", RateLimitFilter.USER_FILTER_ORDER,
        )

        private fun registration(filter: RateLimitFilter, name: String, order: Int) =
            FilterRegistrationBean(filter).apply {
                setName(name)
                this.order = order
                addUrlPatterns("/*")
            }
    }
}
