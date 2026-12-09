pluginManagement {
    repositories {
        val ciMirror = providers.gradleProperty("CALORIE_CI_MAVEN_MIRROR").orNull == "true"
        exclusiveContent {
            forRepository {
                maven("https://maven-central.storage-download.googleapis.com/maven2/") {
                    name = "GoogleCloudMavenCentralKsp"
                }
            }
            filter { includeGroup("com.google.devtools.ksp") }
        }
        if (ciMirror) {
            google {
                content {
                    includeGroupByRegex("com\\.android(\\..*)?")
                    includeGroupByRegex("androidx(\\..*)?")
                    includeGroup("com.google.testing.platform")
                }
            }
            maven("https://maven-central.storage-download.googleapis.com/maven2/") {
                name = "GoogleCloudMavenCentral"
            }
        }
        mavenCentral()
        if (!ciMirror) google()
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
        val ciMirror = providers.gradleProperty("CALORIE_CI_MAVEN_MIRROR").orNull == "true"
        exclusiveContent {
            forRepository {
                maven("https://maven-central.storage-download.googleapis.com/maven2/") {
                    name = "GoogleCloudMavenCentralKsp"
                }
            }
            filter { includeGroup("com.google.devtools.ksp") }
        }
        if (ciMirror) {
            google {
                content {
                    includeGroupByRegex("com\\.android(\\..*)?")
                    includeGroupByRegex("androidx(\\..*)?")
                    includeGroup("com.google.testing.platform")
                }
            }
            maven("https://maven-central.storage-download.googleapis.com/maven2/") {
                name = "GoogleCloudMavenCentral"
            }
        }
        mavenCentral()
        if (!ciMirror) google()
    }
}
rootProject.name = "RacjeKalorie"
include(":app")
