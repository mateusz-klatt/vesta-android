plugins {
    // The root Sonar task resolves Android variants through AGP's API.
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.10" apply false
    id("org.sonarqube") version "7.6.0.18749"
}

sonar {
    properties {
        property("sonar.projectKey", "mateusz-klatt_vesta-android")
        property("sonar.organization", "mateusz-klatt")
        property("sonar.host.url", "https://sonarcloud.io")
        property(
            "sonar.coverage.jacoco.xmlReportPaths",
            layout.projectDirectory.file("app/build/reports/coverage/test/debug/report.xml").asFile.absolutePath,
        )
    }
}
