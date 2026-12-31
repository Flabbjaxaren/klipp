import java.util.Properties
import javax.inject.Inject

/**
 * The release key lives outside the repository: ~/.klipp/keystore.properties (storeFile, storePassword, keyAlias,
 * keyPassword) – or another file named by the KLIPP_KEYSTORE environment variable. Without it (CI, other machines) the
 * release build is signed with the debug key; -Pklipp.debugSigned=true forces that (to update an install that still
 * has the old debug signature).
 */
val releaseKey: Properties? = run {
    val f = System.getenv("KLIPP_KEYSTORE")?.let { file(it) } ?: file("${System.getProperty("user.home")}/.klipp/keystore.properties")
    if (!f.isFile || project.findProperty("klipp.debugSigned") == "true") null
    else Properties().apply { f.inputStream().use { load(it) } }
}

/**
 * The commit this build is made from – shown in Settings → About with a link to that exact source
 * (GPL-3.0 §6). From git, or from SOURCE_COMMIT in a source package (no .git there). "-dirty" when the working tree has
 * changes the commit doesn't have (such a build's source is not exactly the linked one).
 */
// the instrumented audio tests against the test package (see testBuildType)
/** Klipp's MediaPipe build (tools/mediapipe/build.sh), relative to the repository root. */
val MEDIAPIPE_AAR = "third_party/mediapipe/out/mediapipe-tasks-klipp.aar"
val instrumentDesignTest = providers.gradleProperty("klipp.instrument").orNull == "designTest"
val gitCommit: String = run {
    fun git(vararg a: String) = runCatching {
        val p = ProcessBuilder("git", *a).directory(rootDir).redirectErrorStream(true).start()
        p.inputStream.bufferedReader().readText().trim().takeIf { p.waitFor() == 0 }
    }.getOrNull()
    val head = git("rev-parse", "HEAD")
    when {
        head != null -> head + if (git("status", "--porcelain", "--untracked-files=no").isNullOrEmpty()) "" else "-dirty"
        rootDir.resolve("SOURCE_COMMIT").isFile -> rootDir.resolve("SOURCE_COMMIT").readText().trim()
        else -> "unknown"
    }
}

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("io.github.takahirom.roborazzi")
    id("org.jetbrains.kotlinx.kover")
}

kover {
    currentProject {
        // Measured only when a Kover task is asked for by name: ordinary test runs stay uninstrumented.
        instrumentation { disabledForAll.set(gradle.startParameter.taskNames.none { it.contains("kover", ignoreCase = true) }) }
    }
    reports {
        filters {
            excludes {
                androidGeneratedClasses()
                classes("*.ComposableSingletons*")
            }
        }
    }
}

android {
    namespace = "se.gendut.klipp"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "se.gendut.klipp"
        minSdk = 29
        targetSdk = 36
        versionCode = 193
        versionName = "0.23.0-alpha.17"
        ndk { abiFilters += "arm64-v8a" }
        // speech recognition is always built optimized (the debug build's -O0 would be tens of times slower)
        externalNativeBuild { cmake { arguments += listOf("-DCMAKE_BUILD_TYPE=Release", "-DANDROID_STL=c++_shared") } }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        manifestPlaceholders["appLabel"] = "Klipp"
        // the export's test points: off everywhere but the designTest build
        buildConfigField("boolean", "TEST_HOOKS", "false")
        buildConfigField("String", "GIT_COMMIT", "\"$gitCommit\"")
    }
    // the GPU tests on a phone (src/androidTest): their own app id beside the installed Klipp, so running them never
    // replaces it or touches its projects (`./gradlew connectedGpuTestAndroidTest`).
    // The audio tests (F68, engine/mix) run against the test package instead – release-signed, its own projects kept:
    // `./gradlew -Pklipp.instrument=designTest assembleDesignTest assembleDesignTestAndroidTest`, then `adb install -r`
    // both and `am instrument` – never connected*AndroidTest, which uninstalls the app (and its projects) afterwards.
    testBuildType = if (instrumentDesignTest) "designTest" else "gpuTest"
    ndkVersion = "29.0.14206865"
    // per-app language in the system settings (Android 13+): English (default) and Swedish
    androidResources { generateLocaleConfig = true }
    lint {
        // Klipp deliberately builds on Media3's unstable APIs (and vendors media3-effect), see third_party/media3-effect
        disable += "UnsafeOptInUsageError"
    }
    // whisper.cpp (automatic captions), see src/main/cpp
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    signingConfigs {
        if (releaseKey != null) create("release") {
            storeFile = file(releaseKey.getProperty("storeFile"))
            storePassword = releaseKey.getProperty("storePassword")
            keyAlias = releaseKey.getProperty("keyAlias")
            keyPassword = releaseKey.getProperty("keyPassword")
        }
    }

    buildTypes {
        // Release: R8 (shrinks and optimizes the code), ahead-of-time compilation and the baseline profiles from Compose and
        // Media3 – several times faster startup and smoother UI than the debug build. Signed with the release key
        // (see releaseKey above); an app signed with another key can't be updated by it – Android requires the same key.
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
        create("gpuTest") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".gputest"
            matchingFallbacks += "debug"
        }
        // a trial of the new menu design: the release build under its own id and name, installed beside Klipp
        // (`./gradlew assembleDesignTest`)
        create("designTest") {
            initWith(getByName("release"))
            applicationIdSuffix = ".designtest"
            versionNameSuffix = "-designtest.534"
            // the export's test points (the copy's latch, a refused foreground start, the time limit): this build only
            buildConfigField("boolean", "TEST_HOOKS", "true")
            manifestPlaceholders["appLabel"] = "Klipp test"
            matchingFallbacks += "release"
            // (instrumented: the tests reach classes nothing in the app uses yet – not shrunk away)
            if (instrumentDesignTest) {
                isMinifyEnabled = false
                isShrinkResources = false
                versionNameSuffix = "-designtest.534-instrumented"
            }
        }
    }
    packaging {
        // cargo ndk also copies DeepFilterNet's own cdylib (libdf-<hash>.so) into jniLibs; its code is linked into
        // libklipp_bridge.so already and nothing loads it
        jniLibs.excludes += "**/libdf-*.so"
        // the native libraries go into the APK compressed (~104 → ~46 MB): the download is about 55 MB smaller, and
        // Android unpacks them once at install instead of running them straight from the APK
        jniLibs.useLegacyPackaging = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
            it.maxHeapSize = "3g"
            // Long Robolectric runs can pause the entire test JVM for seconds during GC.
            // Recycle the worker between groups of classes, keeping real-time checks intact.
            it.forkEvery = 180L
            // The generated ProRes test media (tools/ffmpeg/make_test_media.sh; the names in tools/ffmpeg/test-media.txt):
            // the folder's files and whether they are required are inputs of the test task, so a run without them is never
            // taken for a run with them. Required (KLIPP_REQUIRE_TEST_MEDIA=1: CI, tools/release/verify.sh), a missing
            // folder or file stops the task before a test runs – the tests themselves fail too (TestMedia).
            val media = providers.environmentVariable("KLIPP_PRORES_MEDIA").orNull
            val required = providers.environmentVariable("KLIPP_REQUIRE_TEST_MEDIA").orNull == "1"
            it.inputs.property("klippTestMediaRequired", required)
            if (media != null && file(media).isDirectory) {
                it.inputs.dir(media).withPropertyName("klippProResMedia").withPathSensitivity(PathSensitivity.RELATIVE)
            } else {
                it.inputs.property("klippProResMedia", "none")
            }
            if (required) {
                val names = rootProject.file("tools/ffmpeg/test-media.txt").readLines().map { l -> l.trim() }
                    .filter { l -> l.isNotEmpty() && !l.startsWith("#") }
                val missing = if (media == null) names else names.filter { n -> !File(media, n).let { f -> f.isFile && f.length() > 0 } }
                it.doFirst {
                    if (missing.isNotEmpty()) throw GradleException(
                        "KLIPP_REQUIRE_TEST_MEDIA=1 but test media missing (KLIPP_PRORES_MEDIA=$media): ${missing.joinToString()}" +
                            " – tools/ffmpeg/build.sh --host, then tools/ffmpeg/make_test_media.sh")
                }
            }
        }
    }
}

dependencies {
    val bom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(bom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-ktx:1.17.0")
    val media3 = "1.11.1"
    // Media3 ExoPlayer as source code with Klipp's changes (third_party/media3-exoplayer); replaces the Maven module everywhere
    implementation(project(":media3-exoplayer"))
    // Media3 transformer as source code with Klipp's changes (third_party/media3-transformer); replaces the Maven module everywhere
    implementation(project(":media3-transformer"))
    // Media3 effect as source code with Klipp's changes (third_party/media3-effect); replaces the Maven module everywhere
    implementation(project(":media3-effect"))
    implementation("androidx.media3:media3-common:$media3")
    implementation("androidx.media3:media3-ui-compose:$media3")
    // MediaExtractorCompat: the tracker reads the file with the same extractors (and timestamps) as playback
    implementation("androidx.media3:media3-inspector:$media3")
    // on-device models (exact word edges): ONNX Runtime, MIT
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
    // face following and follow person: MediaPipe Tasks (Face Landmarker, Object Detector; Apache-2.0), built by Klipp
    // from MediaPipe's public source (tools/mediapipe/build.sh → third_party/mediapipe/out/, not in the repository): its
    // classes and its JNI library, CPU inference, without MediaPipe's usage logging (the public build's default). Its
    // Java dependencies at the versions MediaPipe's build uses; protobuf's runtime matches the protoc its messages were
    // generated with (protobuf 31.1 → protobuf-javalite 4.31.1)
    implementation(files(rootProject.file(MEDIAPIPE_AAR)))
    implementation("com.google.flogger:flogger:0.6")
    implementation("com.google.flogger:flogger-system-backend:0.6")
    implementation("com.google.guava:guava:27.0.1-android")
    implementation("androidx.annotation:annotation:1.1.0")
    implementation("com.google.protobuf:protobuf-javalite:4.31.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    testImplementation(bom)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.76.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.76.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-junit-rule:1.76.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}

// Transformer, ExoPlayer etc. depend on media3-effect: all of them get the local module
configurations.all {
    resolutionStrategy.dependencySubstitution {
        substitute(module("androidx.media3:media3-effect")).using(project(":media3-effect"))
        substitute(module("androidx.media3:media3-transformer")).using(project(":media3-transformer"))
        substitute(module("androidx.media3:media3-exoplayer")).using(project(":media3-exoplayer"))
    }
}

// LICENSES/ (license texts, notices, inventory.json – see docs/licensing.md) goes into the APK as assets/licenses/, so
// the license screen works offline and every copy carries the notices.
abstract class LicenseAssets : DefaultTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val licenses: DirectoryProperty
    @get:OutputDirectory abstract val output: DirectoryProperty
    @get:Inject abstract val fs: FileSystemOperations
    @TaskAction fun copy() {
        fs.sync { from(licenses); into(output.dir("licenses")) }
    }
}
val licenseAssets = tasks.register<LicenseAssets>("licenseAssets") { licenses.set(rootProject.layout.projectDirectory.dir("LICENSES")) }

/**
 * The native libraries built outside Gradle (app/src/main/jniLibs is not in the repository): the engine bridge (cargo
 * ndk in rust/) and the ProRes import (tools/ffmpeg/build.sh). A release without one of them still builds, installs and
 * runs, and fails only when the feature is used – 0.22.1 and 0.23.0-alpha.4/alpha.5 went out without the ProRes import.
 * So a release build stops here instead.
 *
 * A library that is there says nothing of what it was built from: Gradle never runs cargo or the script, so after a
 * change in rust/ or tools/ffmpeg the release would go out with the Kotlin side of the change and the old native half.
 * The build stops for a library older than any of its sources too (a checkout or an edit gives a source a new date; a
 * build after it gives the library a newer one).
 */
abstract class CheckNativeLibs : DefaultTask() {
    @get:Input abstract val names: ListProperty<String>
    @get:Internal abstract val dir: DirectoryProperty
    /** Per library (the same order as [names]): what it is built from. */
    @get:Internal abstract val bridgeSources: ConfigurableFileCollection
    @get:Internal abstract val proresSources: ConfigurableFileCollection
    @TaskAction fun check() {
        val missing = names.get().filter { !dir.file(it).get().asFile.isFile }
        if (missing.isNotEmpty()) throw GradleException(
            "Missing from app/src/main/jniLibs/arm64-v8a: ${missing.joinToString()} – build them first " +
                "(libklipp_bridge.so: cargo ndk in rust/, see README; libklipp_prores.so: tools/ffmpeg/build.sh)")
        val old = listOf("libklipp_bridge.so" to bridgeSources, "libklipp_prores.so" to proresSources).mapNotNull { (name, sources) ->
            val lib = dir.file(name).get().asFile
            val newer = sources.asFileTree.files.filter { it.isFile && it.lastModified() > lib.lastModified() }.sortedByDescending { it.lastModified() }
            if (newer.isEmpty()) null else "$name is older than ${newer.first().name}" + (if (newer.size > 1) " and ${newer.size - 1} more of its sources" else "")
        }
        if (old.isNotEmpty()) throw GradleException(
            "Built from older sources: ${old.joinToString("; ")} – build again before a release " +
                "(libklipp_bridge.so: cargo ndk in rust/, see README; libklipp_prores.so: tools/ffmpeg/build.sh)")
    }
}
val checkNativeLibs = tasks.register<CheckNativeLibs>("checkNativeLibs") {
    names.set(listOf("libklipp_bridge.so", "libklipp_prores.so"))
    dir.set(layout.projectDirectory.dir("src/main/jniLibs/arm64-v8a"))
    val root = rootProject.layout.projectDirectory
    bridgeSources.from(root.dir("rust/src"), root.dir("rust/models"), root.file("rust/Cargo.toml"), root.file("rust/Cargo.lock"),
        root.dir("third_party/filmcraft/project/src"), root.dir("third_party/filmcraft/edit/src"),
        root.dir("third_party/filmcraft/engine/src"))
    proresSources.from(listOf("klipp_prores.c", "prores_core.h", "ac3_core.h", "exports.map", "build.sh").map { root.file("tools/ffmpeg/$it") })
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(checkNativeLibs) }

/**
 * MediaPipe, built by Klipp from public source (tools/mediapipe/build.sh): every variant compiles against it, so every
 * build stops here when it is missing, and a release when it is older than the script, its patches or Klipp's targets.
 */
abstract class CheckMediaPipe : DefaultTask() {
    @get:Internal abstract val aar: RegularFileProperty
    @get:Internal abstract val sources: ConfigurableFileCollection
    @get:Input abstract val release: Property<Boolean>
    @TaskAction fun check() {
        val f = aar.get().asFile
        if (!f.isFile) throw GradleException("Missing ${f.name} – build it first: tools/mediapipe/build.sh (see tools/mediapipe/README.md)")
        if (release.get()) {
            val newer = sources.asFileTree.files.filter { it.isFile && it.lastModified() > f.lastModified() }
            if (newer.isNotEmpty()) throw GradleException("${f.name} is older than ${newer.first().name} – run tools/mediapipe/build.sh again before a release")
        }
    }
}
for (release in listOf(false, true)) {
    val check = tasks.register<CheckMediaPipe>(if (release) "checkMediaPipeRelease" else "checkMediaPipe") {
        aar.set(rootProject.layout.projectDirectory.file(MEDIAPIPE_AAR))
        // what the build is made from (the script, its patches, the module lock, the packager) – not its README
        sources.from(rootProject.layout.projectDirectory.dir("tools/mediapipe").asFileTree.matching { exclude("**/*.md") })
        this.release.set(release)
    }
    tasks.matching { it.name == (if (release) "preReleaseBuild" else "preBuild") }.configureEach { dependsOn(check) }
}

/**
 * Type checks against Android classes newer than the app's minimum, in code Klipp's own functions run
 * (tools/api-casts/scan.py): Android 10 looks the class up before the value, and a value of an Android 13 class held as
 * null crashed the app (test 436). Run on R8's output of every minified variant before it is packaged – a finding
 * stops the APK and the bundle alike. (Not for an unshrunk build: no mapping, no R8 helpers.)
 */
fun apiCastScan(variant: String) = tasks.register<Exec>("apiCastScan$variant") {
    group = "verification"
    description = "Type checks against classes newer than API 29 reached from Klipp's code ($variant)"
    dependsOn("minify${variant}WithR8")
    val v = variant.replaceFirstChar { it.lowercase() }
    // R8's own output of this run: the dex and the mapping it wrote with it. (Not build/outputs/mapping/: that copy is made
    // after packaging – during a build it is the previous build's, and in a clean build it isn't there; the scan read
    // it, reported two callers that weren't, and was skipped where it was missing. The scan now also stops when the
    // mapping's map id isn't the dex's.)
    val dex = layout.buildDirectory.dir("intermediates/dex/$v/minify${variant}WithR8").get().asFile
    val map = layout.buildDirectory.file("intermediates/mapping/$v/minify${variant}WithR8/mapping.txt").get().asFile
    val scan = rootProject.layout.projectDirectory.file("tools/api-casts/scan.py").asFile
    inputs.dir(dex); inputs.file(map); inputs.file(scan)
    inputs.file(rootProject.layout.projectDirectory.file("tools/api-casts/reviewed.txt"))
    commandLine("python3", scan.path, dex.path, map.path, "--min", "29")
}
for (variant in listOf("DesignTest", "Release")) {
    val scan = apiCastScan(variant)
    tasks.matching { it.name == "package$variant" || it.name == "package${variant}Bundle" }.configureEach { dependsOn(scan) }
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(licenseAssets, LicenseAssets::output)
    }
}
