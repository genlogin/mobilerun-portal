import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.jetbrains.kotlin.android)
    id("com.chaquo.python")
}

android {
    namespace = "com.mobilerun.portal"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.genfarmer.llmagent"
        minSdk = 26
        targetSdk = 34
        versionCode = (project.findProperty("versionCode") as String).toInt()
        versionName = project.findProperty("versionName") as String

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += "arm64-v8a"
        }
        setProperty("archivesBaseName", "GenAgent-$versionName")

        val updateApi =
            (project.findProperty("updateApi") as String?)
                ?: "https://signal-api.genplay.io/apk/latest?package=$applicationId"
        buildConfigField("String", "UPDATE_API", "\"$updateApi\"")
        buildConfigField(
            "int",
            "UPDATE_INTERVAL_MINUTES",
            (project.findProperty("updateIntervalMinutes") as String?) ?: "60",
        )
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            val local = Properties().apply {
                rootProject.file("signing.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
            }
            fun signing(name: String, env: String): String? =
                local.getProperty(name) ?: (project.findProperty(name) as String?) ?: System.getenv(env)
            storeFile = signing("genagent.storeFile", "GENAGENT_STORE_FILE")?.let { rootProject.file(it) }
            storePassword = signing("genagent.storePassword", "GENAGENT_STORE_PASSWORD")
            keyAlias = signing("genagent.keyAlias", "GENAGENT_KEY_ALIAS")
            keyPassword = signing("genagent.keyPassword", "GENAGENT_KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions {
        jvmTarget = "1.8"
    }
}

// Bộ chạy kịch bản RunDroid: runtime (Python, tải từ server theo sha256) chạy ngay trên máy. Mã runtime KHÔNG đóng trong APK,
// chỉ có Python + thư viện nó cần lúc import (httpx). Bản Python phải trùng bản `python3` trên máy build (bytecode).
chaquopy {
    defaultConfig {
        version = (project.findProperty("chaquopyPython") as String?) ?: "3.13"
        pip {
            install("httpx==0.28.1")
        }
    }
}

dependencies {

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.swiperefreshlayout)
    implementation(libs.java.websocket)
    implementation(libs.webrtc)
    implementation(libs.okhttp)
    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.mockk)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}

tasks.register<Copy>("dist") {
    dependsOn("assembleRelease")
    from(layout.buildDirectory.dir("outputs/apk/release"))
    include("*.apk")
    into(rootProject.layout.projectDirectory.dir("dist"))
}
