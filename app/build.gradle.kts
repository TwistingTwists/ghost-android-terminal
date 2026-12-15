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
tasks.named("preBuild") { dependsOn(ghostAndroid) }

android {
    namespace = "dev.local.ghostterm"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "dev.local.ghostterm"
        minSdk = 26
        targetSdk = 36
        versionCode = 60
        versionName = "0.23.26"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild.cmake {
            arguments += "-DGHOSTTY_HOME=${rootProject.file("native-deps/ghostty")}"
            arguments += "-DPHONON25_HOME=${rootProject.file("native-deps/phonon25")}"
            arguments += "-DCACTUS_HOME=${rootProject.file("native-deps/cactus")}"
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
    // Opt-in, separately installed experiment. The release and debug APKs never see its JNI library.
    if (providers.gradleProperty("ghostLinkProbe").isPresent) {
        val probe = rootProject.file("ghost-link/experiments/iroh-smoke/android")
        buildTypes.create("probe") {
            initWith(buildTypes.getByName("release"))
            applicationIdSuffix = ".probe"
            matchingFallbacks += "release"
            proguardFiles(probe.resolve("probe.pro"))
            testProguardFile(probe.resolve("test.pro"))
        }
        sourceSets["probe"].java.srcDir(probe.resolve("kotlin"))
        sourceSets["probe"].jniLibs.srcDir(rootProject.file("ghost-link/target/probe-libs"))
        testBuildType = "probe"
        sourceSets["androidTest"].java.setSrcDirs(listOf(probe.resolve("test")))
    }
    externalNativeBuild.cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" }
    sourceSets["main"].jniLibs.srcDir(rootProject.file("native-deps/jniLibs"))
    sourceSets["main"].jniLibs.srcDir(rootProject.file("ghost-link/target/android-libs"))
    sourceSets["main"].assets.srcDir(rootProject.file("native-deps/distro-assets"))
    packaging.jniLibs {
        useLegacyPackaging = true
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
}
