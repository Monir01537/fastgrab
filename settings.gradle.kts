pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Only for the NewPipe library, which is not published anywhere else.
        maven("https://jitpack.io") {
            content { includeGroupByRegex("(?i)com\\.github\\.teamnewpipe.*") }
        }
    }
}
rootProject.name = "FastGrab"
include(":app")
