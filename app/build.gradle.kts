import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing: signing/keystore.properties locally, or VIDGRAB_* environment variables on CI.
// Without either, release builds fall back to the debug key (fine for trying things, not for updates).
val signingProps = Properties().apply {
    val f = rootProject.file("signing/keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingValue(prop: String, env: String): String? = signingProps.getProperty(prop) ?: System.getenv(env)
val releaseStoreFile = signingValue("storeFile", "VIDGRAB_KEYSTORE")?.let { rootProject.file(it) }

android {
    namespace = "app.vidgrab"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.vidgrab"
        minSdk = 24
        targetSdk = 35
        versionCode = 33
        versionName = "4.3.1"
    }

    signingConfigs {
        create("release") {
            if (releaseStoreFile != null && releaseStoreFile.exists()) {
                storeFile = releaseStoreFile
                storePassword = signingValue("storePassword", "VIDGRAB_KEYSTORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "VIDGRAB_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "VIDGRAB_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (releaseStoreFile?.exists() == true) signingConfigs.getByName("release")
            else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    // Robolectric starts the real screens in local tests (ScreenSmokeTest).
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

// Name the APK after the app version, e.g. VidGrab-2.1.apk.
android.applicationVariants.all {
    val version = versionName
    outputs.all {
        (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName =
            if (buildType.name == "release") "VidGrab-$version.apk" else "VidGrab-$version-${buildType.name}.apk"
    }
}

dependencies {
    implementation("androidx.webkit:webkit:1.12.1")
    // Video converter (re-encodes saved videos). 1.9.x is the newest line that builds against SDK 35.
    implementation("androidx.media3:media3-transformer:1.9.4")
    implementation("androidx.media3:media3-effect:1.9.4")
    implementation("androidx.media3:media3-common:1.9.4")
    // Rebuilding downloads as MP4 (stream readers and the MP4 writer).
    implementation("androidx.media3:media3-extractor:1.9.4")
    implementation("androidx.media3:media3-muxer:1.9.4")
    implementation("androidx.media3:media3-container:1.9.4")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303") // real JSON in local tests (Android's is a stub there)
    testImplementation("org.robolectric:robolectric:4.18.1")
}
