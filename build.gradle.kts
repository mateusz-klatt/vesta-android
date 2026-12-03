plugins {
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
