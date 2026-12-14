import org.gradle.internal.os.OperatingSystem

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.jetbrains.kotlin.android)
    alias(libs.plugins.jetbrains.kotlin.plugin.compose)
    alias(libs.plugins.meta.spatial.plugin)
}

val rustWorkspaceDir = rootProject.file("rust")
val rustManifest = rustWorkspaceDir.resolve("Cargo.toml")
val rustTargetDir = System.getenv("CARGO_TARGET_DIR")?.takeIf { it.isNotBlank() }?.let(::file)
    ?: rustWorkspaceDir.resolve("target")
val rustHostLibDir = layout.buildDirectory.dir("generated/rust-host")
val rustAndroidJniLibsDir = layout.buildDirectory.dir("generated/rust-jniLibs")
val cargoHomeBin = File(System.getProperty("user.home"), ".cargo/bin")

fun resolveCargoExecutable(): String {
    System.getenv("CARGO")?.takeIf { it.isNotBlank() }?.let { return it }
    val name = if (OperatingSystem.current().isWindows) "cargo.exe" else "cargo"
    val candidate = File(cargoHomeBin, name)
    return if (candidate.isFile) candidate.absolutePath else name
}

fun cargoPathEnv(): String {
    val existing = System.getenv("PATH").orEmpty()
    return if (cargoHomeBin.isDirectory) {
        "${cargoHomeBin.absolutePath}${File.pathSeparator}$existing"
    } else {
        existing
    }
}

fun hostLibraryFileName(): String = when {
    OperatingSystem.current().isMacOsX -> "libtheatre_core.dylib"
    OperatingSystem.current().isWindows -> "theatre_core.dll"
    else -> "libtheatre_core.so"
}

val buildRustCoreHost by tasks.registering(Exec::class) {
    group = "build"
    description = "Builds the host libtheatre_core shared library for JVM unit tests."
    workingDir(rustWorkspaceDir)
    inputs.files(
        fileTree(rustWorkspaceDir) {
            include("Cargo.toml", "Cargo.lock", "**/Cargo.toml", "**/src/**/*.rs")
        },
    )
    outputs.file(rustHostLibDir.map { it.file(hostLibraryFileName()) })
    environment("PATH", cargoPathEnv())
    commandLine(
        resolveCargoExecutable(),
        "build",
        "--manifest-path",
        rustManifest.absolutePath,
        "-p",
        "theatre-core-jni",
    )
    doLast {
        val built = rustTargetDir.resolve("debug").resolve(hostLibraryFileName())
        check(built.isFile) { "Expected host Rust library at ${built.absolutePath}" }
        val outDir = rustHostLibDir.get().asFile
        outDir.mkdirs()
        built.copyTo(outDir.resolve(hostLibraryFileName()), overwrite = true)
    }
}

android {
    namespace = "casa.archer.metatheatre"
    compileSdk = 34
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "casa.archer.metatheatre"
        minSdk = 34
        targetSdk = 34
        versionCode = 2
        versionName = "1.0"
        ndk { abiFilters += "arm64-v8a" }
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDir(rustAndroidJniLibsDir)
        }
    }

    externalNativeBuild { ndkBuild { path = file("src/main/cpp/Android.mk") } }

    packaging {
        resources.excludes.add("META-INF/LICENSE")
        resources.excludes.add("META-INF/LICENSE.md")
        resources.excludes.add("META-INF/LICENSE.txt")
        resources.excludes.add("META-INF/NOTICE")
        resources.excludes.add("META-INF/NOTICE.md")
        resources.excludes.add("META-INF/DEPENDENCIES")
    }

    lint {
        // Findings that predate the CI gate are grandfathered in the baseline; anything new fails
        // lintDebug. Regenerate with `./gradlew updateLintBaseline` only to drop fixed entries.
        abortOnError = true
        baseline = file("lint-baseline.xml")
        checkReleaseBuilds = false
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions { jvmTarget = "17" }
}

// Robolectric's Android runtimes: SDK 34 runs the tests (@Config(sdk = [34]) and targetSdk), and
// Robolectric 4.14.1 also loads its newest runtime (SDK 35) to parse the app package.
// Gradle resolves and caches them so the tests never download them themselves; Robolectric's own
// fetcher has no retry, and Maven Central rate-limits shared CI addresses (HTTP 429).
// The versions are the ones Robolectric 4.14.1 maps to those SDKs; update them together with
// `robolectric` in gradle/libs.versions.toml.
// One detached configuration per jar: in a shared one Gradle would keep only the newest version.
val robolectricAndroidAll = listOf("14-robolectric-10818077-i7", "15-robolectric-12650502-i7").map { version ->
    configurations.detachedConfiguration(
        dependencies.create("org.robolectric:android-all-instrumented:$version"),
    ).apply { isTransitive = false }
}
val robolectricAndroidAllDir = layout.buildDirectory.dir("robolectric-android-all")
val syncRobolectricAndroidAll by tasks.registering(Sync::class) {
    description = "Copies the Robolectric Android runtime jars where the offline resolver looks for them."
    from(robolectricAndroidAll)
    into(robolectricAndroidAllDir)
}

dependencies {
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.mockito.core)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.test.manifest)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.material3)

    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.datasource)
    implementation(libs.media3.ui)

    implementation(libs.meta.spatial.sdk)
    implementation(libs.meta.spatial.sdk.compose)
    implementation(libs.meta.spatial.sdk.toolkit)
    implementation(libs.meta.spatial.sdk.vr)
    implementation(libs.meta.spatial.sdk.isdk)
}

spatial { shaders { sources.add(project.layout.projectDirectory.dir("src/shaders")) } }

val buildRustCoreAndroid by tasks.registering(Exec::class) {
    group = "build"
    description = "Cross-compiles libtheatre_core.so for arm64-v8a using cargo-ndk."
    workingDir(rustWorkspaceDir)
    inputs.files(
        fileTree(rustWorkspaceDir) {
            include("Cargo.toml", "Cargo.lock", "**/Cargo.toml", "**/src/**/*.rs")
        },
    )
    outputs.file(rustAndroidJniLibsDir.map { it.file("arm64-v8a/libtheatre_core.so") })
    environment("PATH", cargoPathEnv())
    environment("ANDROID_NDK_HOME", android.ndkDirectory.absolutePath)
    commandLine(
        resolveCargoExecutable(),
        "ndk",
        "--target",
        "arm64-v8a",
        "--platform",
        "34",
        "--output-dir",
        rustAndroidJniLibsDir.get().asFile.absolutePath,
        "--",
        "build",
        "--package",
        "theatre-core-jni",
        "--release",
    )
}

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }.configureEach {
    dependsOn(buildRustCoreAndroid)
}

tasks.withType<Test>().configureEach {
    dependsOn(buildRustCoreHost, syncRobolectricAndroidAll)
    systemProperty("robolectric.offline", "true")
    doFirst {
        systemProperty("robolectric.dependency.dir", robolectricAndroidAllDir.get().asFile.absolutePath)
        systemProperty(
            "meta.theatre.native.lib",
            rustHostLibDir.get().file(hostLibraryFileName()).asFile.absolutePath,
        )
    }
}
