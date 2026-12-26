import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.yasemin.kurantekrar"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.yasemin.kurantekrar"
        minSdk = 24
        targetSdk = 35
        versionCode = 4
        versionName = "2.0.1"

        // Strip 80+ unused locale resource tables from dependencies
        resourceConfigurations += listOf("tr")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("KURAN_KEYSTORE_PATH")
                ?: "${System.getProperty("user.home")}/.android/kurantekrar-release.jks"
            val ksFile = File(keystorePath)
            if (ksFile.exists()) {
                storeFile = ksFile
                storePassword = System.getenv("KURAN_KEYSTORE_PASS") ?: "kurantekrar2026"
                keyAlias = System.getenv("KURAN_KEY_ALIAS") ?: "kurantekrar"
                keyPassword = System.getenv("KURAN_KEY_PASS") ?: "kurantekrar2026"
            }
        }
    }

    buildTypes {
        release {
            // Full R8 code shrinking, class optimization & unused resource stripping
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val relConfig = signingConfigs.findByName("release")
            signingConfig = if (relConfig?.storeFile?.exists() == true) {
                relConfig
            } else {
                signingConfigs.getByName("debug")
            }
        }
        debug {
            isMinifyEnabled = false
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
        buildConfig = false
        resValues = false
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/DEPENDENCIES",
                "META-INF/*.kotlin_module",
                "META-INF/*.version",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json"
            )
        }
    }
}

dependencies {
    val youtubedlAndroid = "0.18.1"
    implementation("io.github.junkfood02.youtubedl-android:library:$youtubedlAndroid") {
        // App uses pure framework widgets + ComponentActivity; exclude AppCompat bloat
        exclude(group = "androidx.appcompat", module = "appcompat")
    }
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:$youtubedlAndroid") {
        exclude(group = "androidx.appcompat", module = "appcompat")
    }

    // Open-source Jetpack Media3 core (ExoPlayer + MediaSessionService) for ultra-fast local MP3/MP4 & lock-screen playback (no bloated media3-ui)
    val media3Version = "1.5.1"
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-session:$media3Version")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    testImplementation("junit:junit:4.13.2")
}
