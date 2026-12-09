// Drives the runIdeForUiTests sandbox IDE through its robot server (see README.md).
// A separate build, so the plugin's build never sees these dependencies.
plugins {
    kotlin("jvm") version "2.4.21"
    application
}

repositories {
    mavenCentral()
    maven("https://packages.jetbrains.team/maven/p/ij/intellij-dependencies")
}

dependencies {
    implementation("com.intellij.remoterobot:remote-robot:0.11.23")
    implementation("com.intellij.remoterobot:remote-fixtures:0.11.23")
}

kotlin { jvmToolchain(21) }

application {
    mainClass.set("demo.MainKt")
    // The robot client deserializes the IDE's exceptions with Gson, which needs to reach into java.lang.
    applicationDefaultJvmArgs = listOf("--add-opens=java.base/java.lang=ALL-UNNAMED")
}

tasks.named<JavaExec>("run") {
    // The scene scripts run in the foreground; Ctrl+C stops them.
    standardInput = System.`in`
}
