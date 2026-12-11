import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val watchKey = providers.environmentVariable("WATCH_LAB_KEYSTORE").orNull
val debugKey = providers.environmentVariable("WATCH_LAB_DEBUG_KEYSTORE").orNull
val sourceCommit = providers.environmentVariable("WATCH_LAB_SOURCE_COMMIT").orElse("local").get()
require(sourceCommit == "local" || Regex("[a-f0-9]{40}").matches(sourceCommit))
val sensorAar = providers.gradleProperty("samsungSensorAar")
    .orElse(providers.environmentVariable("WATCH_LAB_SENSOR_AAR")).orNull?.let { path ->
        rootProject.file(path).also { aar ->
            require(aar.isFile) { "Samsung Sensor SDK 1.4.1 AAR not found" }
            val hash = MessageDigest.getInstance("SHA-256").digest(aar.readBytes())
                .joinToString("") { "%02x".format(it) }
            require(hash == "893cd5d6564db0f304bf511a555c1d65ca6bccc8475fc979ff1d71d50680344c") {
                "Expected the original Samsung Sensor SDK 1.4.1 AAR"
            }
        }
    }

android {
    namespace = "io.github.chartedkey.arete.watchlab"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.chartedkey.arete.watchlab"
        minSdk = 30
        targetSdk = 35
        versionName = "0.1.0"
        versionCode = 1
        buildConfigField("String", "SOURCE_COMMIT", "\"$sourceCommit\"")
    }

    flavorDimensions += "device"
    productFlavors {
        create("wear") {
            dimension = "device"
            buildConfigField("boolean", "SAMSUNG_SENSOR_INCLUDED", (sensorAar != null).toString())
        }
        create("phone") { dimension = "device" }
    }
    sourceSets["wear"].java.srcDir(if (sensorAar == null) "src/standard/java" else "src/samsung/java")
    signingConfigs {
        if (debugKey != null) getByName("debug") { storeFile = file(debugKey) }
        if (watchKey != null) create("owner") {
            storeFile = file(watchKey)
            storePassword = providers.environmentVariable("WATCH_LAB_STORE_PASSWORD").get()
            keyAlias = providers.environmentVariable("WATCH_LAB_KEY_ALIAS").get()
            keyPassword = providers.environmentVariable("WATCH_LAB_KEY_PASSWORD").get()
        }
    }
    buildTypes {
        debug { applicationIdSuffix = ".debug" }
        release { signingConfig = signingConfigs.findByName("owner") }
    }
    buildFeatures {
        buildConfig = true
        compose = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")
    implementation("com.google.android.gms:play-services-wearable:19.0.0")
    "wearImplementation"("androidx.activity:activity-compose:1.10.1")
    "phoneImplementation"("androidx.compose.runtime:runtime:1.8.2")
    "wearImplementation"("androidx.wear.compose:compose-material3:1.5.0")
    "wearImplementation"("androidx.health:health-services-client:1.1.0")
    if (sensorAar != null) "wearImplementation"(files(sensorAar))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250107")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
