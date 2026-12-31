plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(21)
}

// The styles and fonts of the items are the tablet's.
sourceSets.main {
    resources.srcDir("../androidApp/src/main/assets")
}

/** Notebooks of this computer itself are only in builds with `-PenableLocal=true`. */
val buildFlags = tasks.register("generateBuildFlags") {
    val enableLocal = providers.gradleProperty("enableLocal").map { it.toBoolean() }.orElse(false)
    val target = layout.buildDirectory.dir("generated/buildFlags")
    inputs.property("enableLocal", enableLocal)
    outputs.dir(target)
    doLast {
        target.get().file("BuildFlags.kt").asFile.writeText(
            "package com.whiteboard2.desktop\n\ninternal object BuildFlags {\n    val ENABLE_LOCAL: Boolean = ${enableLocal.get()}\n}\n",
        )
    }
}
kotlin.sourceSets.main { kotlin.srcDir(buildFlags) }

/** The name that JavaFX has for this computer. */
val javafxPlatform = run {
    val os = System.getProperty("os.name").lowercase()
    val name = if ("win" in os) "win" else if ("mac" in os) "mac" else "linux"
    if (System.getProperty("os.arch") == "aarch64") "$name-aarch64" else name
}

dependencies {
    implementation(project(":shared"))
    implementation(project(":server"))
    implementation(compose.desktop.currentOs)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.java.websocket)
    implementation(libs.sqlite.jdbc)
    implementation(libs.zxing.core)
    implementation(platform(libs.ktor.bom))
    implementation(libs.ktor.client.core)
    implementation(libs.mcp.kotlin.sdk)
    implementation(libs.pdfbox)
    for (module in listOf("base", "graphics", "controls", "media", "web", "swing")) {
        implementation("org.openjfx:javafx-$module:${libs.versions.javafx.get()}:$javafxPlatform") { isTransitive = false }
    }

    testImplementation(project(":sync-core"))
    testImplementation(libs.ktor.server.cio)
    testImplementation(kotlin("test-junit5"))
}

tasks.test {
    useJUnitPlatform()
}

compose.desktop {
    application {
        mainClass = "com.whiteboard2.desktop.DesktopMainKt"
    }
}
