import java.util.Properties

// Tairoto on a watch: a small lagoon on the wrist, with the same engine and
// the same creatures as the phone. A standalone Wear OS app.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

// The upload key for Play, from local.properties or the environment (CI):
// tairoto.upload.storeFile, .storePassword, .keyAlias, .keyPassword, or
// TAIROTO_UPLOAD_STORE_FILE and so on. Without it a release build is signed with
// the debug key, to install for checking; Play refuses such a bundle.
val localProperties = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
fun uploadSetting(name: String): String? =
    localProperties.getProperty("tairoto.upload.$name")
        ?: System.getenv("TAIROTO_UPLOAD_" + name.replace(Regex("([A-Z])"), "_$1").uppercase())
val uploadStoreFile = uploadSetting("storeFile")
val tairotoVersionCode = providers.gradleProperty("tairoto.versionCode").get().toInt()
val tairotoVersionName = providers.gradleProperty("tairoto.versionName").get()

android {
    namespace = "com.jpcottin.tairoto.wear"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    signingConfigs {
        if (uploadStoreFile != null) {
            create("upload") {
                storeFile = rootProject.file(uploadStoreFile)
                storePassword = uploadSetting("storePassword")
                keyAlias = uploadSetting("keyAlias")
                keyPassword = uploadSetting("keyPassword")
            }
        }
    }

    defaultConfig {
        // The same id as the phone app: one listing, a watch APK beside the phone one.
        applicationId = "com.jpcottin.tairoto"
        minSdk = 30
        targetSdk = 37
        versionCode = tairotoVersionCode * 10 + 1
        versionName = tairotoVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("upload") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":engine"))
    implementation(project(":core:world"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
