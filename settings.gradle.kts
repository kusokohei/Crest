rootProject.name = "CrestCloudstreamPlugins"

// Lets Gradle automatically download a compatible JDK 17 toolchain when needed.
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.9.0"
}

// Single-provider setup to start cleanly.
include("Crest")
