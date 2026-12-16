plugins {
    id("com.android.application")
    id("com.chaquo.python")
}

android {
    namespace = "com.example.jannatai"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.jannatai"
        minSdk = 24
        targetSdk = 35

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }

    }

    flavorDimensions += "distribution"

    productFlavors {
        create("full") {
            dimension = "distribution"
        }

        create("previewNoNotification") {
            dimension = "distribution"
            applicationIdSuffix = ".test"
            versionNameSuffix = "-test"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

chaquopy {
    defaultConfig {
        version = "3.13"
        pip {
            install("flask")
        }
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
}

configurations.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "org.jetbrains.kotlin" &&
            requested.name.startsWith("kotlin-stdlib")) {
            useVersion("1.8.22")
        }
    }
}
