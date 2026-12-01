package io.github.adrientetar.fontmake

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Runs the binary from the classifier JAR. Enabled whenever the JAR has one for this
 * platform: a packaged binary that can't run is a failure, not a skip.
 */
@EnabledIf("hasNativeBinary")
class NativeIntegrationTest {

    @Test
    fun `packaged binary runs`() {
        assertThat(FontMake.version()).matches("\\d+\\.\\d+\\.\\d+.*")
    }

    @Test
    fun `compiles an autohinted UFO to static and web formats`(@TempDir dir: File) {
        val ufo = TestFonts.ufo(dir)
        val out = File(dir, "out")
        val tempDirsBefore = runTempDirs()

        val result = FontMake.compile(
            ufo.path,
            CompileOptions(
                formats = setOf(OutputFormat.OTF, OutputFormat.TTF, OutputFormat.WOFF2_TTF),
                outline = OutlineOptions(autohint = true),
                outputDir = out.path,
            ),
        )

        val success = result.successOrFail()
        assertThat(success.fonts.map { it.name }).containsExactly("KFTest-Regular.otf", "KFTest-Regular.ttf", "KFTest-Regular.woff2")
        assertThat(success.output).contains("Autohinted: ")
        assertThat(Sfnt(File(out, "KFTest-Regular.otf")).tables).containsKey("CFF ")
        assertThat(Sfnt(File(out, "KFTest-Regular.ttf")).tables.keys).containsAtLeast("glyf", "fpgm")

        assertThat(runTempDirs() - tempDirsBefore).isEmpty()
    }

    @Test
    fun `compiles a designspace to variable fonts and interpolated instances`(@TempDir dir: File) {
        val designspace = TestFonts.designspace(dir)
        val out = File(dir, "out")

        val result = FontMake.compile(
            designspace.path,
            CompileOptions(
                formats = setOf(
                    OutputFormat.VARIABLE,
                    OutputFormat.VARIABLE_CFF2,
                    OutputFormat.OTF,
                    OutputFormat.WOFF2_VARIABLE,
                ),
                interpolateInstances = true,
                outputDir = out.path,
            ),
        )

        val fonts = result.successOrFail().fonts
        // Statics are OTF here, so the only TTF is the variable font.
        val ttfVariable = fonts.single { it.name.endsWith(".ttf") }
        val cff2Variable = fonts.single { it.name.endsWith(".otf") && "CFF2" in Sfnt(File(it.path)).tables }
        assertThat(Sfnt(File(ttfVariable.path)).tables).containsKey("fvar")
        assertThat(Sfnt(File(ttfVariable.path)).tables).containsKey("gvar")
        assertThat(Sfnt(File(cff2Variable.path)).tables).containsKey("fvar")

        val statics = fonts.filter { it.name.endsWith(".otf") && it != cff2Variable }
        assertThat(statics.map { it.name }).containsExactly("KFTest-Regular.otf", "KFTest-Medium.otf", "KFTest-Bold.otf")
        statics.forEach { assertThat(Sfnt(File(it.path)).tables).doesNotContainKey("fvar") }
        assertThat(fonts.filter { it.name.endsWith(".woff2") }).hasSize(1)
    }

    @Test
    fun `autohint hints CFF instances and CFF2 variable fonts`(@TempDir dir: File) {
        val designspace = TestFonts.designspace(dir)

        // No subroutinization on either side, so hints are the only possible difference.
        fun compile(autohint: Boolean) = FontMake.compile(
            designspace.path,
            CompileOptions(
                formats = setOf(OutputFormat.OTF, OutputFormat.VARIABLE_CFF2),
                interpolateInstances = true,
                outline = OutlineOptions(autohint = autohint, subroutinize = false),
                outputDir = File(dir, "out-$autohint").path,
            ),
        ).successOrFail().fonts.associate { font ->
            val sfnt = Sfnt(File(font.path))
            font.name to sfnt.table(if ("CFF2" in sfnt.tables) "CFF2" else "CFF ")
        }

        val hinted = compile(autohint = true)
        val unhinted = compile(autohint = false)
        assertThat(hinted.keys).hasSize(4)
        assertThat(hinted.keys).isEqualTo(unhinted.keys)
        hinted.forEach { (name, cff) -> assertWithMessage(name).that(cff).isNotEqualTo(unhinted.getValue(name)) }
    }

    @Test
    fun `without an output dir fonts go to fontmake's default folders next to the source`(@TempDir dir: File) {
        val ufo = TestFonts.ufo(dir)

        val font = FontMake.compile(ufo.path, CompileOptions(formats = setOf(OutputFormat.TTF))).successOrFail().fonts.single()

        assertThat(File(font.path)).isEqualTo(File(dir, "master_ttf/KFTest-Regular.ttf").absoluteFile)
        assertThat(File(font.path).exists()).isTrue()
    }

    @Test
    fun `feature syntax errors point at the feature file`(@TempDir dir: File) {
        val ufo = TestFonts.ufo(dir, features = "languagesystem DFLT dflt;\nfeature kern {\n  pos A A -50\n} kern;\n")

        val error = FontMake.compile(ufo.path, CompileOptions(formats = setOf(OutputFormat.OTF), outputDir = File(dir, "out").path))
            .errorOrFail()

        assertThat(error.kind).isEqualTo(ErrorKind.SOURCE_ERROR)
        val diagnostic = error.diagnostics.single()
        assertThat(diagnostic.file).endsWith("features.fea")
        // The missing ';' is reported either at the end of line 3 or at the next token.
        assertThat(diagnostic.line).isAnyOf(3, 4)
    }

    @Test
    fun `missing glyphs in features are reported`(@TempDir dir: File) {
        val ufo = TestFonts.ufo(dir, features = "feature liga {\n  sub A A by A_A;\n} liga;\n")

        val error = FontMake.compile(ufo.path, CompileOptions(formats = setOf(OutputFormat.TTF), outputDir = File(dir, "out").path))
            .errorOrFail()

        assertThat(error.kind).isEqualTo(ErrorKind.SOURCE_ERROR)
        assertThat(error.message).contains("A_A")
        assertThat(error.diagnostics.single().line).isEqualTo(2)
    }

    @Test
    fun `overlap flags are set on request`(@TempDir dir: File) {
        val ufo = TestFonts.ufo(dir)

        fun compile(overlapFlags: Boolean, subdir: String): Sfnt {
            val out = File(dir, subdir)
            val outline = OutlineOptions(removeOverlaps = false, overlapFlags = overlapFlags)
            val font = FontMake.compile(ufo.path, CompileOptions(setOf(OutputFormat.TTF), outline, outputDir = out.path))
                .successOrFail().fonts.single()
            return Sfnt(File(font.path))
        }

        assertThat(compile(overlapFlags = true, "flagged").simpleGlyphOverlapFlags()).doesNotContain(false)
        assertThat(compile(overlapFlags = false, "plain").simpleGlyphOverlapFlags()).doesNotContain(true)
    }

    @Test
    fun `cancelling the coroutine kills fontmake and cleans up`(@TempDir dir: File) = runBlocking {
        val designspace = TestFonts.designspace(dir)
        val runDirsBefore = runTempDirs()
        val processesBefore = childPids()

        val job = async(Dispatchers.Default) {
            runInterruptible(Dispatchers.IO) {
                FontMake.compile(
                    designspace.path,
                    CompileOptions(
                        formats = setOf(OutputFormat.VARIABLE, OutputFormat.OTF),
                        interpolateInstances = true,
                        outputDir = File(dir, "out").path,
                    ),
                )
            }
        }

        val children = awaitChildProcesses(processesBefore)
        job.cancelAndJoin()

        children.forEach { runCatching { it.onExit().get(10, java.util.concurrent.TimeUnit.SECONDS) } }
        assertThat(children.filter { it.isAlive }.map { it.describe() }).isEmpty()
        assertThat(runTempDirs() - runDirsBefore).isEmpty()
        assertThat(File(dir, "out").exists()).isFalse()
    }

    @Test
    fun `timeout kills fontmake`(@TempDir dir: File) {
        val designspace = TestFonts.designspace(dir)
        val processesBefore = childPids()

        val error = FontMake.compile(
            designspace.path,
            CompileOptions(formats = setOf(OutputFormat.VARIABLE), outputDir = File(dir, "out").path, timeout = 1.milliseconds),
        ).errorOrFail()

        assertThat(error.kind).isEqualTo(ErrorKind.TIMEOUT)
        assertThat(newChildren(processesBefore).filter { it.isAlive }.map { it.describe() }).isEmpty()
    }

    private fun awaitChildProcesses(before: Set<Long>): List<ProcessHandle> {
        val deadline = System.nanoTime() + 30.seconds.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            val children = newChildren(before)
            if (children.isNotEmpty()) {
                // Give the onefile bootstrap a moment to start its payload process too.
                Thread.sleep(300)
                return newChildren(before)
            }
            Thread.sleep(10)
        }
        error("fontmake never started")
    }

    private fun childPids() = ProcessHandle.current().descendants().map { it.pid() }.toList().toSet()

    private fun newChildren(before: Set<Long>) = ProcessHandle.current().descendants().filter { it.pid() !in before }.toList()

    private fun ProcessHandle.describe() = "${pid()} ${info().command().orElse("?")} alive=$isAlive"

    private fun runTempDirs(): Set<String> =
        File(System.getProperty("java.io.tmpdir")).listFiles { f -> f.name.startsWith("kotlin-fontmake-run") || f.name.startsWith("kotlin-fontmake-build") }
            ?.map { it.name }?.toSet().orEmpty()

    private fun CompilationResult.successOrFail(): CompilationResult.Success = when (this) {
        is CompilationResult.Success -> this
        is CompilationResult.Error -> throw AssertionError("Expected success, got $kind: $message\n$output")
    }

    private fun CompilationResult.errorOrFail(): CompilationResult.Error = when (this) {
        is CompilationResult.Error -> this
        is CompilationResult.Success -> throw AssertionError("Expected an error, got $fonts\n$output")
    }

    companion object {
        @JvmStatic
        fun hasNativeBinary(): Boolean {
            if (System.getProperty(FontMake.BINARY_PATH_PROPERTY) != null) return true
            val platform = NativeBinary.detectPlatform()
            val name = if (platform.startsWith("windows")) "fontmake.exe" else "fontmake"
            return FontMake::class.java.getResource("/natives/$platform/$name") != null
        }
    }
}
