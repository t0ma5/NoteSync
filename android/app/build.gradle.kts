import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val signing = rootProject.file("keystore.properties").takeIf { it.exists() }?.let { file ->
    Properties().apply { file.inputStream().use { load(it) } }
}

android {
    namespace = "notesync.app"
    compileSdk { version = release(37) { minorApiLevel = 1 } }

    defaultConfig {
        applicationId = "notesync.app"
        minSdk = 26
        targetSdk = 37
        // Goes up with every build on GitHub, so each one installs over the one before
        versionCode = providers.environmentVariable("GITHUB_RUN_NUMBER").orNull?.toInt() ?: 1
        versionName = "0.1.${versionCode}"
    }

    signingConfigs {
        if (signing != null) {
            create("release") {
                storeFile = rootProject.file(signing.getProperty("storeFile"))
                storePassword = signing.getProperty("storePassword")
                keyAlias = signing.getProperty("keyAlias")
                keyPassword = signing.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        // Only for apps that share a password with a website
        disable += "CredManMissingDal"
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    // Values that the extension and the app must agree on
    sourceSets.getByName("test").resources.directories.add(rootProject.file("../test/shared").path)
}

tasks.withType<Test>().configureEach {
    systemProperty("screenshots", layout.buildDirectory.dir("screenshots").get().asFile.path)
    // Set by tools/cross-check.mjs
    inputs.property("pairingCode", providers.environmentVariable("PAIRING_CODE").orElse(""))
    maxHeapSize = "2g"
    testLogging {
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.core.remoteviews)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.view)
    // Without its part for Google Play services: Android 14 and later can do this by themselves
    implementation(libs.androidx.credentials)
    implementation(libs.zxing.core)

    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    debugImplementation(platform(libs.androidx.compose.bom))
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
