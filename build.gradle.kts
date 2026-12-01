import java.io.File
import java.net.URI
import java.security.MessageDigest

plugins {
    alias(libs.plugins.kotlin.jvm)
    id("java-library")
    alias(libs.plugins.maven.publish)
}

val GROUP: String by project
val VERSION_NAME: String by project

group = GROUP
// Pass -Prelease to publish the clean version; otherwise builds use -SNAPSHOT
// to avoid conflicting with Maven Central releases.
version = if (providers.gradleProperty("release").isPresent) VERSION_NAME else "$VERSION_NAME-SNAPSHOT"

repositories {
    mavenCentral()
}

dependencies {
    testImplementation(kotlin("test"))
    testImplementation(libs.truth)
    // Only for testing cancellation from coroutines; the library itself has no coroutines dependency.
    testImplementation(libs.kotlinx.coroutines.core)
}

tasks.test {
    useJUnitPlatform()
}

// Platform detection
val osName = providers.systemProperty("os.name").map { it.lowercase() }
val osArch = providers.systemProperty("os.arch").map { it.lowercase() }

val currentOs = osName.map { name ->
    when {
        name.contains("mac") || name.contains("darwin") -> "macos"
        name.contains("windows") -> "windows"
        else -> "linux"
    }
}

val currentArch = osArch.map { arch ->
    when {
        arch == "aarch64" || arch == "arm64" -> "arm64"
        else -> "x64"
    }
}

val platformClassifier = providers.zip(currentOs, currentArch) { os, arch -> "$os-$arch" }

val nativeBinaryName = currentOs.map { os ->
    when (os) {
        "windows" -> "fontmake.exe"
        else -> "fontmake"
    }
}

// Directory for platform-specific native binary
val nativeBinDir = layout.buildDirectory.dir(platformClassifier.map { "native/$it" })

// fontmake version to build
val fontmakeVersion = providers.environmentVariable("FONTMAKE_VERSION").orElse("3.12.2")
// Nuitka version to build with
val nuitkaVersion = providers.environmentVariable("NUITKA_VERSION").orElse("4.4")

// uv package manager - resolve from PATH (optionally override via UV_PATH)
val uvPath = providers.environmentVariable("UV_PATH").orElse("uv")

// Python version to use for building the native binary (uv will download if needed)
val pythonVersion = providers.environmentVariable("PYTHON_VERSION").orElse("3.14")

// Virtual environment directory
val venvDir = layout.buildDirectory.dir("venv")
val venvPython = venvDir.map { dir ->
    val os = System.getProperty("os.name").lowercase()
    if (os.contains("windows")) {
        dir.file("Scripts/python.exe").asFile.absolutePath
    } else {
        dir.file("bin/python").asFile.absolutePath
    }
}

// Nuitka output directory
val nuitkaOutputDir = layout.buildDirectory.dir("nuitka")

val fontmakeEntryPoint = file("src/main/python/fontmake_entry.py")

// otfautohint (CFF autohinting) is pure Python, but afdko has no wheels for current Python,
// so take just that module from the afdko source release.
val afdkoVersion = "5.0.1"
val afdkoSha256 = "7b2d3d659accf174cf5529ca50a389a67500f431647c4e86750cc14142153a41"
val afdkoArchive = layout.buildDirectory.file("downloads/afdko-$afdkoVersion.tar.gz")
val afdkoPythonDir = layout.buildDirectory.dir("afdko")

val downloadAfdko = tasks.register("downloadAfdko") {
    description = "Download the afdko source release"
    val archive = afdkoArchive.get().asFile
    inputs.property("afdkoSha256", afdkoSha256)
    outputs.file(archive)
    doLast {
        val url = URI("https://github.com/adobe-type-tools/afdko/archive/refs/tags/$afdkoVersion.tar.gz").toURL()
        archive.parentFile.mkdirs()
        url.openStream().use { input -> archive.outputStream().use { input.copyTo(it) } }
        val sha256 = MessageDigest.getInstance("SHA-256").digest(archive.readBytes()).joinToString("") { "%02x".format(it) }
        if (sha256 != afdkoSha256) {
            archive.delete()
            throw GradleException("afdko $afdkoVersion checksum mismatch: $sha256")
        }
    }
}

tasks.register<Sync>("extractOtfautohint") {
    description = "Extract otfautohint from the afdko source release"
    from(downloadAfdko.map { tarTree(resources.gzip(afdkoArchive.get().asFile)) }) {
        include("*/python/afdko/__init__.py", "*/python/afdko/otfautohint/**")
        // afdko-<version>/python/afdko/... -> afdko/...
        eachFile { relativePath = RelativePath(true, *relativePath.segments.drop(2).toTypedArray()) }
    }
    includeEmptyDirs = false
    into(afdkoPythonDir)
}

// Create virtual environment with uv
tasks.register<Exec>("createVenv") {
    description = "Create Python virtual environment using uv"
    executable = uvPath.get()

    val venvPythonFile = venvPython.map { File(it) }

    args(
        "venv",
        "--python", pythonVersion.get(),
        "--managed-python",
        venvDir.get().asFile.absolutePath,
    )
    workingDir = projectDir

    // Recreate the venv if it exists but is broken (e.g. missing python).
    doFirst {
        val venvRoot = venvDir.get().asFile
        val pythonExe = venvPythonFile.get()
        if (venvRoot.exists() && !pythonExe.exists()) {
            venvRoot.deleteRecursively()
        }
    }

    inputs.property("pythonVersion", pythonVersion.get())
    inputs.property("uvExecutable", executable)
    outputs.dir(venvDir)
    outputs.file(venvPythonFile)
}

// Install dependencies with uv
tasks.register<Exec>("installNuitkaDependencies") {
    description = "Install Nuitka and fontmake Python packages using uv"
    dependsOn("createVenv")
    executable = uvPath.get()
    args(
        "pip",
        "install",
        "--quiet",
        "--python",
        venvPython.get(),
        "nuitka==${nuitkaVersion.get()}",
        // [all] includes skia-pathops and ttfautohint-py, needed for overlap removal and --autohint.
        "fontmake[all]==${fontmakeVersion.get()}",
        // These are commonly imported by fontmake's dependency stack but are not
        // declared directly on the fontmake distribution.
        "cu2qu",
        "defcon",
        "mutatorMath",
        "fs",
        // Brotli is required for WOFF2 compression
        "brotli",
        // otfautohint's overlap handling
        "booleanOperations",
    )
    // ttfautohint-py has no linux-arm64 wheel, and its sdist lacks the git submodules needed to
    // build the ttfautohint executable. Build it from the tagged repo instead (needs autotools,
    // libtool, bison, flex and ragel); the env var makes the build include the executable.
    if (platformClassifier.get() == "linux-arm64") {
        args("ttfautohint-py @ git+https://github.com/fonttools/ttfautohint-py@v0.6.1")
        environment("TTFAUTOHINTPY_BUNDLE_EXE", "1")
    }
    workingDir = projectDir
}

tasks.register<Exec>("buildFontmakeBinary") {
    description = "Build fontmake as a self-contained onefile binary using Nuitka"
    dependsOn("installNuitkaDependencies", "extractOtfautohint")

    val outputDir = nuitkaOutputDir.get().asFile
    val outputBinary = outputDir.resolve(nativeBinaryName.get())

    // Define Nuitka arguments as a list so we can track them as inputs
    val nuitkaArgs = listOf(
        "-m", "nuitka",
        "--mode=onefile",
        // Unpack once into a per-user cache and reuse it. One folder per version and platform, so
        // different builds never replace files that another one may be running.
        "--onefile-tempdir-spec={CACHE_DIR}/kotlin-fontmake/${project.version}-${platformClassifier.get()}",
        // Prefer following imports over forcing entire packages; forcing packages
        // tends to pull in tests and other heavy optional deps.
        "--follow-imports",
        "--include-package=fontmake",
        // openstep_plist is a Cython module that glyphsLib uses for parsing .glyphs files
        "--include-package=openstep_plist",
        // glyphsLib.filters is dynamically loaded by ufo2ft
        "--include-package=glyphsLib.filters",
        // glyphsLib needs its data files (GlyphData.xml, etc.) at runtime
        "--include-package-data=glyphsLib",
        // cffsubr needs its bundled 'tx' binary at runtime
        "--include-package-data=cffsubr",
        // Nuitka never treats .exe files as package data unless a pattern names them (Windows).
        "--include-package-data=cffsubr:*.exe",
        // ttfautohint-py (>= 0.6) runs its bundled 'ttfautohint' executable
        "--include-package-data=ttfautohint",
        "--include-package-data=ttfautohint:*.exe",
        // ufo2ft loads filters and feature writers by name (from UFO lib keys)
        "--include-package=ufo2ft.filters",
        "--include-package=ufo2ft.featureWriters",
        // Optional overlap-removal backend (--overlaps-backend pathops)
        "--include-package=pathops",

        // Anti-bloat: avoid pulling in interactive shells, test frameworks, docs tooling, etc.
        "--noinclude-setuptools-mode=nofollow",
        "--noinclude-pytest-mode=nofollow",
        "--noinclude-unittest-mode=nofollow",
        "--noinclude-pydoc-mode=nofollow",
        "--noinclude-IPython-mode=nofollow",
        // Some libraries import doctest helpers; not needed for deployments.
        "--nofollow-import-to=doctest",
        "--output-filename=${nativeBinaryName.get()}",
        "--output-dir=${outputDir.absolutePath}",
        "--remove-output",
        "--assume-yes-for-downloads",
        fontmakeEntryPoint.absolutePath,
    )

    // Track inputs so Gradle knows when to rebuild
    inputs.property("nuitkaArgs", nuitkaArgs)
    inputs.file(fontmakeEntryPoint)
    inputs.dir(afdkoPythonDir)

    // Track output binary specifically (not the whole dir which Nuitka cleans)
    outputs.file(outputBinary)

    doFirst {
        outputDir.mkdirs()
    }

    executable = venvPython.get()
    args(nuitkaArgs)
    // Lets Nuitka find the extracted afdko package.
    environment("PYTHONPATH", afdkoPythonDir.get().asFile.absolutePath)
    workingDir = projectDir
}

tasks.register<Copy>("copyNativeBinary") {
    description = "Copy the built fontmake binary to platform-specific directory"
    dependsOn("buildFontmakeBinary")

    from(nuitkaOutputDir) {
        include(nativeBinaryName.get())
    }
    into(nativeBinDir)
}

tasks.register("prepareNative") {
    description = "Prepare native fontmake binary"
    dependsOn("copyNativeBinary")
}

// Base JAR with only Kotlin code (native binaries are in classifier JARs)
tasks.jar {
    archiveClassifier.set("")
}

// Platform-specific JAR containing only the native binary
val nativeJar by tasks.registering(Jar::class) {
    dependsOn("copyNativeBinary")
    archiveClassifier.set(platformClassifier)
    from(nativeBinDir) {
        include("fontmake", "fontmake.exe")
        into("natives/${platformClassifier.get()}")
    }
}

// Tests use the packaged classifier JAR, exactly as consumers get it.
dependencies {
    testRuntimeOnly(files(nativeJar))
}

// Platform-specific native JARs (used by CI publish job when multiple native binaries are present)
val currentNativeClassifier = platformClassifier.get()
val allNativeClassifiers = listOf(
    "macos-arm64",
    "macos-x64",
    "linux-x64",
    "linux-arm64",
    "windows-x64",
)

val nativeJarsByClassifier: Map<String, TaskProvider<Jar>> =
    allNativeClassifiers
        .filter { it != currentNativeClassifier }
        .associateWith { classifier ->
            tasks.register<Jar>("nativeJar_${classifier.replace('-', '_')}") {
                archiveClassifier.set(classifier)
                val dir = layout.buildDirectory.dir("native/$classifier")
                from(dir) {
                    into("natives/$classifier")
                }
                onlyIf { dir.get().asFile.exists() && (dir.get().asFile.listFiles()?.isNotEmpty() == true) }
            }
        }

tasks.named("build") {
    dependsOn(nativeJar)
}

// Hook into vanniktech maven-publish to add native JARs as additional artifacts
publishing {
    publications.withType<MavenPublication>().configureEach {
        artifact(nativeJar)
        // Only publish additional platform artifacts when CI has produced them.
        if (providers.environmentVariable("CI").isPresent) {
            nativeJarsByClassifier.values.forEach { artifact(it) }
        }
    }
}

mavenPublishing {
    publishToMavenCentral()
    if (providers.environmentVariable("CI").isPresent) {
        signAllPublications()
    }
}
