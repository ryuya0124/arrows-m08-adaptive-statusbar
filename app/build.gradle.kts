import java.util.Properties

plugins {
    id("com.android.application")
}

// 署名設定ファイルの読み込み（環境変数またはユーザーホーム配下から取得）
val customSigningProps = System.getenv("ARROWS_BAR_SIGNING_PROPS")?.takeIf { it.isNotBlank() }
val defaultSigningProps = "${System.getProperty("user.home")}/.android/keystores/arrows-m08-adaptive-statusbar-signing.properties"
val signingPropsFile = rootProject.file(customSigningProps ?: defaultSigningProps)
val releaseSigningProps =
    Properties().apply {
        if (signingPropsFile.isFile) {
            signingPropsFile.inputStream().use { load(it) }
        }
    }

android {
    namespace = "net.ryuya_dev.arrowsbar"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "net.ryuya_dev.arrowsbar"
        minSdk = 35
        targetSdk = 36
        versionCode = 9
        versionName = "1.0.5"

        ndk {
            // M08 (MT6897) は 64bit arm64-v8a 専用のため不要 ABI を除外して APK を軽量化
            abiFilters += "arm64-v8a"
        }
    }

    buildFeatures {
        buildConfig = true
    }

    androidResources {
        localeFilters += listOf("ja", "en")
    }

    signingConfigs {
        if (signingPropsFile.isFile) {
            create("release") {
                enableV2Signing = true
                enableV3Signing = true
                storeFile = file(releaseSigningProps.getProperty("storeFile"))
                storePassword = releaseSigningProps.getProperty("storePassword")
                keyAlias = releaseSigningProps.getProperty("keyAlias")
                keyPassword = releaseSigningProps.getProperty("keyPassword", storePassword)
            }
        }
    }

    buildTypes {
        release {
            isDebuggable = false
            vcsInfo { include = false }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (signingPropsFile.isFile) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        jniLibs {
            // APK 内非圧縮 STORED 配置によりホストプロセスから 3 段ロード可能にする
            useLegacyPackaging = false
        }
        resources {
            // libxposed メタデータ (META-INF/xposed/**) 以外の不要なリソース・メタファイルを徹底除外
            excludes +=
                listOf(
                    "DebugProbesKt.bin",
                    "kotlin/**",
                    "META-INF/*.version",
                    "META-INF/androidx/**",
                    "META-INF/services/kotlinx.*",
                    "META-INF/LICENSE*",
                    "META-INF/NOTICE*",
                    "META-INF/*.kotlin_module",
                )
        }
    }
}

dependencies {
    testImplementation("org.json:json:20250517")
    testImplementation("junit:junit:4.13.2")
    testImplementation("io.github.libxposed:api:102.0.0")
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("io.github.libxposed:service:102.0.0")
    implementation("org.luckypray:dexkit:2.3.1")
    implementation("dev.ryuya.xposedkit:xposed-runtime-kit:0.2.2")
}
