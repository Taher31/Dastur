import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Native code is only needed for the ABIs you ship; arm64-v8a covers every modern phone.
// Override when needed:  ./gradlew assembleDebug -Pshenava.abis=arm64-v8a,armeabi-v7a
val targetAbis: List<String> =
    (project.findProperty("shenava.abis") as String?)?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
        ?: listOf("arm64-v8a")

val appVersionName = "1.3.0"
val appVersionCode = 4

// Only omit the full-context encoder. The similarly named streaming encoder is essential.
val liteAssets = layout.buildDirectory.dir("generated/liteAssets")
val prepareLiteAssets = tasks.register<Sync>("prepareLiteAssets") {
    from("src/main/assets") { exclude("shenava/encoder.int4.onnx") }
    into(liteAssets)
}

// ----- AI edition: the pinned Qwen3-0.6B Q4_K_M file is verified and packaged into the APK -----
val qwenFile = "Qwen3-0.6B-Q4_K_M.gguf"
val qwenBytes = 396_705_472L
val qwenSha256 = "ac2d97712095a558e31573f62f466a3f9d93990898b0ec79d7c974c1780d524a"
val qwenSource: File =
    (project.findProperty("dastur.model") as String?)?.let(::file)
        ?: System.getenv("DASTUR_MODEL")?.let(::file)
        ?: rootProject.layout.projectDirectory.file("models/$qwenFile").asFile
val aiAssets = layout.buildDirectory.dir("generated/aiAssets")
val prepareAiAssets = tasks.register("prepareAiAssets") {
    val outDir = aiAssets.get().asFile
    val target = File(outDir, "models/$qwenFile")
    // Keep the stamp outside the assets directory so only model files are packaged.
    val stamp = layout.buildDirectory.file("generated/aiAssets.stamp").get().asFile
    inputs.property("modelPath", qwenSource.absolutePath)
    inputs.property("modelSize", qwenSource.takeIf { it.isFile }?.length() ?: -1L)
    outputs.file(stamp)
    doLast {
        if (!qwenSource.isFile) {
            throw GradleException(
                "AI build needs the Qwen3-0.6B Q4_K_M model ($qwenFile). Put it at $qwenSource " +
                    "or pass -Pdastur.model=<path> / set DASTUR_MODEL."
            )
        }
        if (qwenSource.length() != qwenBytes) {
            throw GradleException("Model size mismatch: ${qwenSource.length()} != $qwenBytes. Refusing an incomplete file.")
        }
        val digest = MessageDigest.getInstance("SHA-256")
        qwenSource.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        if (sha != qwenSha256) throw GradleException("Model SHA-256 mismatch: $sha")
        target.parentFile.mkdirs()
        // Remove the stamp older builds wrote next to the model, so it is never packaged.
        File(outDir, "models/$qwenFile.ok").delete()
        qwenSource.copyTo(target, overwrite = true)
        stamp.writeText("$sha $qwenBytes\n")
    }
}

android {
    namespace = "com.shenava.offlineasr"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.shenava.offlineasr"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
        ndk {
            abiFilters += targetAbis
        }
    }

    flavorDimensions += "edition"
    productFlavors {
        create("full") {
            dimension = "edition"
            buildConfigField("boolean", "BUNDLED_AI", "false")
        }
        create("lite") {
            dimension = "edition"
            buildConfigField("boolean", "BUNDLED_AI", "false")
        }
        create("ai") {
            dimension = "edition"
            buildConfigField("boolean", "BUNDLED_AI", "true")
        }
    }
    sourceSets {
        getByName("main").assets.setSrcDirs(listOf(".tdlib/assets"))
        getByName("main").jniLibs.srcDir(".tdlib/jniLibs")
        getByName("full").assets.srcDir("src/main/assets")
        getByName("lite").assets.srcDir(liteAssets)
        getByName("ai").assets.srcDirs("src/main/assets", aiAssets)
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
            isMinifyEnabled = true
            isShrinkResources = true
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
        // Keep the ONNX and GGUF models uncompressed so they can be mapped straight from the APK assets.
        noCompress += listOf("onnx", "gguf")
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            // 16 KB page size compatibility for Android 15+ devices.
            useLegacyPackaging = false
        }
    }
}

tasks.matching { it.name.startsWith("preLite") && it.name.endsWith("Build") }.configureEach {
    dependsOn(prepareLiteAssets)
}
tasks.matching { it.name.startsWith("preAi") && (it.name.endsWith("Build") || it.name.endsWith("ReleaseBuild")) }
    .configureEach { dependsOn(prepareAiAssets) }

dependencies {
    implementation(files(".tdlib/tdlib.jar"))
    // sherpa-onnx runtime (Kotlin API + JNI libs for arm64-v8a / armeabi-v7a / x86 / x86_64)
    implementation(files("libs/sherpa-onnx-2.0.4.aar"))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Background music playback (Media3 session service) and optional geofencing.
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-session:1.4.1")
    implementation("com.google.android.gms:play-services-location:21.3.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
