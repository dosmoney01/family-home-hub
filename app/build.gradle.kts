plugins {
    id("com.android.application")
}

android {
    namespace = "com.dosanjos.familyhomehub"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.dosanjos.familyhomehub"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "2.4"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("androidx.webkit:webkit:1.17.0")
    implementation("androidx.exifinterface:exifinterface:1.4.2")
}
