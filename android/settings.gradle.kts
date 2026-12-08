pluginManagement {
    repositories {
        exclusiveContent {
            forRepository {
                maven("https://maven-central.storage-download.googleapis.com/maven2/") {
                    name = "GoogleCloudMavenCentralKsp"
                }
            }
            filter { includeGroup("com.google.devtools.ksp") }
        }
        mavenCentral()
        google()
        gradlePluginPortal()
    }
    resolutionStrategy.eachPlugin {
        if (requested.id.id == "com.google.devtools.ksp") {
            useModule("com.google.devtools.ksp:symbol-processing-gradle-plugin:${requested.version}")
        }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        exclusiveContent {
            forRepository {
                maven("https://maven-central.storage-download.googleapis.com/maven2/") {
                    name = "GoogleCloudMavenCentralKsp"
                }
            }
            filter { includeGroup("com.google.devtools.ksp") }
        }
        mavenCentral()
        google()
    }
}
rootProject.name = "RacjeKalorie"
include(":app")
