package io.github.adrientetar.fontmake

import kotlin.time.Duration

/**
 * Output format for font compilation.
 */
enum class OutputFormat(
    /** fontmake's `-o` value; null for web formats. */
    internal val flag: String?,
    /** For web formats, the format that is built and then compressed. */
    internal val compressedFrom: OutputFormat? = null,
    internal val compression: CompressionFormat? = null,
) {
    /** Per-master OTF (CFF-outline) binaries */
    OTF("otf"),
    /** Per-master TTF (TrueType-outline) binaries */
    TTF("ttf"),
    /** Per-master OTF binaries with CFF2 outlines */
    OTF_CFF2("otf-cff2"),
    /** A TrueType variable font */
    VARIABLE("variable"),
    /** A variable font with CFF2 outlines */
    VARIABLE_CFF2("variable-cff2"),
    /** OTF binaries suitable for merging into a variable font */
    OTF_INTERPOLATABLE("otf-interpolatable"),
    /** TTF binaries suitable for merging into a variable font */
    TTF_INTERPOLATABLE("ttf-interpolatable"),
    /** Convert Glyphs sources to UFO */
    UFO("ufo"),

    // Web font formats (derived from base formats)
    /** WOFF compressed from OTF */
    WOFF_OTF(null, OTF, CompressionFormat.WOFF),
    /** WOFF compressed from TTF */
    WOFF_TTF(null, TTF, CompressionFormat.WOFF),
    /** WOFF2 compressed from OTF */
    WOFF2_OTF(null, OTF, CompressionFormat.WOFF2),
    /** WOFF2 compressed from TTF */
    WOFF2_TTF(null, TTF, CompressionFormat.WOFF2),
    /** WOFF compressed from variable TTF */
    WOFF_VARIABLE(null, VARIABLE, CompressionFormat.WOFF),
    /** WOFF2 compressed from variable TTF */
    WOFF2_VARIABLE(null, VARIABLE, CompressionFormat.WOFF2),
    /** WOFF compressed from variable CFF2 */
    WOFF_VARIABLE_CFF2(null, VARIABLE_CFF2, CompressionFormat.WOFF),
    /** WOFF2 compressed from variable CFF2 */
    WOFF2_VARIABLE_CFF2(null, VARIABLE_CFF2, CompressionFormat.WOFF2),
    ;

    /** Whether fontmake builds this format itself */
    val isNative: Boolean get() = flag != null

    /** Whether this is a web font format */
    val isWebFormat: Boolean get() = compression != null

    /** Whether this format needs a multi-master source */
    internal val requiresMasters: Boolean
        get() = this == VARIABLE || this == VARIABLE_CFF2 || this == OTF_INTERPOLATABLE || this == TTF_INTERPOLATABLE

    internal val isVariable: Boolean get() = this == VARIABLE || this == VARIABLE_CFF2

    internal val fileExtension: String?
        get() = when (this) {
            OTF, OTF_CFF2, OTF_INTERPOLATABLE, VARIABLE_CFF2 -> "otf"
            TTF, TTF_INTERPOLATABLE, VARIABLE -> "ttf"
            UFO -> "ufo"
            else -> null
        }
}

/**
 * Web font compression format.
 */
enum class CompressionFormat(val extension: String) {
    /** WOFF (Web Open Font Format 1.0) - zlib compressed */
    WOFF("woff"),
    /** WOFF2 (Web Open Font Format 2.0) - Brotli compressed, smaller */
    WOFF2("woff2"),
}

/**
 * Outline/build options, applied to every requested format.
 */
data class OutlineOptions(
    /** null = fontmake default (remove for static fonts). */
    val removeOverlaps: Boolean? = null,
    /** Flatten nested components. */
    val flattenComponents: Boolean = false,
    /** Autohint static TrueType (ttfautohint) and CFF/CFF2 (otfautohint) outputs. null = fontmake default. */
    val autohint: Boolean? = null,
    /** Extra fontmake arguments, passed verbatim. */
    val extraArgs: List<String> = emptyList(),
    /** Subroutinize CFF/CFF2 outputs. null = fontmake default (on). */
    val subroutinize: Boolean? = null,
    /**
     * Set the TrueType overlap flags on every glyph. Apple rasterizers need them to render
     * overlapping contours, so use this with `removeOverlaps = false` and for variable fonts.
     */
    val overlapFlags: Boolean = false,
    /** Rename glyphs to production names. null = fontmake default (on, unless the source says otherwise). */
    val productionNames: Boolean? = null,
)

/**
 * Top-level compilation options.
 */
data class CompileOptions(
    val formats: Set<OutputFormat> = setOf(OutputFormat.OTF, OutputFormat.TTF),
    val outline: OutlineOptions = OutlineOptions(),
    /** Build static instances from a multi-master source, instead of one font per master. */
    val interpolateInstances: Boolean = false,
    /**
     * Where compiled files go, replacing existing ones, once the whole compilation succeeds.
     * null = fontmake's default folders (`master_otf/`, ...) next to the source.
     */
    val outputDir: String? = null,
    /** Time limit for the whole compilation, after which fontmake is killed. */
    val timeout: Duration? = null,
)

/**
 * A compiled font file.
 */
data class CompiledFont(
    /** Full path to the compiled font file */
    val path: String,
    /** Font filename (e.g., "MyFont-Bold.otf") */
    val name: String,
)

/** Why a compilation failed, e.g. to tell a broken source from a broken installation. */
enum class ErrorKind {
    /** The source file does not exist. */
    SOURCE_NOT_FOUND,
    /** E.g. variable output from a single UFO. */
    INVALID_OPTIONS,
    /** The bundled binary could not start: an installation problem, not a font problem. */
    LAUNCH_FAILED,
    /** E.g. feature syntax errors, missing glyphs, incompatible masters. */
    SOURCE_ERROR,
    TIMEOUT,
    INTERNAL,
}

/** A located problem from fontmake's output, e.g. a feature file syntax error. */
data class Diagnostic(
    val message: String,
    /** As reported by fontmake; may be relative to the source's directory. */
    val file: String? = null,
    /** 1-based. */
    val line: Int? = null,
    /** 1-based. */
    val column: Int? = null,
)

/**
 * Result of font compilation.
 */
sealed class CompilationResult {
    /** Successful compilation */
    data class Success(
        /** List of compiled font files */
        val fonts: List<CompiledFont>,
        /** Standard output from fontmake */
        val output: String,
    ) : CompilationResult()

    /** Failed compilation */
    data class Error(
        /** Single-line message for the user */
        val message: String,
        /** fontmake's exit code, or -1 if it didn't fail */
        val exitCode: Int,
        /** Full output (stdout + stderr) */
        val output: String,
        val kind: ErrorKind = ErrorKind.INTERNAL,
        val diagnostics: List<Diagnostic> = emptyList(),
    ) : CompilationResult()
}
