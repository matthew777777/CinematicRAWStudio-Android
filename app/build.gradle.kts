plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.matthew.crs"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    ndkVersion = "30.0.16248370"

    defaultConfig {
        // Isolated device validation can coexist with a differently signed installed release.
        applicationId = providers.gradleProperty("crsApplicationId").orElse("com.matthew.crs").get()
        minSdk = 30
        targetSdk = 37
        versionCode = 12
        versionName = "0.12.0"
        // -PtestRunner=androidx.test.runner.AndroidJUnitRunner for the JUnit device tests (Firebase Test Lab runs only those).
        testInstrumentationRunner = (project.findProperty("testRunner") as String?) ?: "com.matthew.crs.ProjectInstrumentation"
        // As RawLens: 64- and 32-bit ARM, so every device that runs RawLens runs this app.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        externalNativeBuild { cmake { arguments += listOf("-DANDROID_STL=c++_shared") } }
    }
    // Device tests and benchmarks run on deviceTest: release in every respect
    // but R8 (as RawLens). The minified APK cannot host instrumentation (R8 removes
    // Kotlin runtime classes the test APK needs), so it gets a manual smoke run per release.
    testBuildType = (project.findProperty("testBuildType") as String?) ?: "deviceTest"
    signingConfigs {
        // Release builds sign with a real key via environment (as RawLens):
        // CRS_KEYSTORE (absolute path), CRS_KEY_ALIAS, CRS_KEYSTORE_PASSWORD, CRS_KEY_PASSWORD.
        // A CRS_KEYSTORE that does not exist fails the build rather than
        // shipping a wrongly signed APK. Without it, the debug key is used
        // (fresh checkouts build and install with no secret).
        val keystorePath = System.getenv("CRS_KEYSTORE")
        if (!keystorePath.isNullOrBlank()) {
            create("releaseEnv") {
                val keystoreFile = file(keystorePath)
                if (!keystoreFile.exists()) error("CRS_KEYSTORE points at a missing file: $keystorePath")
                fun env(name: String) = System.getenv(name)?.takeIf { it.isNotEmpty() }
                    ?: error("CRS_KEYSTORE is set but $name is missing")
                storeFile = keystoreFile
                storePassword = env("CRS_KEYSTORE_PASSWORD")
                keyAlias = env("CRS_KEY_ALIAS")
                keyPassword = env("CRS_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            isJniDebuggable = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // The CRS_KEYSTORE key when provided, otherwise the debug key.
            signingConfig = signingConfigs.findByName("releaseEnv") ?: signingConfigs.getByName("debug")
            // Native code is CMake Release (-O3). For benchmarks force full AOT after install:
            //   adb shell cmd package compile -m speed -f com.matthew.crs
            externalNativeBuild { cmake { arguments += listOf("-DCMAKE_BUILD_TYPE=Release") } }
        }
        create("deviceTest") {
            initWith(getByName("release"))
            isMinifyEnabled = false
            isShrinkResources = false
            matchingFallbacks += listOf("release")
        }
    }
    buildFeatures { compose = true }
    // The log writer is tested on the JVM, as in RawLens; Android calls there return defaults.
    testOptions { unitTests.isReturnDefaultValues = true }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "4.4.5" } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.documentfile:documentfile:1.1.0")
    testImplementation("junit:junit:4.13.2")
    // Device tests Firebase Test Lab can run (it needs a JUnit runner); ProjectInstrumentation stays the default.
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20261213")
}
