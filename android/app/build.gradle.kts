import java.util.Properties

plugins {
    id("com.android.application")
}

// 仓库根目录（Cargo 工作区所在处）与要打包的 crate。
val workspace = rootDir.resolve("..")
val rustPackage = "winc-android"
val abis = providers.gradleProperty("winc.abis").get().split(',').map(String::trim)
val minimumSdk = 26
val rustLibraries = layout.buildDirectory.dir("rust").get().asFile
// CI 将 ANDROID_DEBUG_KEYSTORE_BASE64 解码到此处；存在时显式用于 debug 签名。
val debugKeystore = rootDir.resolve("debug.keystore")

// Release 签名从本目录的 keystore.properties 读取（存在时）；不要提交该文件。
val keystore = rootDir.resolve("keystore.properties").takeIf(File::exists)?.let { file ->
    Properties().apply { file.inputStream().use { load(it) } }
}

android {
    namespace = "com.dwcrea.winc"
    compileSdk = 37
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "com.dwcrea.winc"
        minSdk = minimumSdk
        targetSdk = 37
        versionCode = 4
        versionName = "0.3.1030-m4"
        ndk {
            abiFilters += abis
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDir(rustLibraries)
        }
    }

    signingConfigs {
        if (debugKeystore.exists()) {
            getByName("debug").apply {
                storeFile = debugKeystore
                storeType = "PKCS12"
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        keystore?.let { properties ->
            create("release") {
                storeFile = rootDir.resolve(properties.getProperty("storeFile"))
                storePassword = properties.getProperty("storePassword")
                keyAlias = properties.getProperty("keyAlias")
                keyPassword = properties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }
}

// 用 cargo-ndk 为每个 ABI 编译 Rust 共享库，输出到打包时读取的目录。
val cargoBuild = tasks.register<Exec>("cargoBuild") {
    workingDir = workspace
    environment("ANDROID_NDK_HOME", androidComponents.sdkComponents.ndkDirectory.get().asFile.path)
    commandLine(
        listOf("cargo", "ndk") +
            abis.flatMap { listOf("--target", it) } +
            listOf("--platform", minimumSdk.toString(), "--output-dir", rustLibraries.path) +
            listOf("build", "--release", "--package", rustPackage),
    )
    outputs.upToDateWhen { false }
}

tasks.named("preBuild") {
    dependsOn(cargoBuild)
}
