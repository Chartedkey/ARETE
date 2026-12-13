plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
val internalKey = providers.environmentVariable("RESEARCH_INTERNAL_DEBUG_KEYSTORE").orNull
val updateChannel = providers.gradleProperty("researchUpdateChannel").orElse("test").get()
require(updateChannel in setOf("test", "stable")) { "researchUpdateChannel must be test or stable." }
android {
    namespace = "io.github.chartedkey.arete.research"
    compileSdk = 36
    defaultConfig {
        applicationId = "io.github.chartedkey.arete.research"
        minSdk = 28
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "INITIAL_UPDATE_CHANNEL", "\"$updateChannel\"")
    }
    buildTypes {
        debug {
            versionNameSuffix = "-internal"
            if (internalKey == null) {
                signingConfig = null
            } else {
                val existingKey = file(internalKey)
                require(existingKey.isFile) { "Select an existing Android debug keystore." }
                signingConfig = signingConfigs.getByName("debug").apply { storeFile = existingKey }
            }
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
kotlin { jvmToolchain(17) }
dependencies {
    implementation(project(":core"))
    implementation(project(":data"))
    implementation(project(":connectors"))
    implementation(project(":update"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.compose.material3:material3:1.3.2")
}
