plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.nq.callptt"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.nq.callptt"
        minSdk = 26
        targetSdk = 34
        // CI bumps this every build so each APK installs as an update over the previous one
        versionCode = 10 + (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0)
        versionName = "1.3." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
    }

    // One permanent key: every build is signed the same way, so Android accepts it as an update.
    // The key file is password-protected; the password lives only in the GitHub secret NQ_KEYSTORE_PASSWORD.
    val nqKeyPass: String? = System.getenv("NQ_KEYSTORE_PASSWORD")
    signingConfigs {
        create("nq") {
            storeFile = rootProject.file("signing/nq-release.p12")
            storeType = "PKCS12"
            storePassword = nqKeyPass
            keyAlias = "nq"
            keyPassword = nqKeyPass
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (nqKeyPass.isNullOrEmpty()) signingConfigs.getByName("debug") else signingConfigs.getByName("nq")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
}

ksp { arg("room.schemaLocation", "$projectDir/schemas") }

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.03")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
}
