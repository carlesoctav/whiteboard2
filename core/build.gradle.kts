plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(21)

    android {
        namespace = "com.whiteboard2.core"
        compileSdk = 36
        minSdk = 26
    }

    jvm("desktop")

    sourceSets {
        commonMain.dependencies {
            api(libs.kotlinx.serialization.json)
            api(libs.kotlinx.coroutines.core)
            api(libs.androidx.ink.brush)
            api(libs.androidx.ink.strokes)
            api(libs.androidx.ink.geometry)
            api(libs.androidx.ink.storage)
        }

        commonTest.dependencies {
            implementation(kotlin("test"))
        }

        named("desktopTest").dependencies {
            implementation(libs.sqlite.jdbc)
        }
    }
}
