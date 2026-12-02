package al.infinitron.athena.spring

import al.infinitron.athena.Athena
import al.infinitron.athena.IncidentLookup
import al.infinitron.athena.report.EventKinds
import al.infinitron.athena.KeyType
import al.infinitron.athena.limit.BucketStore
import al.infinitron.athena.limit.CaffeineBucketStore
import al.infinitron.athena.report.EventBuffer
import al.infinitron.athena.report.UsageTracker
import al.infinitron.athena.geo.GeoLocator
import al.infinitron.athena.geo.MaxMindGeoLocator
import al.infinitron.athena.report.AggregationPolicy
import al.infinitron.athena.report.IncidentAggregator
import al.infinitron.athena.report.ReportingWorker
import al.infinitron.athena.spring.store.AthenaDataSource
import al.infinitron.athena.spring.store.AthenaStorage
import al.infinitron.athena.spring.store.JdbcAthenaStore
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Conditional
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.time.Duration

@AutoConfiguration(afterName = ["org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration"])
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
    fun athena(buffer: EventBuffer, clock: Clock, lookup: ObjectProvider<IncidentLookup>, store: BucketStore) =
        Athena(buffer, clock) { lookup.ifAvailable }.apply {
            registerUnblockHandler(EventKinds.RATE_LIMIT) { incident, _ -> store.reset(incident.rule, incident.key) }
        }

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

    @Bean(destroyMethod = "")
    @ConditionalOnMissingBean
    fun athenaGeoLocator(props: AthenaProperties): GeoLocator =
        if (props.geo.cityDb == null && props.geo.asnDb == null) GeoLocator.NONE
        else MaxMindGeoLocator(props.geo.cityDb, props.geo.asnDb)

    /** Only when there is a database: `athena.datasource.url`, or the host's own (properties or service connection). */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = ["org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails"])
    @Conditional(OnAthenaDatabase::class)
    class Storage {

        @Bean(destroyMethod = "close")
        @ConditionalOnMissingBean
        fun athenaStorage(props: AthenaProperties, host: ObjectProvider<JdbcConnectionDetails>) =
            AthenaStorage(AthenaDataSource.create(props.datasource, host.ifAvailable), props.datasource.migrate)

        @Bean
        @ConditionalOnMissingBean
        fun athenaStore(storage: AthenaStorage) = JdbcAthenaStore(storage)

        @Bean(initMethod = "start", destroyMethod = "close")
        @ConditionalOnMissingBean
        fun athenaReportingWorker(
            props: AthenaProperties, buffer: EventBuffer, usage: UsageTracker, geo: GeoLocator, store: JdbcAthenaStore, clock: Clock,
        ): ReportingWorker {
            val r = props.reporting
            val policy = AggregationPolicy(threshold = r.threshold, window = r.window, closeAfter = r.closeAfter)
            return ReportingWorker(
                buffer = buffer, aggregator = IncidentAggregator(policy, clock), usage = usage, geo = geo, sink = store,
                flushInterval = r.flushInterval, closeAfter = r.closeAfter, clock = clock,
                geoDbDate = { (geo as? MaxMindGeoLocator)?.dbDate() },
                daily = { now -> store.deleteOlderThan(now.minus(Duration.ofDays(props.retention.days))) },
            )
        }

        @Bean
        @ConditionalOnMissingBean
        fun athenaQueries(storage: AthenaStorage, worker: ReportingWorker, clock: Clock) = AthenaQueries(storage, worker, clock)

        @Configuration(proxyBeanMethods = false)
        @ConditionalOnClass(name = ["org.springframework.boot.health.contributor.HealthIndicator"])
        class Health {
            @Bean
            @ConditionalOnMissingBean
            fun athenaHealthIndicator(worker: ReportingWorker) = AthenaHealthIndicator(worker)
        }
    }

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
