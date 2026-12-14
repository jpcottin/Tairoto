import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.screenshot)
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
    namespace = "com.jpcottin.tairoto"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    experimentalProperties["android.experimental.enableScreenshotTest"] = true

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
        applicationId = "com.jpcottin.tairoto"
        minSdk = 30
        targetSdk = 37
        versionCode = tairotoVersionCode * 10
        versionName = tairotoVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("upload") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
        aidl = false
        shaders = false
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
        // Lets espresso-device fold and unfold a foldable emulator from a test.
        emulatorControl {
            enable = true
        }
    }
    // A guest on a software GPU can take seconds to answer a property query.
    installation {
        timeOutInMs = 120_000
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

kotlin {
    jvmToolchain(17)
    compilerOptions {
        freeCompilerArgs.addAll(
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
        )
    }
}

screenshotTests {
    imageDifferenceThreshold = 0.01f
}

dependencies {
    implementation(project(":engine"))
    implementation(project(":core:net"))

    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    androidTestImplementation(composeBom)
    screenshotTestImplementation(composeBom)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.compose.material3.adaptive)
    implementation(libs.androidx.compose.material3.adaptive.layout)
    implementation(libs.androidx.compose.material3.adaptive.navigation3)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.runtime.tracing)

    screenshotTestImplementation(libs.androidx.compose.ui.tooling)
    screenshotTestImplementation(libs.screenshot.validation.api)

    testImplementation(libs.junit)
    testImplementation(testFixtures(project(":core:world")))
    androidTestImplementation(testFixtures(project(":core:world")))
    testImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.uiautomator)
    androidTestImplementation(libs.androidx.test.espresso.core)
    androidTestImplementation(libs.androidx.test.espresso.device)
    androidTestImplementation(libs.kotlinx.coroutines.test)
}
