import java.util.Properties
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val releaseVersion = Properties().apply {
    rootProject.file("version.properties").inputStream().use(::load)
}
val sourceCommit = providers.environmentVariable("DATALAB_SOURCE_COMMIT").orElse("local").get()
require(sourceCommit == "local" || sourceCommit.matches(Regex("[a-f0-9]{40}")))
val debugKey = providers.environmentVariable("DATALAB_DEBUG_KEYSTORE").orNull
val releaseKey = providers.environmentVariable("DATALAB_KEYSTORE").orNull
val samsungAar = providers.gradleProperty("samsungHealthAar")
    .orElse(providers.environmentVariable("DATALAB_SAMSUNG_AAR")).orNull?.let {
        rootProject.file(it).also { aar ->
            require(aar.isFile) { "Samsung Health Data SDK AAR was not found." }
            val digest = MessageDigest.getInstance("SHA-256").digest(aar.readBytes())
                .joinToString("") { byte -> "%02x".format(byte) }
            require(digest == "f5d3d83cf00b97d0bb1b1db4da076e861eb1c3e6e704d89a34e68909d2f38654") {
                "Expected the original Samsung Health Data SDK 1.1.0 AAR."
            }
        }
    }


android {
    namespace = "io.github.chartedkey.arete.datalab"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.chartedkey.arete.datalab"
        minSdk = if (samsungAar == null) 28 else 29
        val updatePrefix = if (samsungAar == null) "data-lab-v" else "data-lab-samsung-v"
        buildConfigField("String", "UPDATE_TAG_PREFIX", "\"$updatePrefix\"")
        buildConfigField("String", "SOURCE_COMMIT", "\"$sourceCommit\"")
        buildConfigField("boolean", "PRIVATE_COLLECTOR", (samsungAar != null).toString())
        targetSdk = 35
        versionName = releaseVersion.getProperty("versionName")
        versionCode = releaseVersion.getProperty("versionCode").toInt()
    }
    sourceSets["main"].java.srcDir(if (samsungAar == null) "src/standard/java" else "src/samsung/java")
    if (samsungAar != null) {
        sourceSets["debug"].manifest.srcFile("src/samsung/AndroidManifest.xml")
        sourceSets["release"].manifest.srcFile("src/samsung/AndroidManifest.xml")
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
            if (samsungAar != null) isDebuggable = false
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
    if (samsungAar != null) {
        implementation(files(samsungAar))
        implementation("androidx.databinding:databinding-runtime:8.10.1")
        implementation("com.google.code.gson:gson:2.13.1")
        implementation("org.jetbrains.kotlin:kotlin-parcelize-runtime:2.1.21")
    }
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3:1.3.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.health.connect:connect-client:1.1.0")
    // Health Connect brings Guava 31.1-android. Use its patched Android artifact.
    implementation("com.google.guava:guava:33.7.2-android")
    implementation("androidx.core:core-ktx:1.16.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250107")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
