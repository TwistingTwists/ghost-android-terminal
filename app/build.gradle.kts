plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val ghostAndroid by tasks.registering(Exec::class) {
    workingDir(rootProject.file("ghost-link"))
    commandLine("bash", "build-android.sh")
    inputs.files(fileTree(rootProject.file("ghost-link")) {
        include("Cargo.*", "build-android.sh", "bindings/**", "crates/**")
    })
    outputs.file(rootProject.file("ghost-link/target/android-libs/arm64-v8a/libghost_android.so"))
}
val phononDir = rootProject.file("vendor/phonon-zig")
val phononZig by tasks.registering(Exec::class) {
    workingDir(phononDir)
    commandLine("bash", "build.sh")
    inputs.files(fileTree(phononDir) {
        include("src/*.zig", "*.c", "*.comp", "build.sh")
    })
    outputs.file(phononDir.resolve("build/jniLibs/arm64-v8a/libphonon_zig.so"))
}
val miskalDir = rootProject.file("vendor/miskal")
val miskalAndroid by tasks.registering(Exec::class) {
    workingDir(miskalDir)
    commandLine("bash", "build-android.sh")
    inputs.files(fileTree(miskalDir) {
        include("Cargo.toml", "Cargo.lock", "build-android.sh", "src/**")
    })
    outputs.file(miskalDir.resolve("build/aarch64-linux-android/release/liblct_engine.a"))
}
val tinyAsrDir = rootProject.file("vendor/tinyasr")
val tinyAsrAndroid by tasks.registering(Exec::class) {
    workingDir(tinyAsrDir)
    commandLine(
        "cargo", "build", "--locked", "--release", "--lib", "--features", "c-api",
        "--target", "aarch64-linux-android", "--target-dir", "build",
    )
    inputs.files(fileTree(tinyAsrDir) { include("Cargo.toml", "Cargo.lock", "src/**") })
    outputs.file(tinyAsrDir.resolve("build/aarch64-linux-android/release/libtinyasr.a"))
}
tasks.named("preBuild") { dependsOn(ghostAndroid, phononZig, miskalAndroid, tinyAsrAndroid) }

android {
    namespace = "dev.local.ghostterm"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "dev.local.ghostterm"
        minSdk = 30
        targetSdk = 36
        versionCode = 115
        versionName = "0.30.6"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild.cmake {
            arguments += "-DMISKAL_HOME=$miskalDir"
            arguments += "-DTINYASR_HOME=$tinyAsrDir"
            arguments += "-DGHOSTTY_HOME=${rootProject.file("native-deps/ghostty")}"
            arguments += "-DPHONON25_HOME=${rootProject.file("native-deps/phonon25")}"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    buildTypes {
        release {
            // A debuggable artifact is not a release: no debug flag, and R8 shrinks and obfuscates.
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Signed with the local debug key so an already installed copy upgrades in place.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    externalNativeBuild.cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" }
    sourceSets["main"].jniLibs.srcDir(rootProject.file("native-deps/jniLibs"))
    sourceSets["main"].jniLibs.srcDir(rootProject.file("ghost-link/target/android-libs"))
    sourceSets["main"].jniLibs.srcDir(phononDir.resolve("build/jniLibs"))
    sourceSets["main"].assets.srcDir(rootProject.file("native-deps/distro-assets"))
    packaging.jniLibs {
        useLegacyPackaging = true
        keepDebugSymbols += "**/libphonon_zig.so" // Pre-stripped PIE, executed from nativeLibraryDir.
        keepDebugSymbols += setOf("**/libproot.so", "**/libproot-loader.so", "**/libtalloc.so", "**/libandroid-shmem.so")
    }
}

kotlin { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 } }

dependencies {
    implementation(project(":core"))
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation(platform("androidx.compose:compose-bom:2025.10.01"))
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.apache.commons:commons-compress:1.28.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.10.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
}
