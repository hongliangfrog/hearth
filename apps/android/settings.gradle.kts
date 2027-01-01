pluginManagement {
    includeBuild("build-logic")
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

rootProject.name = "hearth-android"

include(":app")
include(":core:model")
include(":core:designsystem")
include(":core:network")
include(":core:data")
include(":core:ui")
include(":core:signals")
include(":feature:onboarding")
include(":feature:today")
include(":feature:chat")
include(":feature:advice")
include(":feature:reminders")
include(":feature:memory")
include(":feature:settings")
include(":feature:butler")
