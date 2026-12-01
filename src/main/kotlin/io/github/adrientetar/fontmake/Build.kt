package io.github.adrientetar.fontmake

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * How [FontMake.compile] turns a request into fonts on disk:
 *
 * 1. Check the source supports the requested formats.
 * 2. Plan fontmake runs: one run can't build every combination of formats (see [planRuns]).
 * 3. Run fontmake for each, in a temporary build directory.
 * 4. Post-process: set overlap flags, autohint CFF, compress web fonts, drop unrequested formats.
 * 5. Once every run has succeeded, move the fonts to their destination, so failures
 *    and cancellations leave it untouched.
 */
internal object Build {

    fun compile(sourcePath: String, options: CompileOptions): CompilationResult {
        // 1. Check the source
        val source = File(sourcePath).absoluteFile
        if (!source.exists()) {
            return error("Source file not found: $sourcePath", ErrorKind.SOURCE_NOT_FOUND)
        }
        val sourceKind = SourceKind.of(source)
            ?: return invalidOptions(
                "Unsupported source type: ${source.name} " +
                    "(expected .ufo, .ufoz, .designspace, .glyphs or .glyphspackage)"
            )
        if (sourceKind == SourceKind.UFO) {
            val needsMasters = options.formats.map { it.compressedFrom ?: it }.filter { it.requiresMasters }.distinct()
            if (needsMasters.isNotEmpty()) {
                return invalidOptions(
                    "${needsMasters.joinToString()} output requires a .designspace or .glyphs source, not a single UFO"
                )
            }
        }

        // 2. Plan fontmake runs
        val runs = planRuns(options.formats, options.interpolateInstances && sourceKind.canInterpolate)

        // 3-5. Build privately, then deliver
        val destination = options.outputDir?.let { File(it).absoluteFile } ?: source.parentFile
        val deadline = options.timeout?.let { TimeSource.Monotonic.markNow() + it }
        val buildDir = Files.createTempDirectory("kotlin-fontmake-build").toFile()
        try {
            return buildAndDeliver(source.path, runs, options, buildDir, destination, deadline)
        } finally {
            buildDir.deleteRecursively()
        }
    }

    internal enum class SourceKind(val canInterpolate: Boolean) {
        UFO(false),
        DESIGNSPACE(true),
        GLYPHS(true),
        ;

        companion object {
            fun of(file: File): SourceKind? {
                val name = file.name.lowercase()
                return when {
                    name.endsWith(".designspace") -> DESIGNSPACE
                    name.endsWith(".glyphs") || name.endsWith(".glyphspackage") -> GLYPHS
                    name.endsWith(".ufo") || name.endsWith(".ufoz") || name.endsWith(".ufo.json") -> UFO
                    else -> null
                }
            }
        }
    }

    /** One fontmake process: the formats it builds (`-o`) and whether it interpolates instances (`-i`). */
    internal data class FontmakeRun(
        val formats: List<OutputFormat>,
        val interpolateInstances: Boolean,
    )

    /**
     * Split [formats] into as few fontmake runs as possible. Formats only share a run if:
     * - they agree on `-i`, which fontmake rejects with variable or interpolatable outputs;
     * - they have different file extensions, so each file maps back to one format
     *   (fontmake also rejects `otf` with `otf-cff2`);
     * - at most one is variable: fontmake 3.12 crashes on the second variable font of a run.
     */
    internal fun planRuns(formats: Set<OutputFormat>, interpolateInstances: Boolean): List<FontmakeRun> {
        val fontmakeFormats = formats.map { it.compressedFrom ?: it }.filter { it.isNative }.distinct()
        return fontmakeFormats
            .groupBy { interpolateInstances && !it.requiresMasters }
            .flatMap { (interpolate, group) ->
                val runs = mutableListOf<MutableList<OutputFormat>>()
                for (format in group) {
                    val run = runs.firstOrNull { run -> run.none { it.conflictsWith(format) } }
                        ?: mutableListOf<OutputFormat>().also { runs.add(it) }
                    run.add(format)
                }
                runs.map { FontmakeRun(it, interpolate) }
            }
    }

    private fun OutputFormat.conflictsWith(other: OutputFormat) =
        fileExtension == other.fileExtension || (isVariable && other.isVariable)

    internal fun fontmakeArguments(
        sourcePath: String,
        run: FontmakeRun,
        outline: OutlineOptions,
        outputDir: String?,
    ): List<String> = buildList {
        add(sourcePath)

        add("-o")
        addAll(run.formats.mapNotNull { it.flag })

        outputDir?.let {
            add("--output-dir")
            add(it)
        }

        if (run.interpolateInstances) {
            add("-i")
        }

        if (outline.flattenComponents) {
            add("-f")
        }

        // fontmake removes overlaps by default, so only the opt-out needs a flag.
        if (outline.removeOverlaps == false) {
            add("--keep-overlaps")
        }

        when (outline.autohint) {
            true -> add("--autohint")
            false -> add("--no-autohint")
            null -> {}
        }

        when (outline.subroutinize) {
            true -> addAll(listOf("--optimize-cff", "2"))
            false -> addAll(listOf("--optimize-cff", "1"))
            null -> {}
        }

        when (outline.productionNames) {
            true -> add("--production-names")
            false -> add("--no-production-names")
            null -> {}
        }

        addAll(outline.extraArgs)
    }

    private fun buildAndDeliver(
        sourcePath: String,
        runs: List<FontmakeRun>,
        options: CompileOptions,
        buildDir: File,
        destination: File,
        deadline: TimeMark?,
    ): CompilationResult {
        // Built file to its path relative to the destination.
        val built = mutableListOf<Pair<File, String>>()
        val log = StringBuilder()

        for ((index, run) in runs.withIndex()) {
            val runDir = File(buildDir, "run$index").apply { mkdirs() }
            // Without an output dir, fontmake writes its default subfolders (master_ttf/, ...)
            // into its working directory; they are recreated next to the source.
            val outDir = if (options.outputDir != null) File(runDir, "out") else runDir

            log.append("# Run ${index + 1}/${runs.size}")
            when (val result = buildOne(sourcePath, run, options, runDir, outDir, deadline)) {
                is CompilationResult.Success -> {
                    log.appendLine().appendLine(result.output)
                    result.fonts.forEach { font ->
                        val file = File(font.path)
                        built.add(file to file.relativeTo(outDir).path)
                    }
                }
                is CompilationResult.Error -> {
                    log.appendLine(" FAILED").appendLine(result.output)
                    return result.copy(output = log.toString())
                }
            }
        }

        val fonts = try {
            built.map { (file, relativePath) -> moveInto(file, File(destination, relativePath)) }
        } catch (e: IOException) {
            return error("Could not write compiled fonts to $destination: ${e.message}", ErrorKind.INTERNAL, log.toString())
        }
        return CompilationResult.Success(fonts = fonts, output = log.toString())
    }

    /** Returned fonts are still inside [outDir]. */
    private fun buildOne(
        sourcePath: String,
        run: FontmakeRun,
        options: CompileOptions,
        runDir: File,
        outDir: File,
        deadline: TimeMark?,
    ): CompilationResult {
        val args = fontmakeArguments(
            sourcePath,
            run,
            options.outline,
            outputDir = if (outDir != runDir) outDir.absolutePath else null,
        )
        val fontmake = try {
            NativeBinary.run(args, runDir, deadline)
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            return launchFailed(e)
        }
        if (fontmake.timedOut) return timedOut(fontmake.output)
        if (fontmake.exitCode != 0) return Diagnostics.failure(fontmake.exitCode, fontmake.output)

        val log = StringBuilder(fontmake.output)
        val fonts = findFontFiles(outDir)

        if (options.outline.overlapFlags) {
            val ttfs = fonts.filter { it.extension.equals("ttf", ignoreCase = true) }
            runOnFonts(listOf("--set-overlap-flags"), ttfs, "Failed to set overlap flags", deadline, log)?.let { return it }
        }
        // fontmake only runs ttfautohint. Interpolatable masters stay unhinted, as hinting
        // each one separately would make them incompatible.
        if (options.outline.autohint == true && OutputFormat.OTF_INTERPOLATABLE !in run.formats) {
            val otfs = fonts.filter { it.extension.equals("otf", ignoreCase = true) }
            val command = listOf("--autohint-cff") + if (options.outline.subroutinize == false) listOf("--no-subroutinize") else emptyList()
            runOnFonts(command, otfs, "Failed to autohint CFF", deadline, log)?.let { return it }
        }
        val webFonts = mutableListOf<File>()
        compressWebFonts(fonts, run, options.formats, deadline, log, into = webFonts)?.let { return it }

        return CompilationResult.Success(
            fonts = (keepRequested(fonts, run, options.formats) + webFonts)
                .map { CompiledFont(path = it.absolutePath, name = it.name) },
            output = log.toString(),
        )
    }

    /** Run a helper command that edits [fonts] in place. Returns an error, or null on success. */
    private fun runOnFonts(
        command: List<String>,
        fonts: List<File>,
        failure: String,
        deadline: TimeMark?,
        log: StringBuilder,
    ): CompilationResult.Error? {
        if (fonts.isEmpty()) return null

        val step = runPostProcessStep(command + fonts.map { it.absolutePath }, deadline)
            ?: return timedOut(log.toString())
        log.append(step.output)
        if (step.exitCode != 0) {
            val reason = step.output.trim().lines().lastOrNull().orEmpty()
            return error("$failure: $reason", ErrorKind.INTERNAL, log.toString(), step.exitCode)
        }
        return null
    }

    /** Adds compressed fonts to [into]. Returns an error, or null on success. */
    private fun compressWebFonts(
        fonts: List<File>,
        run: FontmakeRun,
        requested: Set<OutputFormat>,
        deadline: TimeMark?,
        log: StringBuilder,
        into: MutableList<File>,
    ): CompilationResult.Error? {
        for (webFormat in requested.filter { it.isWebFormat && it.compressedFrom in run.formats }) {
            val compression = webFormat.compression ?: continue
            // A run builds at most one format per extension (see planRuns).
            val extension = webFormat.compressedFrom?.fileExtension ?: continue

            for (font in fonts.filter { it.extension.equals(extension, ignoreCase = true) }) {
                val output = File(font.parentFile, font.nameWithoutExtension + "." + compression.extension)
                val step = runPostProcessStep(
                    listOf("--compress", compression.extension, font.absolutePath, output.absolutePath),
                    deadline,
                ) ?: return timedOut(log.toString())

                if (step.exitCode != 0 || !output.exists()) {
                    log.append(step.output)
                    return error(
                        "Failed to compress ${font.name} to ${compression.extension}",
                        ErrorKind.INTERNAL,
                        log.toString(),
                        step.exitCode,
                    )
                }
                into.add(output)
                log.appendLine("Compressed: ${font.name} -> ${output.name}")
            }
        }
        return null
    }

    /** Drop fonts that were only built to be compressed into a web format. */
    private fun keepRequested(fonts: List<File>, run: FontmakeRun, requested: Set<OutputFormat>): List<File> {
        val extensions = requested
            .filter { it.isNative && it in run.formats }
            .flatMap { if (it == OutputFormat.UFO) listOf("ufo", "ufoz") else listOfNotNull(it.fileExtension) }
            .toSet()
        return fonts.filter { it.extension.lowercase() in extensions }
    }

    /** Run one of the binary's helper commands. Returns null on timeout. */
    private fun runPostProcessStep(args: List<String>, deadline: TimeMark?): NativeRun? {
        val run = try {
            NativeBinary.run(args, deadline = deadline)
        } catch (e: IOException) {
            return NativeRun(-1, "Failed to execute fontmake: ${e.message}\n", timedOut = false)
        }
        return if (run.timedOut) null else run
    }

    private fun findFontFiles(dir: File): List<File> {
        val extensions = setOf("otf", "ttf", "ufoz")
        return dir.walkTopDown()
            .onEnter { !it.name.endsWith(".ufo", ignoreCase = true) || it == dir }
            .filter { file ->
                val ext = file.extension.lowercase()
                (file.isFile && ext in extensions) || (file.isDirectory && ext == "ufo")
            }
            .toList()
    }

    private fun moveInto(source: File, target: File): CompiledFont {
        target.absoluteFile.parentFile.mkdirs()
        if (source.isDirectory) {
            // Directories can't be moved across file systems; copy instead.
            target.deleteRecursively()
            if (!source.copyRecursively(target, overwrite = true)) throw IOException("Failed to copy $source")
        } else {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        return CompiledFont(path = target.absolutePath, name = target.name)
    }

    private fun error(message: String, kind: ErrorKind, output: String = "", exitCode: Int = -1) =
        CompilationResult.Error(message = message, exitCode = exitCode, output = output, kind = kind)

    private fun invalidOptions(message: String) = error(message, ErrorKind.INVALID_OPTIONS)

    private fun launchFailed(e: Exception) =
        error("The bundled fontmake binary could not be started: ${e.message}", ErrorKind.LAUNCH_FAILED, e.toString())

    private fun timedOut(output: String) = error("fontmake timed out", ErrorKind.TIMEOUT, output)
}
