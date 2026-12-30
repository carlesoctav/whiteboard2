plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.shadow)
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(project(":core"))
    implementation(project(":sync-core"))

    implementation(platform(libs.ktor.bom))
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.sse)
    implementation(libs.ktor.server.cors)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)

    implementation(libs.mcp.kotlin.sdk)
    implementation(libs.pdfbox)
    implementation(libs.imageio.webp) // Lets ImageIO read the pictures pasted on the tablet.
    implementation("com.github.weisj:jsvg:2.2.0") // Draws the figures of a course. MIT licence, pure Java.
    implementation(libs.sqlite.jdbc)
    implementation(libs.zxing.core)
    implementation(libs.logback.classic)

    testImplementation(libs.ktor.server.test.host)
    testImplementation(kotlin("test-junit5"))
}

tasks.test {
    useJUnitPlatform()
}

tasks.shadowJar {
    archiveFileName.set("wb2-server.jar")
    mergeServiceFiles()
    manifest {
        attributes["Main-Class"] = "com.whiteboard2.server.MainKt"
    }
}
