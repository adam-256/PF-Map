plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

// The agent server: the planning engine as MCP tools (stdio + streamable HTTP), a small REST/OpenAPI
// facade for agents without MCP, and a command line. Ships as one runnable jar with the data bundled.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":core"))
    testImplementation(libs.junit)
}

application {
    mainClass.set("com.pfmap.agent.MainKt")
    applicationName = "cloud-wandering-agent"
}

// Bundle the published club and camp lists so the jar works offline; it refreshes them when it can.
sourceSets["main"].resources.srcDir(layout.buildDirectory.dir("bundled"))
val bundleData by tasks.registering(Copy::class) {
    from(rootProject.file("data")) { include("clubs.json", "camps.json", "places.json.gz") }
    into(layout.buildDirectory.dir("bundled/cw-data"))
}
tasks.named("processResources") { dependsOn(bundleData) }

// One self-contained jar: java -jar cloud-wandering-agent.jar
val fatJar by tasks.registering(Jar::class) {
    group = "build"
    archiveFileName.set("cloud-wandering-agent.jar")
    manifest { attributes["Main-Class"] = "com.pfmap.agent.MainKt" }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(sourceSets["main"].output)
    dependsOn(configurations.runtimeClasspath)
    from({ configurations.runtimeClasspath.get().filter { it.name.endsWith(".jar") }.map { zipTree(it) } }) {
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/versions/9/module-info.class")
    }
}

tasks.withType<Test>().configureEach {
    testLogging { showStandardStreams = true }
    systemProperty("cw.data", rootProject.projectDir.resolve("data").absolutePath)
}
