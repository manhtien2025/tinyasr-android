plugins {
    id("com.android.application")
}

android {
    namespace = "com.manhtien.tinyasr"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.manhtien.tinyasr"
        minSdk = 26
        targetSdk = 34
        versionCode = 10
        versionName = "1.5.0"

        ndk {
            abiFilters.add("arm64-v8a")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        getByName("debug") {
            isMinifyEnabled = false
        }
        getByName("release") {
            isMinifyEnabled = false
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

dependencies {
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.19.1")
}
