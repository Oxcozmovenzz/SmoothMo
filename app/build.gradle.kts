plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.smoothmo.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.smoothmo.app"
        minSdk = 29
        targetSdk = 34
        versionCode = 10
        versionName = "8.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // the emulator used for testing needs x86_64; the phone build leaves it out
        ndk { abiFilters += if (project.hasProperty("emulator")) listOf("x86_64") else listOf("arm64-v8a", "armeabi-v7a") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("org.opencv:opencv:4.10.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
