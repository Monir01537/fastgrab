plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.fastgrab"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.fastgrab"
        minSdk = 26 // Android 8. Android 10 is API 29.
        targetSdk = 34
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionName = "3.0.$versionCode"
        // The yt-dlp that the build put into res/raw. Empty means the library's own copy is used.
        resValue("string", "ytdlp_version", System.getenv("YTDLP_VERSION") ?: "")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // One small APK per processor type instead of a single large one.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = false
        }
    }

    val keystore = System.getenv("FASTGRAB_KEYSTORE")?.let(::file)?.takeIf { it.isFile }
    if (keystore != null) {
        signingConfigs.create("fastgrab") {
            storeFile = keystore
            storePassword = System.getenv("FASTGRAB_KEYSTORE_PASSWORD")
            keyAlias = "fastgrab"
            keyPassword = System.getenv("FASTGRAB_KEYSTORE_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("fastgrab") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true // The NewPipe library uses newer Java functions.
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        // yt-dlp, FFmpeg and aria2 run as programs. Android 10 only allows that for
        // files unpacked into the app's native library folder.
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.zip.so"
        }
        resources.excludes += setOf("META-INF/{AL2.0,LGPL2.1}", "META-INF/DEPENDENCIES", "DebugProbesKt.bin")
    }

    sourceSets {
        getByName("test").java.srcDir("src/sharedTest/java")
        getByName("androidTest").java.srcDir("src/sharedTest/java")
    }

    lint { checkReleaseBuilds = false }
}

kotlin {
    compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 }
}

dependencies {
    val compose = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(compose)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    val media3 = "1.5.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-session:$media3")

    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.27.2")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.4")

    val engines = "0.18.1"
    implementation("io.github.junkfood02.youtubedl-android:library:$engines")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:$engines")
    implementation("io.github.junkfood02.youtubedl-android:aria2c:$engines")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
}
