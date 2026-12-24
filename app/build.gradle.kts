import java.util.Properties

fun gitCommitCount(): Int {
    return try {
        val proc = ProcessBuilder("git", "rev-list", "--count", "HEAD")
            .directory(rootProject.projectDir)
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText().trim()
        proc.waitFor()
        out.toIntOrNull()?.coerceAtLeast(1) ?: 1
    } catch (_: Exception) {
        1
    }
}

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.luorily.qqtabi"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.luorily.qqtabi"
        minSdk = 23
        targetSdk = 35
        versionCode = 10_000 + gitCommitCount()
        versionName = "0.1.0"
    }

    buildFeatures {
        buildConfig = true
    }

    // 两个 APK 共用 main。legacy 使用经典 Xposed API 82 入口，modern 使用 libxposed API 101 入口。
    flavorDimensions += "variant"
    productFlavors {
        create("legacy") {
            dimension = "variant"
        }
        create("modern") {
            dimension = "variant"
            minSdk = 26
        }
    }

    signingConfigs {
        val sp = rootProject.file("signing.properties")
        if (sp.exists()) {
            val props = Properties().apply {
                sp.inputStream().use { load(it) }
            }
            create("ci") {
                storeFile = file(props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            val sc = signingConfigs.findByName("ci")
            signingConfig = sc ?: signingConfigs.getByName("debug")
            lint { checkReleaseBuilds = false }
        }
        debug {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    packaging.resources.excludes += setOf("**/*.kotlin_builtins", "kotlin-tooling-metadata.json")

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlinOptions {
        jvmTarget = "11"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")

    add("legacyCompileOnly", "de.robv.android.xposed:api:82")
    add("modernCompileOnly", files("libs/libxposed-api-101.0.0.aar"))
}
