import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Signing data stays out of git: android/keystore.properties (see README) or EZBERLE_* environment variables
val keystoreProps = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
fun signing(key: String, env: String): String? = keystoreProps.getProperty(key) ?: System.getenv(env)

val releaseAlias = signing("keyAlias", "EZBERLE_KEY_ALIAS")
val releasePassword = signing("storePassword", "EZBERLE_KEYSTORE_PASS")
val releaseKeystore = signing("storeFile", "EZBERLE_KEYSTORE_PATH")?.let { rootProject.file(it) }
    // The key of the app's private predecessor must never sign this one
    ?.takeIf { it.exists() && releaseAlias == "ezberle" }

android {
    namespace = "app.ezberle"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.ezberle"
        minSdk = 24
        targetSdk = 35
        versionCode = 7
        versionName = "3.0.0"

        // Strip 80+ unused locale resource tables from dependencies
        resourceConfigurations += listOf("en", "tr")
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true // one file for every phone
        }
    }

    signingConfigs {
        if (releaseKeystore != null && releasePassword != null) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = releasePassword
                keyAlias = releaseAlias
                keyPassword = signing("keyPassword", "EZBERLE_KEY_PASS") ?: releasePassword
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
            // Without the key the APK stays unsigned and cannot be installed. It must never fall back to
            // the debug key: such an APK looks fine but does not update the installed app.
            signingConfig = signingConfigs.findByName("release")
        }
        debug {
            isMinifyEnabled = false
        }
        // Same shrunk code as release, for trying it on an emulator. Its own id keeps it apart from the real app.
        create("shrunk") {
            initWith(getByName("release"))
            applicationIdSuffix = ".shrunk"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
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
            excludes += setOf("lib/x86/**", "lib/x86_64/**") // no phones; would double the universal APK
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
    testImplementation("org.json:json:20240303")
}
