dependencies {
    api(platform("org.springframework.boot:spring-boot-dependencies:4.1.2"))
    api("com.bucket4j:bucket4j_jdk17-core:8.23.0")
    implementation("com.github.ben-manes.caffeine:caffeine")
    implementation("com.maxmind.geoip2:geoip2:5.3.0")
    implementation("org.slf4j:slf4j-api")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testRuntimeOnly("ch.qos.logback:logback-classic")
}
