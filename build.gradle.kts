import com.android.build.gradle.BaseExtension
import com.lagradost.cloudstream3.gradle.CloudstreamExtension
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

buildscript {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }

    dependencies {
        classpath("com.android.tools.build:gradle:8.7.3")
        // Official CloudStream Gradle plugin that builds .cs3 packages and plugins.json
        classpath("com.github.recloudstream.gradle:gradle:master-SNAPSHOT")
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.0")
    }
}

allprojects {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

fun Project.cloudstream(configuration: CloudstreamExtension.() -> Unit) =
    extensions.getByName<CloudstreamExtension>("cloudstream").configuration()

fun Project.android(configuration: BaseExtension.() -> Unit) {
    extensions.findByType(JavaPluginExtension::class.java)?.apply {
        toolchain { languageVersion.set(JavaLanguageVersion.of(17)) }
    }
    extensions.getByName<BaseExtension>("android").configuration()
}

subprojects {
    apply(plugin = "com.android.library")
    apply(plugin = "kotlin-android")
    apply(plugin = "com.lagradost.cloudstream3.gradle")

    cloudstream {
        // Update this if you connect a GitHub repository later.
        setRepo(System.getenv("GITHUB_REPOSITORY") ?: "user/crest")
    }

    android {
        namespace = "com.crest"

        defaultConfig {
            minSdk = 21
            compileSdkVersion(35)
            targetSdk = 35
        }

        compileOptions {
            sourceCompatibility = JavaVersion.VERSION_1_8
            targetCompatibility = JavaVersion.VERSION_1_8
        }

        tasks.withType<KotlinJvmCompile> {
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_1_8)
                freeCompilerArgs.addAll(
                    "-Xno-call-assertions",
                    "-Xno-param-assertions",
                    "-Xno-receiver-assertions"
                )
            }
        }
    }

    dependencies {
        val cloudstream by configurations
        val implementation by configurations
        val testImplementation by configurations

        // Stubs for CloudStream API classes
        cloudstream("com.lagradost:cloudstream3:pre-release")

        implementation(kotlin("stdlib"))
        implementation("com.github.Blatzar:NiceHttp:0.4.11")
        implementation("org.jsoup:jsoup:1.18.3")
        // Keep Jackson pinned at 2.13.1 for compatibility with older Android devices.
        implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1")

        // Local deterministic unit tests for HTML/URL parsing logic
        testImplementation("junit:junit:4.13.2")
        testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
        testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
        // CloudStream's extractor registry constructs Rabbitstream, which links against cryptography-kotlin.
        testImplementation("dev.whyoleg.cryptography:cryptography-core:0.4.0")
        testImplementation("dev.whyoleg.cryptography:cryptography-provider-jdk:0.4.0")
        // The CloudStream Gradle plugin downloads its API stub jar and adds it as compileOnly
        // for the main source set; unit tests need the same jar explicitly.
        testImplementation(files(File(gradle.gradleUserHomeDir, "caches/cloudstream/cloudstream/cloudstream.jar")))
    }
}

tasks.register<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}
