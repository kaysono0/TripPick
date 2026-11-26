import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

// M5 release signing: the keystore and passwords are local-only (keystore.properties and
// .local/ are git-ignored). Keep the same key to allow in-place upgrades.
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}

// EMAS credentials are local-only (local.properties preferred, keystore.properties fallback);
// empty values keep crash reporting disabled.
val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
fun localProp(name: String): String =
    (localProperties.getProperty(name) ?: keystoreProperties.getProperty(name)).orEmpty()
        .replace("\\", "\\\\").replace("\"", "\\\"")

// 云真机相册是空的，主流程跑不起来。开启后把 .local/testmedia/assets/selftest 下的
// 图片打进 APK，首次启动写入 Pictures/SweepPhotoTest/。图片在 .local 下，不入库；
// 正式包不带该开关，也不含这些 assets。
val seedTestMedia = (findProperty("seedTestMedia") as String?)?.toBoolean() ?: false
val testMediaDir = rootProject.file(".local/testmedia/assets")
if (seedTestMedia && !testMediaDir.isDirectory) {
    throw GradleException("seedTestMedia=true 但目录不存在：${testMediaDir.absolutePath}")
}

android {
    namespace = "app.sweepphoto"
    compileSdk = 35

    defaultConfig {
        // 华为 AGC 要求包名至少三段；namespace 保持 app.sweepphoto，Kotlin 包路径不变。
        applicationId = "app.sweepphoto.android"
        minSdk = 30
        targetSdk = 35
        versionCode = 21
        versionName = if (seedTestMedia) "0.4.2-cloudtest" else "0.4.2"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables { useSupportLibrary = true }
        ndk { abiFilters += "arm64-v8a" }
        buildConfigField("boolean", "SHOW_SIMILARITY_SWITCHER", "false")
        buildConfigField("boolean", "SEED_TEST_MEDIA", "$seedTestMedia")
        // Feedback recipient & optional rating endpoint: local-only config.
        // Empty values keep both features explicitly unconfigured for offline open-source builds.
        buildConfigField("String", "FEEDBACK_EMAIL", "\"" + localProp("feedbackEmail") + "\"")
        buildConfigField("String", "RATING_ENDPOINT", "\"" + localProp("ratingEndpoint") + "\"")
        buildConfigField("String", "EMAS_APP_KEY", "\"" + localProp("emasAppKey") + "\"")
        buildConfigField("String", "EMAS_APP_SECRET", "\"" + localProp("emasAppSecret") + "\"")
        buildConfigField("String", "EMAS_RSA_PUBLIC_KEY", "\"" + localProp("emasRsaPublicKey") + "\"")
    }

    signingConfigs {
        if (keystorePropertiesFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            buildConfigField("boolean", "PERSIST_ANALYSIS_CACHE", "false")
        }
        release {
            buildConfigField("boolean", "PERSIST_ANALYSIS_CACHE", "true")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (keystorePropertiesFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        jvmToolchain(17)
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        // Model/ICC assets are mapped from the APK at analysis time; keep them uncompressed.
        noCompress += setOf("tflite", "icc", "task")
    }

    if (seedTestMedia) {
        sourceSets.getByName("main").assets.srcDir(testMediaDir)
    }

    packaging {
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "META-INF/DEPENDENCIES"
        )
    }

    sourceSets {
        // Room schema JSON is exported by KSP; instrumented migration tests read it from assets.
        getByName("androidTest").assets.srcDir("$projectDir/schemas")
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.navigation.compose)

    implementation(libs.coil.compose)

    implementation(libs.androidx.exifinterface)
    implementation(libs.mediapipe.tasks.vision)
    implementation(libs.litert)
    implementation(libs.aliyun.emas.crash)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.room.testing)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
