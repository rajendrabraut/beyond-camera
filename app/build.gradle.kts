import java.util.Properties
import org.gradle.kotlin.dsl.support.serviceOf
import org.gradle.process.ExecOperations

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing: project-root keystore.properties wins, else ~/.android/beyond-camera-keystore.properties.
// Neither file is committed. Without one, release builds are signed with the debug key so they still install.
val releaseKeystoreProps: Properties? = listOf(
    rootProject.file("keystore.properties"),
    File(System.getProperty("user.home"), ".android/beyond-camera-keystore.properties")
).firstOrNull { it.isFile }?.let { file ->
    Properties().apply { file.inputStream().use { load(it) } }
}

val publishedDiagnosticsKeystore = providers.environmentVariable("BC_DIAGNOSTICS_KEYSTORE")

// The Rust image engine (../engine), built for each phone processor. Needs Rust with the Android targets and the NDK.
val engineTargets = mapOf(
    "arm64-v8a" to ("aarch64-linux-android" to "aarch64-linux-android26-clang"),
    "armeabi-v7a" to ("armv7-linux-androideabi" to "armv7a-linux-androideabi26-clang"),
    "x86" to ("i686-linux-android" to "i686-linux-android26-clang"),
    "x86_64" to ("x86_64-linux-android" to "x86_64-linux-android26-clang")
)
val engineLibraries = layout.buildDirectory.dir("engine")
val buildEngine by tasks.registering {
    val source = rootProject.layout.projectDirectory.dir("engine")
    inputs.files(source.dir("src"), source.file("Cargo.toml"), source.file("Cargo.lock"))
    outputs.dir(engineLibraries)
    val sdk = androidComponents.sdkComponents.sdkDirectory
    val run = serviceOf<ExecOperations>()
    doLast {
        val ndk = sdk.get().dir("ndk").asFile.listFiles()?.maxByOrNull { it.name.substringBefore('.').toIntOrNull() ?: 0 }
            ?: throw GradleException("The image engine needs the Android NDK. Install it with sdkmanager \"ndk;28.2.13676358\".")
        val windows = System.getProperty("os.name").startsWith("Windows")
        val bin = ndk.resolve("toolchains/llvm/prebuilt").listFiles()!!.first().resolve("bin")
        for ((abi, target) in engineTargets) {
            val (triple, clang) = target
            val key = "CARGO_TARGET_" + triple.uppercase().replace('-', '_')
            run.exec {
                workingDir = source.asFile
                environment("${key}_LINKER", bin.resolve(clang + if (windows) ".cmd" else "").path)
                // 16 KB pages: required by Google Play for Android 15 and newer.
                environment("${key}_RUSTFLAGS", "-C link-arg=-Wl,-z,max-page-size=16384" +
                    if (abi == "armeabi-v7a") " -C target-feature=+neon" else "")
                commandLine("cargo", "build", "--release", "--locked", "--lib", "--target", triple)
            }
            source.file("target/$triple/release/libbeyond_engine.so").asFile
                .copyTo(engineLibraries.get().file("$abi/libbeyond_engine.so").asFile, overwrite = true)
        }
    }
}
tasks.matching { it.name.matches(Regex("merge\\w+JniLibFolders")) }.configureEach { dependsOn(buildEngine) }

android {
    sourceSets["main"].jniLibs.srcDir(engineLibraries)
    namespace = "com.beyond.camera"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.beyond.camera"
        minSdk = 26
        targetSdk = 36
        // a.b.c.d -> a*10000000 + b*1000000 + c*1000 + d (always above the 1.0.0.2 build, code 1010001)
        versionCode = 13000000
        versionName = "1.3.0.0"
    }

    signingConfigs {
        publishedDiagnosticsKeystore.orNull?.let { path ->
            getByName("debug").apply {
                storeFile = file(path)
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        if (releaseKeystoreProps != null) {
            create("release") {
                storeFile = file(releaseKeystoreProps.getProperty("storeFile"))
                storePassword = releaseKeystoreProps.getProperty("storePassword")
                keyAlias = releaseKeystoreProps.getProperty("keyAlias")
                keyPassword = releaseKeystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".diagnostics"
            resValue("string", "app_name", "Beyond Camera Diagnostics")
            // Test build: also runs on x86 emulators.
            ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64") }
        }
        release {
            resValue("string", "app_name", "Beyond Camera")
            // Phones only: x86 copies of the native libraries would double the APK size.
            ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
        compose = true
        buildConfig = true
    }
}

dependencies {
    debugImplementation("androidx.work:work-runtime:2.10.1")
    testImplementation("junit:junit:4.13.2")
    val cameraxVersion = "1.6.2"

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")

    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-video:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")
    implementation("androidx.camera:camera-extensions:$cameraxVersion")

    implementation("androidx.exifinterface:exifinterface:1.3.7")

    // QR / barcode scanning and generation: pure Java, fully offline, no telemetry.
    implementation("com.google.zxing:core:3.5.3")
    // On-device person segmentation for Portrait (model bundled; network access is stripped in the manifest).
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")

    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("io.coil-kt:coil-video:2.7.0")
}
