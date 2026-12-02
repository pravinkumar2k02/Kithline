pluginManagement {
    repositories {
        google {
            content {
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
                includeGroupAndSubgroups("androidx")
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

rootProject.name = "Kithline"

include(":protocol")
include(":core-common", ":core-model", ":core-crypto", ":core-network", ":core-engine", ":core-testing")
include(":server")

// KITHLINE_SERVER_ONLY=true leaves the Android modules out, so the server builds without an Android SDK.
if (System.getenv("KITHLINE_SERVER_ONLY") != "true") {
    include(":core-database", ":core-designsystem")
    include(":feature-onboarding", ":feature-contacts", ":feature-chat", ":feature-calls", ":feature-settings")
    include(":app")
}
