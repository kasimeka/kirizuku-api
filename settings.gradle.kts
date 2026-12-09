pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    plugins {
        // AGP must match the phone's dev setup and kirizuku's build, which includes this one; don't bump it on its own.
        id("com.android.library") version "9.2.1"
        id("dev.rikka.tools.refine") version "4.4.0"
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "kirizuku-api"

// The slices, each one module; kirizuku depends on them as kirizuku.api:<name> (build.gradle.kts).
include(":protocol", ":client", ":provider", ":server", ":kish", ":log")
