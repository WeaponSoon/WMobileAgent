pluginManagement {
    repositories {
        maven {
            url = uri("https://maven.cefrium.com")
            content { includeGroup("com.cefrium") }
        }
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
        maven {
            url = uri("https://maven.cefrium.com")
            content { includeGroup("com.cefrium") }
        }
    }
}

rootProject.name = "WMobileAgent"
include(":app")
