package io.github.adrientetar.fontmake

import java.io.File
import java.io.IOException
import java.net.JarURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import kotlin.io.path.setPosixFilePermissions
import kotlin.time.TimeMark

/**
 * The fontmake executable, extracted once from `/natives/<platform>/` in the classifier JAR
 * into the user cache directory unless [FontMake.BINARY_PATH_PROPERTY] is set.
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

        val resource = NativeBinary::class.java.getResource(resourcePath)
            ?: throw IllegalStateException(
                "Native fontmake binary not found for platform: $platform. " +
                    "Resource path: $resourcePath"
            )

        val cacheDir = cacheRoot()?.resolve("kotlin-fontmake/launchers/$platform-${contentKey(resource)}")
        return try {
            cacheDir?.let { extractOnce(resource, it.resolve(binaryName)) }
        } catch (e: IOException) {
            null
        } ?: extractToTemp(resource, binaryName)
    }

    /**
     * Copies [resource] to [target] unless an earlier run already did. [target] is keyed by the
     * resource's content, so it never needs replacing; concurrent first runs each write their own
     * temp file and atomically move it into place.
     */
    internal fun extractOnce(resource: URL, target: Path): Path {
        if (Files.isRegularFile(target)) return target

        Files.createDirectories(target.parent)
        val temp = Files.createTempFile(target.parent, target.fileName.toString(), ".tmp")
        try {
            resource.openStream().use { Files.copy(it, temp, StandardCopyOption.REPLACE_EXISTING) }
            makeExecutable(temp)
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                // E.g. on Windows, another process already moved its copy in and is running it.
                if (!Files.isRegularFile(target)) throw e
            }
        } finally {
            Files.deleteIfExists(temp)
        }
        return target
    }

    /** Fallback when the cache directory isn't writable: a fresh copy for this JVM only. */
    private fun extractToTemp(resource: URL, binaryName: String): Path {
        val tempDir = Files.createTempDirectory("kotlin-fontmake")
        val binaryPath = tempDir.resolve(binaryName)

        // Registered in reverse deletion order.
        tempDir.toFile().deleteOnExit()
        binaryPath.toFile().deleteOnExit()
        resource.openStream().use { Files.copy(it, binaryPath) }
        makeExecutable(binaryPath)

        return binaryPath
    }

    /** Identifies the binary's content without reading it: its CRC and size from the JAR index. */
    private fun contentKey(resource: URL): String {
        val connection = resource.openConnection()
        if (connection is JarURLConnection) {
            val entry = connection.jarEntry
            return "%08x-%d".format(entry.crc, entry.size)
        }
        val file = File(resource.toURI())
        return "${file.length()}-${file.lastModified()}"
    }

    /** The same directory as Nuitka's `{CACHE_DIR}`, where the binary unpacks its payload. */
    private fun cacheRoot(): Path? {
        val dir = if (detectPlatform().startsWith("windows")) {
            System.getenv("LOCALAPPDATA")
        } else {
            System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() }
                ?: System.getProperty("user.home")?.let { "$it/.cache" }
        }
        return dir?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
    }

    private fun makeExecutable(path: Path) {
        try {
            path.setPosixFilePermissions(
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
}
