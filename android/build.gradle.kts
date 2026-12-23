// A plain Kotlin library: Android apps use it as is (OkHttp and coroutines are Android's usual stack).
plugins {
    kotlin("jvm") version "2.1.0"
    `maven-publish`
}

group = "com.useshoal"
version = "0.3.0"

repositories { mavenCentral() }

dependencies {
    api("com.squareup.okhttp3:okhttp:4.12.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    // Android ships org.json; plain JVM projects get it from here.
    compileOnly("org.json:json:20240303")
    testImplementation("org.json:json:20240303")
    testImplementation(kotlin("test"))
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

kotlin { jvmToolchain(17) }

tasks.test { useJUnitPlatform() }

publishing {
    publications {
        create<MavenPublication>("maven") {
            artifactId = "shoal-android"
            from(components["java"])
        }
    }
}
