import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvm {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    sourceSets {
        val jvmMain by getting {
            kotlin.srcDir("src/main/kotlin")
            dependencies {
                implementation(project(":composeApp"))
                implementation(project(":core"))
                implementation(project(":domain"))
                implementation(project(":data"))
                implementation(project(":data:local"))
                implementation(project(":data:download"))
                implementation(project(":platform"))
                implementation(project(":sources:contracts"))
                implementation(project(":sources:engine"))
                implementation(project(":sources:config"))
                implementation("com.squareup.okhttp3:okhttp:4.12.0")
                implementation(libs.androidx.room.runtime)
                implementation(libs.androidx.sqlite.bundled)
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.ktor.client.core)
                implementation(libs.ktor.client.cio)
                implementation(libs.ksoup)
                implementation(libs.okio)
                implementation(libs.cryptography.core)
                implementation(libs.cryptography.provider.optimal)
            }
        }
        val jvmTest by getting {
            kotlin.srcDir("src/test/kotlin")
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.junit)
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}

val jvmMainCompilation = kotlin.jvm().compilations.getByName("main")

tasks.register<JavaExec>("run") {
    group = "verification"
    description = "Run the real-runtime source health and migration dry-run suite."
    mainClass.set("me.manga.kira.health.SourceHealthRunnerMainKt")
    classpath(
        jvmMainCompilation.output.allOutputs,
        configurations.named("jvmRuntimeClasspath"),
    )
    workingDir = rootProject.projectDir
}

tasks.register("test") {
    group = "verification"
    description = "Runs the JVM offline unit tests for :source-health-runner."
    dependsOn("jvmTest")
}
