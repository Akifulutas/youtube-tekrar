import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Signing data stays out of git: android/keystore.properties (see README) or KURAN_* environment variables
val keystoreProps = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
fun signing(key: String, env: String): String? = keystoreProps.getProperty(key) ?: System.getenv(env)

val releaseKeystore = rootProject.file(
    signing("storeFile", "KURAN_KEYSTORE_PATH")
        ?: "${System.getProperty("user.home")}/.android/kurantekrar-release.jks"
)
val releasePassword = signing("storePassword", "KURAN_KEYSTORE_PASS")

android {
    namespace = "com.yasemin.kurantekrar"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.yasemin.kurantekrar"
        minSdk = 24
        targetSdk = 35
        versionCode = 6
        versionName = "2.1.0"

        // Strip 80+ unused locale resource tables from dependencies
        resourceConfigurations += listOf("tr")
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
        if (releaseKeystore.exists() && releasePassword != null) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = releasePassword
                keyAlias = signing("keyAlias", "KURAN_KEY_ALIAS") ?: "kurantekrar"
                keyPassword = signing("keyPassword", "KURAN_KEY_PASS") ?: releasePassword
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
    testImplementation("org.json:json:20240303")
}
