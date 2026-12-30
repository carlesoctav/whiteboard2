plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
}

android {
  namespace = "com.whiteboard2.app"
  compileSdk = 36
  compileSdkExtension = 19 // androidx.pdf needs it

  defaultConfig {
    applicationId = "com.whiteboard2.app"
    minSdk = 28
    targetSdk = 36
    versionCode = 1
    versionName = "0.1.0"

    val enableNotebookLm = providers.gradleProperty("enableNotebookLm").map { it.toBoolean() }.getOrElse(false)
    buildConfigField("boolean", "ENABLE_NOTEBOOKLM", enableNotebookLm.toString())
  }

  buildTypes {
    release {
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
  }

  buildFeatures {
    compose = true
    buildConfig = true
  }

  // The tests use the names of Android's SQLite errors.
  testOptions { unitTests.isReturnDefaultValues = true }

  packaging {
    resources {
      excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
  }
}

kotlin {
  compilerOptions {
    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
  }
}

dependencies {
  implementation(project(":shared"))

  implementation("androidx.ink:ink-authoring:1.0.0")
  implementation("androidx.ink:ink-rendering:1.0.0")
  implementation("androidx.input:input-motionprediction:1.0.1")

  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation("androidx.lifecycle:lifecycle-runtime-compose:${libs.versions.androidxLifecycle.get()}")
  implementation(libs.androidx.camera.core)
  implementation(libs.androidx.camera.camera2)
  implementation(libs.androidx.camera.lifecycle)
  implementation(libs.androidx.camera.view)
  implementation(libs.zxing.core)

  implementation(libs.kotlinx.serialization.json)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.okhttp)
  implementation("com.tom-roush:pdfbox-android:2.0.27.0")
  implementation("androidx.webkit:webkit:1.18.0")
  implementation("androidx.pdf:pdf-viewer:1.0.0-beta01")
  implementation("androidx.pdf:pdf-document-service:1.0.0-beta01")

  debugImplementation("androidx.compose.ui:ui-tooling:1.11.2")
  debugImplementation("androidx.compose.ui:ui-tooling-preview:1.11.2")

  testImplementation(libs.junit)
  testImplementation(libs.sqlite.jdbc)
}
