plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.java.websocket)
    implementation(libs.sqlite.jdbc)
    implementation(libs.zxing.core)
}

compose.desktop {
    application {
        mainClass = "com.whiteboard2.desktop.DesktopMainKt"
    }
}
