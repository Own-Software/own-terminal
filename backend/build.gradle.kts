import java.io.File

plugins {
    kotlin("jvm") version "2.3.21"
    kotlin("plugin.serialization") version "2.3.21"
    application
}

group = "uk.ownterminal"
version = "0.1.0"

val ktorVersion = "3.6.1"

// stripe-java pins the Stripe API version per library release.
// 34.1.0 -> Stripe API version "2026-10-28.endive" (logged at startup, asserted in tests).
// Bump deliberately, never with a range or "+".
val stripeJavaVersion = "34.1.0"

// Google's verifier for Google-signed ID tokens (TokenVerifier): signature against Google's published certs, aud, iss,
// exp. 1.58.0 was the latest release on Maven Central on 2026-11-24. Pinned exactly; bump deliberately.
val googleAuthVersion = "1.58.0"

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(17)
}

application {
    mainClass.set("uk.ownterminal.backend.ApplicationKt")
}

dependencies {
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    implementation("io.ktor:ktor-server-netty:$ktorVersion")
    implementation("io.ktor:ktor-server-auth:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")
    implementation("io.ktor:ktor-server-call-logging:$ktorVersion")
    implementation("io.ktor:ktor-server-call-id:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages:$ktorVersion")
    implementation("io.ktor:ktor-server-rate-limit:$ktorVersion")

    implementation("com.stripe:stripe-java:$stripeJavaVersion")
    implementation("com.google.auth:google-auth-library-oauth2-http:$googleAuthVersion")

    implementation("ch.qos.logback:logback-classic:1.5.38")
    implementation("net.logstash.logback:logstash-logback-encoder:9.0")

    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-server-test-host:$ktorVersion")
}

/**
 * Reads backend/.env (gitignored) so `./gradlew run` and the Stripe integration test
 * pick up STRIPE_SECRET_KEY / API_TOKEN without exporting them in the shell.
 * Real environment variables always win over the file.
 */
fun dotEnv(): Map<String, String> {
    val f = File(projectDir, ".env")
    if (!f.isFile) return emptyMap()
    return f.readLines()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains("=") }
        .associate { line ->
            val key = line.substringBefore("=").removePrefix("export ").trim()
            val value = line.substringAfter("=").trim().removeSurrounding("\"").removeSurrounding("'")
            key to value
        }
        .filterKeys { System.getenv(it) == null }
}

tasks.named<JavaExec>("run") {
    environment(dotEnv())
}

tasks.test {
    useJUnitPlatform()
    environment(dotEnv())
    testLogging {
        events("passed", "skipped", "failed")
    }
}
