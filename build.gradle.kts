plugins {
    java
    id("org.springframework.boot") version "3.5.6"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "com.urlshortener"
version = "0.1.0"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(17)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    // Lettuce connection pooling is opt-in and the starter does not pull this in. Without
    // it, `spring.data.redis.lettuce.pool.enabled=true` fails at startup with
    // NoClassDefFoundError on GenericObjectPoolConfig. We want the pool: the redirect path
    // is concurrent, and a single shared connection would serialize command round-trips.
    implementation("org.apache.commons:commons-pool2")

    // MyBatis — explicit SQL, matching the day-job stack. Version is not managed by the
    // Spring Boot BOM, so it is pinned here.
    implementation("org.mybatis.spring.boot:mybatis-spring-boot-starter:3.0.4")

    // Oracle JDBC. ojdbc11 is the JDK 11+ build and is version-managed by Spring Boot.
    runtimeOnly("com.oracle.database.jdbc:ojdbc11")

    // Flyway 10+ split per-database support into separate modules; Oracle needs its own.
    implementation("org.flywaydb:flyway-core")
    runtimeOnly("org.flywaydb:flyway-database-oracle")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.mybatis.spring.boot:mybatis-spring-boot-starter-test:3.0.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Unit tests: fast, no external dependencies, safe to run anywhere.
tasks.test {
    useJUnitPlatform {
        excludeTags("integration")
    }
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = false
    }
}

// Integration tests need the Docker stack up (`docker compose up -d`). Kept in a separate
// task so a missing database is an explicit "you didn't start Oracle" rather than a wall of
// confusing failures in the normal build.
//
//   .\run.ps1 integrationTest
tasks.register<Test>("integrationTest") {
    description = "Runs tests tagged 'integration'. Requires docker compose to be up."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("integration")
    }
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = true
    }
    outputs.upToDateWhen { false }
}
