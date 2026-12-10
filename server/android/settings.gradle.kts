pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "synkro-android-server"

include(
    ":app",
    ":core-server",
    ":core-events",
    ":core-privileges",
    ":feature-screen",
    ":feature-notifications",
    ":feature-sms",
    ":feature-commands",
    ":feature-location",
    ":feature-files",
    ":feature-connectivity",
    ":feature-battery",
)
