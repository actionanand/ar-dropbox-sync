plugins { id("com.android.library"); id("com.vanniktech.maven.publish") }
android {
    namespace = "com.actionanand.ar.dropboxsync"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
dependencies {
    api(project(":sync-core"))
    implementation(project(":sync-crypto"))
    // Consumer manifests declare the SDK callback activity and need its class for Android lint.
    api("com.dropbox.core:dropbox-android-sdk:7.1.0")
    implementation("androidx.work:work-runtime-ktx:2.10.5")
    implementation("androidx.lifecycle:lifecycle-process:2.9.4")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation(kotlin("test-junit"))
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.room:room-runtime:2.6.1")
    androidTestImplementation(project(":dropbox-sync-test-host"))
    androidTestImplementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
}
