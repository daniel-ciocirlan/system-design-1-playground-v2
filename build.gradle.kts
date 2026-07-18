plugins {
    application
}

group = "com.rockthecode"
version = "0.1.0"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

val flywayVersion = "11.7.2"
val jacksonVersion = "2.18.3"

dependencies {
    implementation("io.javalin:javalin:6.7.0")
    implementation("org.jdbi:jdbi3-core:3.49.0")
    implementation("com.zaxxer:HikariCP:6.3.0")
    implementation("org.flywaydb:flyway-core:$flywayVersion")
    runtimeOnly("org.flywaydb:flyway-database-postgresql:$flywayVersion")
    runtimeOnly("org.postgresql:postgresql:42.7.5")
    // S10: the cache client — plain Jedis, no Spring Cache, no annotations; the
    // cache-aside mechanics live in our own CacheClient where you can read them
    implementation("redis.clients:jedis:5.2.0")
    implementation("com.fasterxml.jackson.core:jackson-databind:$jacksonVersion")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:$jacksonVersion")
    implementation("org.slf4j:slf4j-api:2.0.17")
    // implementation (not runtimeOnly): App sets the root logger level from the config file
    implementation("ch.qos.logback:logback-classic:1.5.18")
    runtimeOnly("net.logstash.logback:logstash-logback-encoder:8.1")

    // why: integration tests charge against the REAL payment-sim, not a mock —
    // the contract under test is the one that runs in compose.
    testImplementation(project(":payment-sim"))
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.testcontainers:postgresql:1.20.6")
}

application {
    mainClass = "com.rockthecode.ticketing.App"
}

tasks.test {
    useJUnitPlatform()
    // why: this host's Docker daemon needs the client pinned to API 1.44 for Testcontainers
    if (System.getenv("DOCKER_API_VERSION") == null) {
        environment("DOCKER_API_VERSION", "1.44")
    }
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = false
    }
}

tasks.register<JavaExec>("seed") {
    group = "application"
    description = "Populate the database with a deterministic demo catalog (refuses to run twice)"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "com.rockthecode.ticketing.seed.SeedMain"
    // why: run on the project toolchain (21), not whatever JAVA_HOME points at
    javaLauncher = javaToolchains.launcherFor(java.toolchain)
    // config/application.properties points at the compose Postgres on localhost;
    // override with ./gradlew seed -PconfigFile=path/to/other.properties
    args(providers.gradleProperty("configFile").getOrElse("config/application.properties"))
}
