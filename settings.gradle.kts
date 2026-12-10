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
    }
}

rootProject.name = "miloco3"

include(
    ":core-domain",
    ":core-storage",
    ":core-fusion",
    ":core-inference",
    ":core-ear",
    ":core-harness",
    ":core-miot",
    ":core-server",
    ":core-media-android",
    ":server-host",
    ":eval",
    ":app",
)
