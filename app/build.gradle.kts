plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.codeclou.xampp"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.codeclou.xampp"
        minSdk = 26
        // Deliberately 28: from targetSdk 29 Android forbids exec() of files in the app's
        // data dir (W^X), which is how httpd/mariadbd/php are launched. Sideload only.
        targetSdk = 28
        versionCode = 7
        versionName = "0.2.0"

        ndk { abiFilters += "arm64-v8a" }
    }

    buildFeatures { viewBinding = true }

    // The rootfs asset (.bin = gzip tar; a .gz name gets unpacked by asset merging) is already compressed; storing it avoids a slow recompress
    // and lets AssetManager report its size for the progress bar.
    androidResources { noCompress += "bin" }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    lint {
        // targetSdk 28 trips ExpiredTargetSdkVersion on release builds; that is intended here.
        abortOnError = false
        checkReleaseBuilds = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions { jvmTarget = "11" }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)

    testImplementation(libs.junit)
}
