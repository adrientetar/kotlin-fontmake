package io.github.adrientetar.fontmake

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import kotlin.io.path.setPosixFilePermissions
import kotlin.time.TimeMark

/**
 * The fontmake executable, extracted on first use from `/natives/<platform>/` in the
 * classifier JAR unless [FontMake.BINARY_PATH_PROPERTY] is set.
 *
 * It also accepts helper commands (`--compress`, `--set-overlap-flags`);
 * see `fontmake_entry.py`.
 */
internal object NativeBinary {
    private val path: Path by lazy {
        System.getProperty(FontMake.BINARY_PATH_PROPERTY)?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            ?: extract()
    }

    /** @throws IllegalStateException if there is no binary for this platform */
    fun run(args: List<String>, workingDir: File? = null, deadline: TimeMark? = null): NativeRun =
        NativeProcess.run(listOf(path.toString()) + args, workingDir, deadline)

    /** E.g. `macos-arm64` or `windows-x64`. */
    fun detectPlatform(): String {
        val osName = System.getProperty("os.name").lowercase()
        val osArch = System.getProperty("os.arch").lowercase()

        val os = when {
            "mac" in osName || "darwin" in osName -> "macos"
            "windows" in osName -> "windows"
            else -> "linux"
        }

        val arch = when (osArch) {
            "aarch64", "arm64" -> "arm64"
            else -> "x64"
        }

        return "$os-$arch"
    }

    private fun extract(): Path {
        val platform = detectPlatform()
        val binaryName = if (platform.startsWith("windows")) "fontmake.exe" else "fontmake"
        val resourcePath = "/natives/$platform/$binaryName"

        val resourceStream = NativeBinary::class.java.getResourceAsStream(resourcePath)
            ?: throw IllegalStateException(
                "Native fontmake binary not found for platform: $platform. " +
                    "Resource path: $resourcePath"
            )

        val tempDir = Files.createTempDirectory("kotlin-fontmake")
        val binaryPath = tempDir.resolve(binaryName)

        // Registered in reverse deletion order.
        tempDir.toFile().deleteOnExit()
        binaryPath.toFile().deleteOnExit()
        resourceStream.use { Files.copy(it, binaryPath) }

        if (!platform.startsWith("windows")) {
            try {
                binaryPath.setPosixFilePermissions(
                    setOf(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE,
                    )
                )
            } catch (e: UnsupportedOperationException) {
                // File system without POSIX permissions
            }
        }

        return binaryPath
    }
}
