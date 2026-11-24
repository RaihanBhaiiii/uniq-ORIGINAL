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
        // GeckoView and its ExoPlayer integration are published by Mozilla.
        maven("https://maven.mozilla.org/maven2/")
    }
}

rootProject.name = "UniqBrowser"
include(":app")
