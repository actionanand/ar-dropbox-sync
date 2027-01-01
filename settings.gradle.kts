pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (providers.gradleProperty("consumeLocal").isPresent) mavenLocal()
        else if (providers.gradleProperty("consumeJitPack").isPresent) maven("https://jitpack.io") { content { includeGroup("com.github.actionanand.ar-dropbox-sync") } }
        google()
        mavenCentral()
    }
}
rootProject.name = "ar-dropbox-sync"
include(":sync-core", ":sync-crypto", ":dropbox-sync", ":dropbox-sync-compose", ":sample-app")
include(":dropbox-sync-test-host")
