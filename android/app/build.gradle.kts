plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.lrizio.reflectoractivity"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.lrizio.reflectoractivity"
        minSdk = 29
        targetSdk = 34
        versionCode = 10201
        versionName = "1.2.1"
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed with the local debug key so the APK can be sideloaded; not for the Play Store.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { checkReleaseBuilds = false; abortOnError = false }
    // The web UI is shared with the PC app: index.html and guide.html come straight from ../public
    sourceSets["main"].assets.srcDir(file("../../public"))
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("io.socket:socket.io-client:1.0.2") { exclude(group = "org.json", module = "json") } // TGIF runs socket.io v2
}
