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

rootProject.name = "QingJian"
include(":core", ":domain", ":paddle-ocr-sdk", ":app")
project(":paddle-ocr-sdk").projectDir = file(".tools/ocr-ab/sdk")
