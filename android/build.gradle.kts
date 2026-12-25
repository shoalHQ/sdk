// A plain Kotlin library: Android apps use it as is (OkHttp and coroutines are Android's usual stack).
import com.vanniktech.maven.publish.SonatypeHost

plugins {
    kotlin("jvm") version "2.1.0"
    id("com.vanniktech.maven.publish") version "0.30.0"
}

group = "com.useshoal"
version = "0.3.10"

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

// Maven Central: sources, docs and signatures (the release workflow runs publishAndReleaseToMavenCentral).
mavenPublishing {
    publishToMavenCentral(SonatypeHost.CENTRAL_PORTAL, automaticRelease = true)
    signAllPublications()
    coordinates("com.useshoal", "shoal-android", version.toString())
    pom {
        name.set("Shoal for Android")
        description.set("Follow and answer Shoal's agent in an Android app, with a computer session from your server.")
        url.set("https://github.com/shoalHQ/sdk")
        licenses { license { name.set("MIT"); url.set("https://opensource.org/licenses/MIT") } }
        developers { developer { name.set("KloudLite Labs"); url.set("https://useshoal.com") } }
        scm {
            url.set("https://github.com/shoalHQ/sdk")
            connection.set("scm:git:https://github.com/shoalHQ/sdk.git")
            developerConnection.set("scm:git:https://github.com/shoalHQ/sdk.git")
        }
    }
}
