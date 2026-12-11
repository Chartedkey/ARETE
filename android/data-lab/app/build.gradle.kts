import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val releaseVersion = Properties().apply {
    rootProject.file("version.properties").inputStream().use(::load)
}
val debugKey = providers.environmentVariable("DATALAB_DEBUG_KEYSTORE").orNull
val releaseKey = providers.environmentVariable("DATALAB_KEYSTORE").orNull

android {
    namespace = "io.github.chartedkey.arete.datalab"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.chartedkey.arete.datalab"
        minSdk = 28
        targetSdk = 35
        versionName = releaseVersion.getProperty("versionName")
        versionCode = releaseVersion.getProperty("versionCode").toInt()
    }
    signingConfigs {
        if (debugKey != null) {
            getByName("debug") { storeFile = file(debugKey) }
        }
        if (releaseKey != null) {
            create("owner") {
                storeFile = file(releaseKey)
                storePassword = providers.environmentVariable("DATALAB_STORE_PASSWORD").get()
                keyAlias = providers.environmentVariable("DATALAB_KEY_ALIAS").get()
                keyPassword = providers.environmentVariable("DATALAB_KEY_PASSWORD").get()
            }
        }
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-dev"
        }
        release {
            signingConfig = signingConfigs.findByName("owner")
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

dependencies {
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3:1.3.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.health.connect:connect-client:1.1.0")
    implementation("androidx.core:core-ktx:1.16.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250107")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
