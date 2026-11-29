pluginManagement {
    includeBuild("gradle-plugin")
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    // Included in an app's build (a composite build: an app that builds the SDK from this checkout, as
    // @tracewayapp/react-native's android/README.md describes), the SDK is built with the app's Android
    // Gradle plugin: AGP refuses two versions of itself in one build. The app's build names its version.
    val hostAgp = System.getProperty("traceway.agpVersion") ?: System.getenv("TRACEWAY_AGP_VERSION")
    if (!hostAgp.isNullOrBlank()) {
        resolutionStrategy {
            eachPlugin {
                if (requested.id.id == "com.android.library" || requested.id.id == "com.android.application") {
                    useVersion(hostAgp.trim())
                }
            }
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "traceway-android"

include(":traceway")
include(":example")
// A minified release app with the SDK and the plugin, built and run by CI (.github/workflows/minified.yml).
include(":minified-app")
