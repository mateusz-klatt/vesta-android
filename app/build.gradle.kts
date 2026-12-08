import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.openapitools.generator.gradle.plugin.tasks.GenerateTask

plugins {
    id("com.android.application") version "9.5.3"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.10"
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.10"
    id("org.openapi.generator") version "7.28.0"
}

android {
    namespace = "ie.klatt.vesta"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "ie.klatt.vesta"
        minSdk = 37
        targetSdk = 37
        versionCode = 3
        versionName = "2.0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        debug {
            enableUnitTestCoverage = providers.gradleProperty("sonarCoverage").orNull == "true"
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        if (providers.environmentVariable("GITHUB_ACTIONS").orNull == "true") {
            unitTests.all { test ->
                // Robolectric resolves its instrumented SDK separately from Gradle.
                test.systemProperty(
                    "robolectric.dependency.repo.url",
                    "https://maven-central.storage-download.googleapis.com/maven2/",
                )
            }
        }
        if (providers.gradleProperty("sonarCoverage").orNull == "true") {
            unitTests.all { test ->
                test.extensions.configure<JacocoTaskExtension> {
                    // Robolectric loads app classes without a code source.
                    isIncludeNoLocationClasses = true
                    includes = listOf("ie.klatt.vesta.*")
                }
            }
        }
    }
}

androidComponents {
    onVariants { variant ->
        val variantName = variant.name.replaceFirstChar(Char::uppercaseChar)
        val generateLoginModels = tasks.register<GenerateTask>("generate${variantName}HestiaLoginModels") {
            inputSpec.set(rootProject.layout.projectDirectory.file("contracts/hestia-connection.openapi.json"))
            outputDir.set(layout.buildDirectory.dir("generated/hestiaOpenApi/${variant.name}"))
            generatorName.set("kotlin")
            library.set("jvm-retrofit2")
            modelPackage.set("ie.klatt.vesta.generated.hestia")
            configOptions.set(
                mapOf(
                    "serializationLibrary" to "kotlinx_serialization",
                    "sourceFolder" to ".",
                    "hideGenerationTimestamp" to "true",
                    "nonPublicApi" to "true",
                ),
            )
            globalProperties.set(
                mapOf(
                    "models" to "LoginRequest,LoginSuccess",
                    "modelDocs" to "false",
                    "modelTests" to "false",
                ),
            )
            cleanupOutput.set(true)
        }
        checkNotNull(variant.sources.kotlin).addGeneratedSourceDirectory(generateLoginModels, GenerateTask::outputDir)
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.11.01")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.camera:camera-camera2:1.7.0")
    implementation("androidx.camera:camera-lifecycle:1.7.0")
    implementation("androidx.camera:camera-view:1.7.0")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.core:core:1.18.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-savedstate:2.10.0")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("androidx.work:work-runtime-ktx:2.11.0")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation(composeBom)
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("org.robolectric:robolectric:4.18")
    testImplementation("androidx.work:work-testing:2.11.0")
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
}
