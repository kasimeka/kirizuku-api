import com.android.build.api.dsl.LibraryExtension
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.dsl.KotlinAndroidProjectExtension

plugins {
    id("com.android.library") apply false
}

// The settings every slice shares: SDK levels, strict Kotlin and lint. Kept in sync with flake.nix.
subprojects {
    group = "kirizuku.api"

    pluginManager.withPlugin("com.android.library") {
        extensions.configure<LibraryExtension> {
            namespace = "kirizuku.api.${project.name}"
            compileSdk = 37
            buildToolsVersion = "36.0.0"
            ndkVersion = "29.0.14206865"
            defaultConfig {
                minSdk = 24
            }
            lint {
                warningsAsErrors = true
                abortOnError = true
                checkAllWarnings = true
                checkReleaseBuilds = true
                checkDependencies = false
                explainIssues = true
                disable +=
                    setOf(
                        "AndroidGradlePluginVersion", // pinned to the phone's dev setup (settings.gradle.kts)
                        "GradleDependency", // pinned to the phone's dev setup
                        "NewerVersionAvailable", // pinned to the phone's dev setup
                    )
            }
        }
        extensions.configure<KotlinAndroidProjectExtension> {
            explicitApi()
            jvmToolchain(21)
            compilerOptions {
                allWarningsAsErrors.set(true)
                progressiveMode.set(true)
                jvmDefault.set(JvmDefaultMode.NO_COMPATIBILITY)
                freeCompilerArgs.addAll("-Xsam-conversions=indy", "-Xassertions=jvm")
            }
        }
    }
}

// detekt (the dev shell's, configured by detekt.yml) over every Kotlin source and build script; any finding fails
// `check`.
val slices = listOf("protocol", "client", "provider")
val detektSources =
    slices.flatMap { listOf("$it/src", "$it/build.gradle.kts") } +
        listOf("build.gradle.kts", "settings.gradle.kts", "scripts/dependency-analysis.init.gradle.kts")
val detekt =
    tasks.register<Exec>("detekt") {
        group = "verification"
        val report = layout.buildDirectory.file("reports/detekt.txt")
        inputs.files(detektSources.map { file(it) }, file("detekt.yml"))
        outputs.file(report)
        workingDir = rootDir
        commandLine(
            "detekt",
            "--all-rules",
            "--build-upon-default-config",
            "--config",
            "detekt.yml",
            "--input",
            detektSources.joinToString(","),
            "--report",
            "txt:${report.get().asFile}",
        )
    }

tasks.register("check") {
    group = "verification"
    description = "Every module's lint and unit tests, and detekt"
    dependsOn(detekt)
    dependsOn(subprojects.map { "${it.path}:check" })
}
