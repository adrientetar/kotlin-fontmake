package io.github.adrientetar.fontmake

import java.io.File

/**
 * Kotlin wrapper for fontmake, Google's Python font compiler.
 *
 * fontmake compiles fonts from various sources (.glyphs, .ufo, .designspace)
 * into binaries (.otf, .ttf). It supports static instances and variable fonts.
 *
 * This wrapper uses a pre-compiled standalone fontmake binary bundled with the library,
 * so no Python installation is required. See [Build] for the steps [compile] goes through.
 *
 * Example usage:
 * ```kotlin
 * val result = FontMake.compile(
 *     sourcePath = "/path/to/MyFont.glyphs",
 *     options = CompileOptions(
 *         formats = setOf(OutputFormat.OTF, OutputFormat.WOFF2_OTF, OutputFormat.VARIABLE),
 *         interpolateInstances = true,
 *     ),
 * )
 *
 * when (result) {
 *     is CompilationResult.Success -> {
 *         for (font in result.fonts) {
 *             println("Created: ${font.path}")
 *         }
 *     }
 *     is CompilationResult.Error -> {
 *         println("Compilation failed: ${result.message}")
 *     }
 * }
 * ```
 */
object FontMake {
    /**
     * System property pointing at a fontmake binary to use instead of the bundled one,
     * e.g. one signed inside a notarized macOS app bundle.
     */
    const val BINARY_PATH_PROPERTY = "io.github.adrientetar.fontmake.binary"

    /**
     * Compile a font from a source file.
     *
     * Blocks until done. Interrupting the thread kills fontmake; from a coroutine, use
     * `runInterruptible(Dispatchers.IO) { ... }` so cancellation stops the compilation.
     *
     * @param sourcePath Path to the font source (.ufo, .ufoz, .designspace, .glyphs or .glyphspackage)
     * @param options Compilation options
     * @return CompilationResult indicating success or failure
     * @throws InterruptedException if the calling thread is interrupted
     */
    fun compile(
        sourcePath: String,
        options: CompileOptions = CompileOptions(),
    ): CompilationResult = Build.compile(sourcePath, options)

    /**
     * Get the version of the bundled fontmake binary.
     *
     * @return Version string, or null if the binary is missing or cannot run
     */
    fun version(): String? = try {
        val result = NativeBinary.run(listOf("--version"))
        if (result.exitCode == 0) result.output.trim() else null
    } catch (e: InterruptedException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /**
     * Compress a font file to WOFF or WOFF2 format.
     *
     * @param inputPath Path to the input font file (.otf or .ttf)
     * @param outputPath Path for the output web font file
     * @param format Compression format (WOFF or WOFF2)
     * @return true if compression succeeded, false otherwise
     * @throws InterruptedException if the calling thread is interrupted
     */
    fun compress(
        inputPath: String,
        outputPath: String,
        format: CompressionFormat,
    ): Boolean {
        val inputFile = File(inputPath)
        val outputFile = File(outputPath)

        if (!inputFile.exists()) {
            return false
        }

        return try {
            val run = NativeBinary.run(
                listOf("--compress", format.extension, inputFile.absolutePath, outputFile.absolutePath),
            )
            run.exitCode == 0 && outputFile.exists()
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }
}
