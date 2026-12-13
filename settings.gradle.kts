pluginManagement {
    repositories {
        // Google first, limited to the groups it hosts: the Android Gradle plugin and AndroidX are
        // not on Maven Central, and asking Central for them first spends its rate limit on misses.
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

rootProject.name = "MetaTheatre"
include(":app")
