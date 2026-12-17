plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
val internalKey = providers.environmentVariable("RESEARCH_INTERNAL_DEBUG_KEYSTORE").orNull
val releaseVersion = providers.gradleProperty("researchVersionName").orElse("0.4.11").get()
val releaseCode = providers.gradleProperty("researchVersionCode").orElse("24").get().toInt()
require(releaseVersion.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+")) && releaseCode in 1..2_100_000_000)
val fixtureAssets = providers.gradleProperty("researchFixtureAssets")
val corosDocument = providers.gradleProperty("researchCorosClientMetadataUrl").orElse("").get()
require(corosDocument.isEmpty() || corosDocument.matches(Regex("https://[a-zA-Z0-9.-]+/[a-zA-Z0-9._/-]+")))
val updateChannel = providers.gradleProperty("researchUpdateChannel").orElse("test").get()
require(updateChannel in setOf("test", "stable")) { "researchUpdateChannel must be test or stable." }
android {
    namespace = "io.github.chartedkey.arete.research"
    compileSdk = 36
    defaultConfig {
        applicationId = "io.github.chartedkey.arete.research"
        minSdk = 28
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = releaseCode
        versionName = releaseVersion
        buildConfigField("String", "COROS_DOCUMENT", "\"$corosDocument\"")
        buildConfigField("String", "INITIAL_UPDATE_CHANNEL", "\"$updateChannel\"")
    }
    buildTypes {
        create("releaseFixture") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
        }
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
    sourceSets {
        getByName("release").assets.srcDir("release-trust")
        getByName("releaseFixture").assets.srcDir(fixtureAssets.orElse(layout.buildDirectory.dir("empty-fixture").map { it.asFile.path }))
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
    implementation("com.google.zxing:core:3.5.3")
    implementation("org.jmdns:jmdns:3.6.2")
    implementation("com.google.code.gson:gson:2.12.1")
    implementation(project(":data"))
    implementation(project(":connectors"))
    implementation("com.google.android.gms:play-services-auth:21.4.0")
    implementation(project(":update"))
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.compose.material3:material3:1.3.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250107")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}


tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    doFirst {
        require(layout.projectDirectory.file("release-trust/research-update-trust.json").asFile.isFile) {
            "Release requires the approved public Research trust configuration."
        }
    }
}

tasks.matching { it.name == "preReleaseFixtureBuild" }.configureEach {
    doFirst {
        val assets = fixtureAssets.orNull?.let(::file)
        require(assets?.list()?.toSet() == setOf("research-update-trust.json")) {
            "The synthetic fixture asset directory must contain only public research-update-trust.json."
        }
    }
}

tasks.register("researchReleaseDependencies") {
    val runtime = configurations.named("releaseRuntimeClasspath")
    val output = layout.buildDirectory.file("reports/research-release/dependencies.txt")
    outputs.file(output)
    outputs.upToDateWhen { false }
    doLast {
        val dependencies = runtime.get().incoming.resolutionResult.allComponents
            .mapNotNull { it.id as? org.gradle.api.artifacts.component.ModuleComponentIdentifier }
            .map { "${it.group}:${it.module}:${it.version}" }.distinct().sorted()
        output.get().asFile.apply {
            parentFile.mkdirs()
            writeText(dependencies.joinToString("\n", postfix = "\n"))
        }
    }
}
