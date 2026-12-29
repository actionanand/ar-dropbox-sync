plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val directAppKey = "" // Set a public Dropbox App Key here to use the direct fallback.
val appKey = providers.environmentVariable("DROPBOX_APP_KEY").filter(String::isNotBlank)
    .orElse(providers.gradleProperty("dropboxAppKey").filter(String::isNotBlank)).orElse(directAppKey).get()
require(appKey.isEmpty() || appKey.matches(Regex("[a-z0-9]{15}"))) { "Invalid Dropbox App Key" }

android {
    namespace = "com.actionanand.ar.dropboxsync.sample"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.actionanand.ar.dropboxsync.sample"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = project.version.toString()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "DROPBOX_APP_KEY", "\"$appKey\"")
        val encryption = providers.gradleProperty("sampleEncryption").map(String::toBooleanStrict).orElse(false).get()
        buildConfigField("boolean", "SAMPLE_ENCRYPTION", encryption.toString())
        manifestPlaceholders["dropboxCallbackScheme"] = if (appKey.isEmpty()) "ar-dropbox-demo" else "db-$appKey"
    }
    buildFeatures { buildConfig = true; compose = true }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
dependencies {
    val tag = project.version.toString()
    when {
        providers.gradleProperty("consumeJitPack").isPresent ->
            implementation("com.github.actionanand.ar-dropbox-sync:dropbox-sync-compose:$tag")
        providers.gradleProperty("consumeLocal").isPresent ->
            implementation("io.github.actionanand.ar:dropbox-sync-compose:$tag")
        else -> implementation(project(":dropbox-sync-compose"))
    }
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.08.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    androidTestImplementation(project(":sync-crypto"))
}
