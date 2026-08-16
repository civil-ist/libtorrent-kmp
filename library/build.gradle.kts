import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.vanniktech.mavenPublish)
}

group = "ac.cinema.libtorrent"
version = "0.1.0"

val currentOs = org.gradle.internal.os.OperatingSystem.current()
val nativeDir = rootProject.layout.projectDirectory.dir("native")

kotlin {
    // The binding is the library's surface; nothing should leak out untyped.
    explicitApi()

    compilerOptions {
        // `Native` is an expect/actual object, which is still flagged as Beta
        // even though it is the standard way to express a platform binding.
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    jvm {
        compilerOptions {
            jvmTarget = JvmTarget.JVM_11
        }
    }

    android {
        namespace = "ac.cinema.libtorrent"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()

        // No host unit tests: they run on the desktop JVM, which cannot load
        // an Android .so. Android is covered by instrumented tests instead --
        // `./gradlew :library:connectedAndroidTest` with a device attached.
        withDeviceTestBuilder {
            sourceSetTreeName = "test"
        }.configure {
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        }

        compilerOptions {
            jvmTarget = JvmTarget.JVM_11
        }
    }

    // ---- Kotlin/Native targets -------------------------------------------
    //
    // Each one links the merged static archive produced by native/build*.sh
    // through the cinterop definition in src/nativeInterop/cinterop.

    /**
     * @param buildTask the `:native` task that produces the static archive
     * @param libDir where that task leaves `libtorrent_kmp.a`, under `native/build`
     */
    fun KotlinNativeTarget.libtorrentCinterop(buildTask: String, libDir: String) {
        compilations.getByName("main").cinterops.create("libtorrent") {
            definitionFile.set(
                layout.projectDirectory.file("src/nativeInterop/cinterop/libtorrent.def")
            )
            includeDirs.headerFilterOnly(nativeDir.dir("c/include"))
            // cinterop resolves a relative libraryPath against its own working
            // directory, so hand it the absolute location instead.
            extraOpts("-libraryPath", nativeDir.dir("build/$libDir").asFile.absolutePath)

            val archive = nativeDir.file("build/$libDir/libtorrent_kmp.a")
            tasks.named(interopProcessingTaskName) {
                dependsOn(":native:$buildTask")
                // cinterop copies the static library into the .klib, so the
                // archive is a real input. Without this the task stays
                // up-to-date after a native rebuild and the klib silently keeps
                // the previous binary.
                inputs.file(archive)
                    .withPropertyName("libtorrentArchive")
                    .withPathSensitivity(PathSensitivity.NONE)
            }
        }
    }

    linuxX64 {
        libtorrentCinterop("buildLinuxKonan", "linuxKonan")
    }

    iosArm64 {
        libtorrentCinterop("buildIosIos", "ios")
    }

    iosSimulatorArm64 {
        libtorrentCinterop("buildIosIosSimulatorArm64", "iosSimulatorArm64")
    }

    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common {
            group("jvmShared") {
                withJvm()
                withAndroidTarget()
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            // No third-party dependencies: everything comes from the shim.
        }

        commonTest.dependencies {
            implementation(libs.kotlin.test)
        }

        getByName("androidDeviceTest").dependencies {
            implementation(libs.androidx.test.core)
            implementation(libs.androidx.test.runner)
        }
    }
}

// ---------------------------------------------------------------------------
// JVM packaging: the JNI library rides along inside the jar and is extracted at
// runtime by LibtorrentLoader.
// ---------------------------------------------------------------------------

/**
 * Maps a `native/build/<dir>` produced by the build scripts onto the resource
 * directory [LibtorrentLoader] looks in, keyed by `os[-arch]`.
 *
 * A release jar should carry every entry. A local build only produces the
 * host's, which is why missing ones warn rather than fail -- see the README on
 * building a full multi-platform release.
 */
val jvmNativeLayout: List<Triple<String, String, String>> = listOf(
    // native/build dir, library file name, resource directory
    Triple("linux", "libtorrent_kmp_jni.so", "linux-x86_64"),
    // A universal binary, so one directory serves both Mac architectures.
    Triple("darwin", "libtorrent_kmp_jni.dylib", "darwin"),
)

/**
 * Copies whichever JNI libraries are present into the jar's resource layout.
 *
 * A plain `Sync` would only cover the host's own library; on a release build the
 * other host's binaries have already been dropped into `native/build`, and they
 * have to be packaged too or the jar silently works on one OS only.
 */
@org.gradle.work.DisableCachingByDefault(because = "copies already-built binaries")
abstract class StageJvmNativeLibraries : DefaultTask() {

    @get:Internal
    abstract val nativeBuildDir: DirectoryProperty

    /** Flattened `dir|file|resourceDir` triples; a List<Triple> is not a Gradle input type. */
    @get:Input
    abstract val layout: ListProperty<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val libraries: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun stage() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()

        val found = mutableListOf<String>()
        val missing = mutableListOf<String>()
        layout.get().forEach { entry ->
            val (dir, file, resourceDir) = entry.split("|")
            val src = nativeBuildDir.get().asFile.resolve("$dir/$file")
            if (src.exists()) {
                val dest = out.resolve("ac/cinema/libtorrent/native/$resourceDir").apply { mkdirs() }
                src.copyTo(dest.resolve(file), overwrite = true)
                found += resourceDir
            } else {
                missing += resourceDir
            }
        }

        logger.lifecycle("libtorrent-kmp: JVM jar carries native libraries for ${found.joinToString(", ")}")
        if (missing.isNotEmpty()) {
            logger.warn(
                "libtorrent-kmp: no JVM native library for ${missing.joinToString(", ")}. " +
                    "The jar will only run on the platforms listed above. This is expected for a " +
                    "local build; a release builds on each host first (see README)."
            )
        }
    }
}

val stageJvmNativeLibraries = tasks.register<StageJvmNativeLibraries>("stageJvmNativeLibraries") {
    group = "build"
    description = "Copies the JNI libraries into the JVM jar's resource layout."

    dependsOn(":native:buildHost")
    nativeBuildDir.set(nativeDir.dir("build"))
    layout.set(jvmNativeLayout.map { (dir, file, res) -> "$dir|$file|$res" })
    libraries.from(jvmNativeLayout.map { (dir, file, _) -> nativeDir.file("build/$dir/$file") })
    outputDir.set(project.layout.buildDirectory.dir("jniResources"))
}

tasks.named<ProcessResources>("jvmProcessResources") {
    dependsOn(stageJvmNativeLibraries)
    from(project.layout.buildDirectory.dir("jniResources"))
}

// ---------------------------------------------------------------------------
// Android packaging: one .so per ABI, added to the AAR through the variant API.
// The AGP KMP plugin has no externalNativeBuild block, so the shell scripts do
// the building and Gradle only has to place the results.
// ---------------------------------------------------------------------------

val androidAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

/**
 * Collects the per-ABI outputs into the `<abi>/lib*.so` layout AGP expects.
 *
 * A custom type rather than `Sync` because the variant API wires generated
 * sources through a `DirectoryProperty`, which `Sync` does not expose.
 */
@org.gradle.work.DisableCachingByDefault(because = "copies already-built binaries")
abstract class StageAndroidJniLibs : DefaultTask() {

    /** `native/build`, holding one `android-<abi>` directory per ABI. */
    @get:Internal
    abstract val nativeBuildDir: DirectoryProperty

    @get:Input
    abstract val abis: ListProperty<String>

    /** Declared so Gradle re-runs this task when a library is rebuilt. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val libraries: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun stage() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()

        val missing = mutableListOf<String>()
        abis.get().forEach { abi ->
            val src = nativeBuildDir.get().asFile.resolve("android-$abi/libtorrent_kmp_jni.so")
            if (src.exists()) {
                val dest = out.resolve(abi).apply { mkdirs() }
                src.copyTo(dest.resolve(src.name), overwrite = true)
            } else {
                missing += abi
            }
        }
        if (missing.isNotEmpty()) {
            // Not fatal: a developer without an NDK should still get a usable
            // JVM build, but the AAR would silently lack those ABIs.
            logger.warn(
                "libtorrent-kmp: no Android JNI library for ${missing.joinToString(", ")}. " +
                    "The AAR will not support those ABIs. Run :native:buildAndroid with an NDK installed."
            )
        }
    }
}

val stageAndroidJniLibs = tasks.register<StageAndroidJniLibs>("stageAndroidJniLibs") {
    group = "build"
    description = "Collects the Android JNI libraries into a jniLibs directory."

    dependsOn(":native:buildAndroid")
    nativeBuildDir.set(nativeDir.dir("build"))
    abis.set(androidAbis)
    libraries.from(androidAbis.map { nativeDir.file("build/android-$it/libtorrent_kmp_jni.so") })
    outputDir.set(layout.buildDirectory.dir("androidJniLibs"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(
            stageAndroidJniLibs,
            StageAndroidJniLibs::outputDir,
        )
    }
}

// ---------------------------------------------------------------------------
// Publishing
// ---------------------------------------------------------------------------

mavenPublishing {
    publishToMavenCentral()
    signAllPublications()

    coordinates(group.toString(), "libtorrent-kmp", version.toString())

    pom {
        name = "libtorrent-kmp"
        description = "Kotlin Multiplatform bindings for libtorrent (JVM, Android, iOS, Linux)"
        inceptionYear = "2026"
        url = "https://github.com/absolute-cinema-ac/libtorrent-kmp"
        licenses {
            license {
                name = "The Apache License, Version 2.0"
                url = "https://www.apache.org/licenses/LICENSE-2.0.txt"
                distribution = "repo"
            }
        }
        developers {
            developer {
                id = "absolute-cinema-ac"
                name = "Kgothatso Ngako"
            }
        }
        scm {
            url = "https://github.com/absolute-cinema-ac/libtorrent-kmp"
            connection = "scm:git:git://github.com/absolute-cinema-ac/libtorrent-kmp.git"
            developerConnection = "scm:git:ssh://git@github.com/absolute-cinema-ac/libtorrent-kmp.git"
        }
    }
}
