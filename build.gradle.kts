plugins {
    id("com.android.library") version "9.3.1" apply false
    id("com.android.application") version "9.3.1" apply false
    kotlin("jvm") version "2.4.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.20" apply false
    id("org.jetbrains.dokka") version "2.3.0" apply false
    id("com.vanniktech.maven.publish") version "0.37.0" apply false
    id("com.vanniktech.maven.publish.base") version "0.37.0" apply false
}
allprojects {
    group = if (providers.gradleProperty("jitpack").isPresent) "com.github.actionanand.ar-dropbox-sync"
        else "io.github.actionanand.ar"
    version = providers.gradleProperty("arVersion").get()
}

subprojects {
    pluginManager.withPlugin("com.vanniktech.maven.publish.base") {
        extensions.configure<com.vanniktech.maven.publish.MavenPublishBaseExtension>("mavenPublishing") {
            coordinates(project.group.toString(), project.name, project.version.toString())
            if (providers.gradleProperty("centralRelease").isPresent) {
                publishToMavenCentral(automaticRelease = false)
                signAllPublications()
            }
            pom {
                name.set("AR Dropbox Sync - " + project.name)
                description.set("Independent Dropbox backup and synchronization for Kotlin Android applications")
                url.set("https://github.com/actionanand/ar-dropbox-sync")
                licenses {
                    license {
                        name.set("Apache License, Version 2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                        distribution.set("repo")
                    }
                }
                developers {
                    developer {
                        id.set("actionanand")
                        name.set("actionanand")
                        url.set("https://github.com/actionanand")
                    }
                }
                scm {
                    url.set("https://github.com/actionanand/ar-dropbox-sync")
                    connection.set("scm:git:https://github.com/actionanand/ar-dropbox-sync.git")
                    developerConnection.set("scm:git:ssh://git@github.com/actionanand/ar-dropbox-sync.git")
                }
            }
        }
    }
}
