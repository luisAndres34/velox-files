import org.gradle.api.tasks.Exec
import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
}

android {
    namespace = "com.velox.files"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.velox.files"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    val keystorePropsFile = rootProject.file("keystore.properties")
    val releaseKeystoreFile = rootProject.file("velox-release.jks")

    signingConfigs {
        if (keystorePropsFile.exists() && releaseKeystoreFile.exists()) {
            val props = Properties().apply {
                keystorePropsFile.inputStream().use { load(it) }
            }
            create("release") {
                storeFile = rootProject.file(props.getProperty("storeFile", "velox-release.jks"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            buildConfigField("boolean", "RUST_RELEASE", "false")
        }
        release {
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            buildConfigField("boolean", "RUST_RELEASE", "true")
        }
        create("benchmark") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            isDebuggable = false
            buildConfigField("boolean", "RUST_RELEASE", "true")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Mandatory for Android 15+ 16 KB ELF page size alignment
    packaging {
        jniLibs {
            useLegacyPackaging = false
            excludes += setOf(
                "**/libredb-*.so",
                "**/libdocx_layout*.so",
                "**/libdocx_parse-*.so",
                "**/libooxml_opc-*.so",
                "**/libsevenz_rust2-*.so"
            )
        }
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1"
            )
        }
    }
}

val rustWorkspaceDir = rootProject.file("rust")
val jniLibsDir = file("src/main/jniLibs")

fun detectNdkPath(): String? {
    System.getenv("ANDROID_NDK_HOME")?.takeIf { it.isNotBlank() }?.let { return it }
    val localProps = rootProject.file("local.properties")
    val sdkPath = if (localProps.exists()) {
        Properties().apply { localProps.inputStream().use { load(it) } }.getProperty("sdk.dir")
    } else {
        System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
    }
    val ndkRoot = sdkPath?.let { File(it, "ndk") } ?: return null
    return ndkRoot.listFiles()
        ?.filter { it.isDirectory }
        ?.maxByOrNull { it.name }
        ?.absolutePath
}

val buildRustDebug = tasks.register<Exec>("buildRustDebug") {
    group = "rust"
    description = "Compile velox-core Rust workspace for arm64-v8a (debug) with 16 KB page alignment"
    workingDir = rustWorkspaceDir
    detectNdkPath()?.let { environment("ANDROID_NDK_HOME", it) }
    val isWindows = System.getProperty("os.name").lowercase().contains("win")
    val cargoExe = if (isWindows) "cargo.exe" else "cargo"
    commandLine(
        cargoExe, "ndk",
        "-t", "arm64-v8a",
        "-P", "26",
        "-o", jniLibsDir.absolutePath,
        "build", "-p", "velox-core"
    )
    inputs.dir(rustWorkspaceDir.resolve("velox-core/src"))
    inputs.dir(rustWorkspaceDir.resolve("velox-sheet/src"))
    inputs.dir(rustWorkspaceDir.resolve("velox-doclayout/src"))
    inputs.file(rustWorkspaceDir.resolve("Cargo.toml"))
    inputs.file(rustWorkspaceDir.resolve("velox-core/Cargo.toml"))
    inputs.file(rustWorkspaceDir.resolve("velox-core/build.rs"))
    inputs.file(rustWorkspaceDir.resolve("velox-sheet/Cargo.toml"))
    inputs.file(rustWorkspaceDir.resolve("velox-doclayout/Cargo.toml"))
    inputs.file(rustWorkspaceDir.resolve(".cargo/config.toml"))
    outputs.file(jniLibsDir.resolve("arm64-v8a/libvelox_core.so"))
}

val buildRustRelease = tasks.register<Exec>("buildRustRelease") {
    group = "rust"
    description = "Compile velox-core Rust workspace for arm64-v8a (release fat LTO) with 16 KB page alignment"
    workingDir = rustWorkspaceDir
    detectNdkPath()?.let { environment("ANDROID_NDK_HOME", it) }
    val isWindows = System.getProperty("os.name").lowercase().contains("win")
    val cargoExe = if (isWindows) "cargo.exe" else "cargo"
    commandLine(
        cargoExe, "ndk",
        "-t", "arm64-v8a",
        "-P", "26",
        "-o", jniLibsDir.absolutePath,
        "build", "-p", "velox-core", "--release"
    )
    inputs.dir(rustWorkspaceDir.resolve("velox-core/src"))
    inputs.dir(rustWorkspaceDir.resolve("velox-sheet/src"))
    inputs.dir(rustWorkspaceDir.resolve("velox-doclayout/src"))
    inputs.file(rustWorkspaceDir.resolve("Cargo.toml"))
    inputs.file(rustWorkspaceDir.resolve("velox-core/Cargo.toml"))
    inputs.file(rustWorkspaceDir.resolve("velox-core/build.rs"))
    inputs.file(rustWorkspaceDir.resolve("velox-sheet/Cargo.toml"))
    inputs.file(rustWorkspaceDir.resolve("velox-doclayout/Cargo.toml"))
    inputs.file(rustWorkspaceDir.resolve(".cargo/config.toml"))
    outputs.file(jniLibsDir.resolve("arm64-v8a/libvelox_core.so"))
}

// Allow skipping Cargo rebuild when libvelox_core.so was prebuilt manually (-PskipRustBuild=true)
val skipRustBuild = project.findProperty("skipRustBuild")?.toString()?.toBoolean() == true

tasks.configureEach {
    if (!skipRustBuild) {
        if (name == "mergeDebugJniLibFolders") {
            dependsOn(buildRustDebug)
        } else if (name == "mergeReleaseJniLibFolders" || name == "mergeBenchmarkJniLibFolders") {
            dependsOn(buildRustRelease)
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    // Fase C: Pure-JVM SMB2/SMB3 (Windows/NAS) & modern SFTP/SSH clients
    implementation("com.hierynomus:smbj:0.15.0")
    implementation("com.github.mwiede:jsch:2.28.9")
    // Velox Vault biometric unlock
    implementation("androidx.biometric:biometric:1.1.0")
    // Shizuku Binder IPC for Android/data & Android/obb without Root
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // Periodic background Tantivy search auto-indexing
    implementation("androidx.work:work-runtime-ktx:2.11.2")
}
