# ATHENA

A security library for Spring Boot backends. In this first version it rate-limits requests, watches what it blocks
and records it, with an approximate location for each incident. An admin can lift a block by hand.

- **Rate limiter**: per-IP limits checked before authentication and per-user limits after it, in `observe` or
  `enforce` mode, with route rules in `application.yaml`.
- **Incidents**: blocks are grouped by (kind, rule, key). One attack becomes one row with a count, not one row per
  request. Each incident gets a location from MaxMind GeoLite2.
- **Usage**: shows how close real users come to each limit (peak share per rule and hour, keys above 80 %,
  would-be blocks), so you can tell whether the numbers are safe.
- **It never hurts the host**: request threads only drop events into a bounded in-memory buffer. A single
  background thread writes them in batches through ATHENA's own 2-connection pool. When the database is slow or
  down, ATHENA loses detail, never requests. Any ATHENA failure on a request lets the request through.
- **Watch only**: ATHENA never blocks on its own judgement. The one action it offers is `unblock`, which can only
  lift a block.

Two artifacts:

| Artifact | What |
| --- | --- |
| `al.infinitron.athena:athena-core` | No Spring: buckets (Bucket4j), events, aggregation, usage, GeoIP, the background worker |
| `al.infinitron.athena:athena-spring-boot` | Auto-configuration: filters, the `athena` schema and its store, queries, unblock, health |

Requirements: Java 25, Spring Boot 4.1, PostgreSQL (for storage), Servlet stack (Spring MVC).

## Add it to a project

The packages are in GitHub Packages, which needs a token **even to download**.

```kotlin
// build.gradle.kts
repositories {
    mavenCentral()
    maven {
        url = uri("https://maven.pkg.github.com/infinitron-albania/athena")
        credentials {
            username = providers.gradleProperty("gpr.user").orElse(providers.environmentVariable("GH_PACKAGES_USER")).orNull
            password = providers.gradleProperty("gpr.token").orElse(providers.environmentVariable("GH_PACKAGES_TOKEN")).orNull
        }
        content { includeGroup("al.infinitron.athena") }
    }
}

dependencies {
    implementation("al.infinitron.athena:athena-spring-boot:0.2.0")
}
```

- **Your machine**: a classic personal access token with `read:packages`, in `~/.gradle/gradle.properties` as
  `gpr.user=<github user>` and `gpr.token=<token>`.
- **GitHub Actions in another repository of the org**: in the package's settings, under *Manage Actions access*, give
  that repository the Read role. Then pass the workflow's own token (`permissions: packages: read`,
  `GH_PACKAGES_USER: ${{ github.actor }}`, `GH_PACKAGES_TOKEN: ${{ secrets.GITHUB_TOKEN }}`).
- **Docker builds**: pass the token as a BuildKit secret (`--secret id=gh_packages_token,env=GH_PACKAGES_TOKEN` and
  `RUN --mount=type=secret,id=gh_packages_token ...`). Never pass it as a build argument, because build arguments
  stay in the image's layers.
- **Developing ATHENA and an app together**: a Gradle composite build (`includeBuild("../athena")` in the app's
  `settings.gradle.kts`) uses your local checkout without publishing.

## Configuration

Everything is under `athena.*`. The defaults are shown below.

```yaml
athena:
  enabled: true
  mode: observe                  # off | observe | enforce. The default for every rule without its own mode
  rate-limit:
    exclude: ["/actuator/**"]    # never limited
    max-keys: 100000             # buckets kept in memory, across all rules
    ipv4-prefix: 32              # IPv4 counted per address
    ipv6-prefix: 64              # IPv6 counted per /64: one client usually owns a whole /64
    rules:                       # in order; the first rule of each key type that matches applies
      - name: auth-login
        key: ip                  # ip (checked before authentication) | user (after it)
        methods: [POST]          # empty = any method
        paths: ["/api/v1/auth/login"]
        limit: 20
        per: 1m
        mode: enforce            # optional, overrides athena.mode
  reporting:
    queue-capacity: 10000        # events waiting for the worker; more are dropped and counted
    flush-interval: 5s
    threshold: 5                 # this many blocks from one key...
    window: 5m                   # ...within this window open an incident
    close-after: 15m             # an incident quiet this long is closed (unless it is still blocking)
  geo:
    city-db: /geoip/GeoLite2-City.mmdb   # without it, incidents have no location
    asn-db: /geoip/GeoLite2-ASN.mmdb
  datasource:                    # default: the application's own spring.datasource.*
    url:
    username:
    password:
    pool-size: 2
    migrate: true                # ATHENA creates and migrates the `athena` schema itself
  retention:
    days: 90
```

Storage is turned on when ATHENA has a database: either `athena.datasource.url`, or the application's own
DataSource and JDBC connection details. ATHENA's migrations live in the `athena` schema with their own
`athena.flyway_schema_history`, so they never clash with the application's. Without a database, the limiter still
works but nothing is stored.

### Where the filters run

| Filter | Order | Key |
| --- | --- | --- |
| IP checkpoint | `-200`, before Spring Security (`-100`) | the client's network from `ClientIpResolver` |
| User checkpoint | `0`, after Spring Security | the authenticated name from `UserKeyResolver` |

The user checkpoint only sees requests whose token Spring Security has already verified. A forged token is rejected
before it gets there, so it can never earn a fresh bucket.

### Client IP: set up your proxies

The default `ClientIpResolver` reads `request.remoteAddr` and **never** reads `X-Forwarded-For`. A header the client
can write would let an attacker dodge a limit or get someone else's IP recorded. Behind a reverse proxy, have the
servlet container resolve the client IP from trusted proxies only. For Tomcat, set
`server.forward-headers-strategy: native` and have your proxy overwrite `X-Forwarded-For`, not append to it. Replace
the `ClientIpResolver` bean if your setup needs something else.

### Error body

A refused request gets status `429`, a `Retry-After` header (whole seconds) and an RFC 9457 problem body. To answer
in your own error format, declare a `RateLimitResponder` bean.

## Reporting your own refusals

```kotlin
athena.report(
    SecurityEvent(
        kind = EventKinds.LOGIN_LOCKOUT, rule = "login-email", keyType = KeyType.USER, key = email,
        ip = ip, userId = null, method = "POST", path = "/auth/login", reason = "too many wrong passwords",
        mode = Mode.ENFORCE, at = Instant.now(), blockedUntil = until,
    ),
)
```

`report` never blocks and never throws. Kinds in `AggregationPolicy.immediateKinds` (by default `LOGIN_LOCKOUT`)
open an incident on the first event. Other kinds open one after `threshold` events.

## Unblocking

`athena.unblock(incidentId, adminId)` finds the incident and calls the `UnblockHandler` registered for its kind. It
then records who lifted the block and when. ATHENA registers the handler for `RATE_LIMIT`, which resets the bucket.
Register your own for the kinds you report:

```kotlin
athena.registerUnblockHandler(EventKinds.LOGIN_LOCKOUT) { incident, by -> /* lift your own lock */ }
```

The result is `UNBLOCKED`, `NOT_FOUND`, or `NOT_SUPPORTED` (no handler for that kind).

## Reading the reports

`AthenaQueries` serves an admin page: `incidents(filter, page, size)`, `summary(filter)` (incidents, requests and
distinct IPs and users over every incident the filter matches), `incident(id)`, `map(from, to)` (incidents
grouped at 0.1° with their ids), `usage(from, to)`, `activeBlocks()` and `health()`. Expose it to admins only,
because it shows IP addresses. The health indicator `athena` is always UP, so ATHENA can never take your app out of
its load balancer. Its details show the queue size, dropped events, last flush, last error and the GeoIP database
date.

## GeoIP

ATHENA reads local MaxMind GeoLite2 files, with no network call per lookup. Get a free MaxMind account and license
key, and keep the files fresh with `geoipupdate`, for example:

```yaml
geoipupdate:
  image: maxmindinc/geoipupdate
  environment:
    GEOIPUPDATE_ACCOUNT_ID_FILE: /run/secrets/maxmind_account_id
    GEOIPUPDATE_LICENSE_KEY_FILE: /run/secrets/maxmind_license_key
    GEOIPUPDATE_EDITION_IDS: GeoLite2-City GeoLite2-ASN
    GEOIPUPDATE_FREQUENCY: 168     # hours: once a week
  volumes: [geoip:/usr/share/GeoIP]
```

Mount the same volume read-only into the application. ATHENA reopens a file when it changes.

GeoLite2's licence requires attribution wherever its data is shown:
*This product includes GeoLite2 data created by MaxMind, available from https://www.maxmind.com.*
(`GeoLocator.MAXMIND_ATTRIBUTION`, also returned with every located incident.)

IP addresses are personal data. Keep `retention.days` as short as your investigations allow, and show the reports
to admins only.

## Releasing

Bump `version` in `build.gradle.kts`, commit, then tag it: `git tag v0.1.0 && git push --tags`. The `Publish`
workflow checks that the tag matches the version, runs the tests and publishes both artifacts.
