plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

// The planning engine, shared by the Android app and the agent server. Plain JVM, no Android APIs,
// and no java.time (the app still runs on Android 7, minSdk 24, without desugaring).
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    api(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
}

tasks.withType<Test>().configureEach {
    // Let the trip-report test print its itinerary into CI logs; tests find data/ from the repo root.
    testLogging { showStandardStreams = true }
    workingDir = rootProject.projectDir.resolve("core")
    systemProperty("cw.data", rootProject.projectDir.resolve("data").absolutePath)
}
