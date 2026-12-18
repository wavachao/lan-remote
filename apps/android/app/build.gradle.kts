import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val localDebugKeystore: File? = sequenceOf(
    rootProject.file("local.properties")
        .takeIf { it.isFile }
        ?.readLines()
        ?.map(String::trim)
        ?.firstOrNull { it.startsWith("debug.keystore=") }
        ?.substringAfter('=')
        ?.trim()
        ?.replace("\\\\", "\\")
        ?.replace("\\:", ":")
        ?.takeIf { it.isNotEmpty() }
        ?.let(::File),
    File("E:/code/memo/.tools/keystore/debug.keystore")
).filterNotNull().firstOrNull { it.isFile }

if (localDebugKeystore != null && System.getProperty("android.debug.keystore") == null) {
    System.setProperty("android.debug.keystore", localDebugKeystore.absolutePath)
}

val gitShortSha: String = runCatching {
    ProcessBuilder("git", "rev-parse", "--short", "HEAD")
        .directory(rootProject.projectDir)
        .redirectErrorStream(true)
        .start()
        .inputStream
        .bufferedReader()
        .readText()
        .trim()
        .takeIf { it.matches(Regex("[0-9a-fA-F]{6,12}")) }
}.getOrNull() ?: "dev"

val buildTimestamp: String = SimpleDateFormat("MMdd-HHmm", Locale.US).format(Date())
val buildTag: String = "$gitShortSha · $buildTimestamp"

android {
    namespace = "com.lanremote.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.lanremote.app"
        minSdk = 29
        targetSdk = 35
        versionCode = 11
        versionName = "1.0.0"

        buildConfigField("String", "BUILD_TAG", "\"$buildTag\"")

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    if (localDebugKeystore != null) {
        signingConfigs {
            getByName("debug") {
                storeFile = localDebugKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
