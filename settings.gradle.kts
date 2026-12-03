pluginManagement {
    repositories {
        if (providers.environmentVariable("GITHUB_ACTIONS").orNull == "true") {
            maven("https://maven-central.storage-download.googleapis.com/maven2/") {
                content {
                    includeGroup("org.jetbrains.kotlin.plugin.compose")
                    includeGroup("org.jetbrains.kotlin")
                }
            }
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (providers.environmentVariable("GITHUB_ACTIONS").orNull == "true") {
            // Hosted runners can get rate limited while resolving test tooling from Maven Central.
            maven("https://maven-central.storage-download.googleapis.com/maven2/") {
                content {
                    includeGroup("org.jacoco")
                    includeGroup("org.ow2.asm")
                    includeModule("org.ow2", "ow2")
                    includeGroup("org.robolectric")
                }
            }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "Vesta"
include(":app")
