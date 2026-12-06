import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// CI passes BUILD_NUMBER (the workflow run number); the app compares it with the newest GitHub release.
val buildNumber = (System.getenv("BUILD_NUMBER") ?: "0").toIntOrNull() ?: 0

// One stable key for every build, local and CI, or Android refuses updates (and an uninstall deletes the vault).
// Local: android/keystore/keystore.properties (not in git). CI: XVAULT_KEYSTORE_* environment variables.
val ksProps = Properties().apply {
    val f = rootProject.file("keystore/keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val ksFile = System.getenv("XVAULT_KEYSTORE_PATH") ?: ksProps.getProperty("storeFile")?.let { rootProject.file(it).path }
val ksPassword = System.getenv("XVAULT_KEYSTORE_PASSWORD") ?: ksProps.getProperty("storePassword")
val ksAlias = System.getenv("XVAULT_KEY_ALIAS") ?: ksProps.getProperty("keyAlias")

android {
    namespace = "app.xvault"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.xvault"
        minSdk = 29
        targetSdk = 35
        versionCode = maxOf(buildNumber, 1)
        versionName = "1.0.$buildNumber"
    }

    signingConfigs {
        if (ksFile != null && ksPassword != null && ksAlias != null) {
            create("stable") {
                storeFile = file(ksFile)
                storePassword = ksPassword
                keyAlias = ksAlias
                keyPassword = ksPassword
            }
        }
    }

    buildTypes {
        val stable = signingConfigs.findByName("stable")
        debug {
            if (stable != null) signingConfig = stable
        }
        release {
            isMinifyEnabled = false
            signingConfig = stable
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.androidx.work)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.fragment)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}
