plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    application
}

application {
    mainClass = "at.quickme.overdub.server.MainKt"
    // Whatever starts the server again helps more than one that goes on without some of its parts.
    applicationDefaultJvmArgs = listOf("-XX:+ExitOnOutOfMemoryError")
}

dependencies {
    implementation(project(":shared"))
    implementation("at.quickme.overdub:overdub-runtime:0.1.0-SNAPSHOT")
    implementation("at.quickme.overdub:overdub-apk-tools:0.1.0-SNAPSHOT")
    implementation("io.ktor:ktor-server-netty:3.6.3")
    implementation("io.ktor:ktor-server-content-negotiation:3.6.3")
    implementation("io.ktor:ktor-server-status-pages:3.6.3")
    implementation("io.ktor:ktor-server-body-limit:3.6.3")
    implementation("io.ktor:ktor-server-compression:3.6.3")
    implementation("io.ktor:ktor-serialization-kotlinx-json:3.6.3")
    implementation("io.ktor:ktor-client-java:3.6.3")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("com.zaxxer:HikariCP:7.1.0")
    implementation("com.auth0:java-jwt:4.6.2")
    implementation("com.auth0:jwks-rsa:0.24.3")
    runtimeOnly("ch.qos.logback:logback-classic:1.6.10")
    runtimeOnly("org.postgresql:postgresql:42.7.15")
    runtimeOnly("org.xerial:sqlite-jdbc:3.55.0.0")

    testImplementation(kotlin("test"))
    testImplementation("at.quickme.overdub:overdub-cli:0.1.0-SNAPSHOT")
    testImplementation("io.ktor:ktor-server-test-host:3.6.3")
    testImplementation("io.ktor:ktor-client-mock:3.6.3")
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21
        optIn.addAll(
            "at.quickme.overdub.OverdubInternalApi",
            "at.quickme.overdub.OverdubCompilerApi",
        )
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

tasks.test {
    useJUnitPlatform()
    // or Gradle takes the results of SQLite for those of PostgreSQL
    inputs.property(
        "database",
        providers.environmentVariable("OVERDUB_TEST_DATABASE").orElse("SQLite"),
    )
}

if (providers.gradleProperty("console").orNull != "off")
    tasks.processResources {
        from(project(":web").tasks.named("wasmJsBrowserDistribution")) { into("console") }
    }
