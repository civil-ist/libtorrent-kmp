import org.gradle.internal.os.OperatingSystem

/**
 * Drives the native build.
 *
 * Every task here just runs one of the shell scripts alongside this file; the
 * real build logic lives there so it can also be run by hand or from CI without
 * Gradle. Outputs land in `native/build/<target>/` and are consumed by the
 * `:library` module.
 */

val currentOs: OperatingSystem = OperatingSystem.current()
val bash = "bash"

/** ABIs shipped in the Android AAR. */
val androidAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

/** iOS slices; only buildable on macOS. */
val iosVariants = listOf("ios", "iosSimulatorArm64", "iosX64")

/**
 * The host's native target, or null on a host the scripts cannot run on (Windows).
 *
 * Null rather than an error: a project that includes this build is configured on
 * every machine that opens it, including ones that only package for another
 * platform. There every native task is skipped with a warning, and `:library`
 * says which native libraries its artifacts lack, as it does for a missing NDK.
 */
val hostTarget: String? = when {
    currentOs.isLinux -> "linux"
    currentOs.isMacOsX -> "darwin"
    else -> null
}

/** Skips this task, with a warning, on a host the shell scripts cannot run on. */
fun Task.onlyOnScriptHosts() {
    val supported = hostTarget != null
    val host = currentOs.toString()
    onlyIf { task ->
        if (!supported) task.logger.warn("Skipping ${task.name}: libtorrent-kmp's native build runs only on Linux or macOS, not $host.")
        supported
    }
}

/**
 * Resolves the Android NDK.
 *
 * `ANDROID_NDK_HOME` wins; otherwise the newest NDK under the SDK is used, so a
 * standard Android Studio install needs no configuration.
 */
fun findNdk(): File? {
    System.getenv("ANDROID_NDK_HOME")?.let { return File(it) }
    System.getenv("ANDROID_NDK")?.let { return File(it) }

    val sdkDir = rootProject.file("local.properties")
        .takeIf { it.exists() }
        ?.inputStream()?.use { java.util.Properties().apply { load(it) } }
        ?.getProperty("sdk.dir")
        ?: System.getenv("ANDROID_HOME")
        ?: System.getenv("ANDROID_SDK_ROOT")
        ?: return null

    val ndkRoot = File(sdkDir, "ndk")
    if (!ndkRoot.isDirectory) return null
    return ndkRoot.listFiles()
        ?.filter { it.isDirectory }
        // Directory names are NDK versions; sort numerically so "29" beats "9".
        ?.maxByOrNull { dir ->
            dir.name.split(".").mapNotNull { it.toIntOrNull() }
                .fold(0L) { acc, part -> acc * 10000 + part }
        }
}

/** Boost headers are fetched once and reused by every target. */
val fetchBoost by tasks.registering(Exec::class) {
    group = "build"
    description = "Downloads and unpacks the Boost headers libtorrent needs."

    inputs.files(projectDir.resolve("fetch-boost.sh"))
    listOf("BOOST_VERSION", "BOOST_ROOT", "LTKMP_ALLOW_SYSTEM_BOOST").forEach { name ->
        inputs.property("env.$name", System.getenv(name) ?: "")
    }
    outputs.dir(layout.projectDirectory.dir("deps"))
    onlyOnScriptHosts()
    workingDir = projectDir
    commandLine(bash, "fetch-boost.sh")
}

/**
 * Inputs shared by every native compile task: the libtorrent submodule (the
 * bulk of what gets compiled), the scripts that fetch and cross-build its
 * dependencies, and the environment that changes what gets built. Without
 * these, bumping the submodule or flipping `LTKMP_USE_OPENSSL` would leave the
 * tasks UP-TO-DATE on stale binaries.
 */
fun Task.nativeSourceInputs() {
    inputs.dir(projectDir.resolve("libtorrent"))
    inputs.files(
        projectDir.resolve("fetch-openssl.sh"),
        projectDir.resolve("build-openssl.sh"),
        projectDir.resolve("konan-toolchain.sh"),
    )
    listOf("LTKMP_USE_OPENSSL", "OPENSSL_VERSION", "OPENSSL_SRC").forEach { name ->
        inputs.property("env.$name", System.getenv(name) ?: "")
    }
}

/** libtorrent + the C shim + the JNI bridge, for the machine doing the build. */
val buildHost by tasks.registering(Exec::class) {
    group = "build"
    description = "Builds libtorrent, the C shim and the JNI bridge for this host."

    dependsOn(fetchBoost)
    inputs.files(
        projectDir.resolve("build.sh"),
        projectDir.resolve("merge-archives.sh"),
        projectDir.resolve("CMakeLists.txt"),
    )
    inputs.dir(projectDir.resolve("c"))
    nativeSourceInputs()
    outputs.dir(projectDir.resolve("build/${hostTarget ?: "unsupported-host"}"))
    onlyOnScriptHosts()

    workingDir = projectDir
    environment("TARGET", hostTarget ?: "")
    commandLine(bash, "build.sh")
}

/**
 * The same libraries again, but built with Kotlin/Native's own toolchain.
 *
 * Kotlin/Native links linuxX64 against its bundled sysroot, not the host's, so
 * the archive cinterop consumes has to be compiled against that sysroot too.
 * The JVM's JNI library still comes from [buildHost] -- it runs on the host
 * glibc and wants the host toolchain.
 */
val buildLinuxKonan by tasks.registering(Exec::class) {
    group = "build"
    description = "Builds libtorrent and the C shim against Kotlin/Native's Linux sysroot."

    val isLinuxHost = currentOs.isLinux
    onlyIf { task ->
        if (!isLinuxHost) {
            task.logger.warn("Skipping linuxX64 native build: only supported on Linux hosts.")
            false
        } else {
            true
        }
    }

    dependsOn(fetchBoost)
    inputs.files(
        projectDir.resolve("build.sh"),
        projectDir.resolve("merge-archives.sh"),
        projectDir.resolve("CMakeLists.txt"),
        projectDir.resolve("cmake/konan-linux-x64.toolchain.cmake"),
    )
    inputs.dir(projectDir.resolve("c"))
    nativeSourceInputs()
    outputs.dir(projectDir.resolve("build/linuxKonan"))

    workingDir = projectDir
    environment("TARGET", "linuxKonan")
    commandLine(bash, "build.sh")
}

/** One task per Android ABI, plus an aggregate. */
val buildAndroid by tasks.registering {
    group = "build"
    description = "Builds the JNI bridge for every Android ABI."
}

androidAbis.forEach { abi ->
    val task = tasks.register<Exec>("buildAndroid${abi.replace("-", "")}") {
        group = "build"
        description = "Builds the JNI bridge for Android $abi."

        dependsOn(fetchBoost)
        inputs.files(
            projectDir.resolve("build-android.sh"),
            projectDir.resolve("CMakeLists.txt"),
        )
        inputs.dir(projectDir.resolve("c"))
        nativeSourceInputs()
        outputs.dir(projectDir.resolve("build/android-$abi"))

        val ndk = findNdk()
        inputs.property("env.ANDROID_NDK", ndk?.absolutePath ?: "")
        val abiName = abi
        onlyOnScriptHosts()
        onlyIf { task ->
            if (ndk == null) {
                task.logger.warn(
                    "Skipping Android $abiName: no NDK found. " +
                        "Set ANDROID_NDK_HOME or install one via the SDK manager."
                )
                false
            } else {
                true
            }
        }

        workingDir = projectDir
        environment("ARCH", abi)
        if (ndk != null) environment("ANDROID_NDK", ndk.absolutePath)
        commandLine(bash, "build-android.sh")
    }
    buildAndroid.configure { dependsOn(task) }
}

/** One task per iOS slice, plus an aggregate. */
val buildIos by tasks.registering {
    group = "build"
    description = "Builds libtorrent and the C shim for every iOS slice."
}

iosVariants.forEach { variant ->
    val task = tasks.register<Exec>("buildIos${variant.replaceFirstChar { it.uppercase() }}") {
        group = "build"
        description = "Builds libtorrent and the C shim for $variant."

        dependsOn(fetchBoost)
        inputs.files(
            projectDir.resolve("build-ios.sh"),
            projectDir.resolve("merge-archives.sh"),
            projectDir.resolve("CMakeLists.txt"),
        )
        inputs.dir(projectDir.resolve("c"))
        nativeSourceInputs()
        outputs.dir(projectDir.resolve("build/$variant"))

        val isMacHost = currentOs.isMacOsX
        val variantName = variant
        onlyIf { task ->
            if (!isMacHost) {
                task.logger.warn("Skipping $variantName: iOS slices can only be built on macOS.")
                false
            } else {
                true
            }
        }

        workingDir = projectDir
        environment("VARIANT", variant)
        commandLine(bash, "build-ios.sh")
    }
    buildIos.configure { dependsOn(task) }
}

/** Everything buildable on this machine. */
tasks.register("buildAll") {
    group = "build"
    description = "Builds every native artifact this host can produce."
    dependsOn(buildHost, buildAndroid)
    if (currentOs.isLinux) dependsOn(buildLinuxKonan)
    if (currentOs.isMacOsX) dependsOn(buildIos)
}

tasks.register<Delete>("clean") {
    group = "build"
    description = "Removes native build output. Leaves the Boost download in place."
    delete(
        projectDir.resolve("build"),
        projectDir.resolve("build_linux"),
        projectDir.resolve("build_darwin"),
        projectDir.resolve("build_linuxKonan"),
    )
    delete(projectDir.listFiles()?.filter {
        it.isDirectory && (it.name.startsWith("build_android_") || it.name.startsWith("build_ios"))
    } ?: emptyList<File>())
}
