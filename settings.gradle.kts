pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // Mirror ufficiale Google di Maven Central — primo anche qui: i POM
        // transitori dei plugin (es. gson per foojay-resolver) passano da
        // Maven Central, che applica rate-limit agli IP dei datacenter (429).
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Mirror ufficiale Google di Maven Central — usato per primo:
        // repo.maven.apache.org applicava rate-limit (HTTP 429) agli IP
        // dei datacenter, bloccando la risoluzione delle dipendenze.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}

rootProject.name = "SCViewer"
include(":app")

// Foojay toolchain resolver: lets Gradle auto-provision a JDK 21 if the
// system Java is missing jlink / is the wrong version. Must be applied in
// the settings script — it's a settings plugin, not a project plugin.
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.8.0"
}
