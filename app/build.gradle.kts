plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Native code is only needed for the ABIs you ship; arm64-v8a covers every modern phone.
// Override when needed:  ./gradlew assembleDebug -Pshenava.abis=arm64-v8a,armeabi-v7a
val targetAbis: List<String> =
    (project.findProperty("shenava.abis") as String?)?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
        ?: listOf("arm64-v8a")

// Only omit the full-context encoder. The similarly named streaming encoder is essential.
val liteAssets = layout.buildDirectory.dir("generated/liteAssets")
val prepareLiteAssets = tasks.register<Sync>("prepareLiteAssets") {
    from("src/main/assets") { exclude("shenava/encoder.int4.onnx") }
    into(liteAssets)
}

android {
    namespace = "com.shenava.offlineasr"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.shenava.offlineasr"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "1.1.0"
        ndk {
            abiFilters += targetAbis
        }
    }

    flavorDimensions += "speech"
    productFlavors {
        create("full") { dimension = "speech" }
        create("lite") { dimension = "speech" }
    }
    sourceSets {
        getByName("main").assets.setSrcDirs(emptyList<File>())
        getByName("full").assets.srcDir("src/main/assets")
        getByName("lite").assets.srcDir(liteAssets)
    }

    signingConfigs {
        // Test signing only: the release build is signed with the local debug key so it can be
        // installed directly. Use your own keystore for a real Play Store release.
        create("local") {
            val debugKey = File(System.getProperty("user.home"), ".android/debug.keystore")
            if (debugKey.exists()) {
                storeFile = debugKey
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("local")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    androidResources {
        // Keep the ONNX models uncompressed so they can be mapped straight from the APK assets.
        noCompress += listOf("onnx")
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

tasks.matching { it.name.startsWith("preLite") && it.name.endsWith("Build") }.configureEach {
    dependsOn(prepareLiteAssets)
}

dependencies {
    // sherpa-onnx runtime (Kotlin API + JNI libs for arm64-v8a / armeabi-v7a / x86 / x86_64)
    implementation(files("libs/sherpa-onnx-2.0.4.aar"))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    testImplementation("junit:junit:4.13.2")
}
