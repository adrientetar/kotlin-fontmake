package io.github.adrientetar.fontmake

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CompletableFuture

class FontmakeTest {

    @Test
    fun `compile returns error for non-existent file`() {
        val result = FontMake.compile("/non/existent/path.glyphs")

        assertThat(result).isInstanceOf(CompilationResult.Error::class.java)
        val error = result as CompilationResult.Error
        assertThat(error.message).contains("not found")
        assertThat(error.kind).isEqualTo(ErrorKind.SOURCE_NOT_FOUND)
    }

    @Test
    fun `compile rejects unsupported source types`(@TempDir dir: File) {
        val source = File(dir, "font.txt").apply { writeText("") }

        val error = FontMake.compile(source.path) as CompilationResult.Error

        assertThat(error.kind).isEqualTo(ErrorKind.INVALID_OPTIONS)
    }

    @Test
    fun `compile rejects variable output from a single UFO`(@TempDir dir: File) {
        val ufo = File(dir, "Font.ufo").apply { mkdirs() }

        val error = FontMake.compile(
            ufo.path,
            CompileOptions(formats = setOf(OutputFormat.WOFF2_VARIABLE)),
        ) as CompilationResult.Error

        assertThat(error.kind).isEqualTo(ErrorKind.INVALID_OPTIONS)
        assertThat(error.message).contains("designspace")
    }

    @Test
    fun `a full family export is split into runs fontmake accepts`() {
        // See Build.planRuns for why each split is needed.
        val runs = Build.planRuns(
            setOf(
                OutputFormat.VARIABLE,
                OutputFormat.VARIABLE_CFF2,
                OutputFormat.WOFF2_VARIABLE,
                OutputFormat.OTF,
                OutputFormat.OTF_CFF2,
                OutputFormat.TTF,
                OutputFormat.WOFF2_TTF,
            ),
            interpolateInstances = true,
        )

        assertThat(runs).containsExactly(
            Build.FontmakeRun(listOf(OutputFormat.VARIABLE), interpolateInstances = false),
            Build.FontmakeRun(listOf(OutputFormat.VARIABLE_CFF2), interpolateInstances = false),
            Build.FontmakeRun(listOf(OutputFormat.OTF, OutputFormat.TTF), interpolateInstances = true),
            Build.FontmakeRun(listOf(OutputFormat.OTF_CFF2), interpolateInstances = true),
        )
    }

    @Test
    fun `default export options leave fontmake's defaults alone`() {
        val run = Build.FontmakeRun(listOf(OutputFormat.OTF), interpolateInstances = false)

        val args = Build.fontmakeArguments("Font.ufo", run, OutlineOptions(), outputDir = null)

        assertThat(args).containsExactly("Font.ufo", "-o", "otf").inOrder()
    }

    @Test
    fun `export options are passed to fontmake whether turned on or off`() {
        val run = Build.FontmakeRun(listOf(OutputFormat.OTF), interpolateInstances = false)

        val on = Build.fontmakeArguments(
            "Font.ufo",
            run,
            OutlineOptions(flattenComponents = true, autohint = true, subroutinize = true, productionNames = true),
            outputDir = "/tmp/out",
        )
        val off = Build.fontmakeArguments(
            "Font.ufo",
            run,
            OutlineOptions(removeOverlaps = false, autohint = false, subroutinize = false, productionNames = false),
            outputDir = null,
        )

        assertThat(on).containsAtLeast("--output-dir", "/tmp/out").inOrder()
        assertThat(on).containsAtLeast("-f", "--autohint", "--production-names")
        assertThat(on).containsAtLeast("--optimize-cff", "2").inOrder()
        assertThat(off).containsAtLeast("--keep-overlaps", "--no-autohint", "--no-production-names")
        assertThat(off).containsAtLeast("--optimize-cff", "1").inOrder()
    }

    @Test
    fun `concurrent extractions share one cached copy`(@TempDir dir: File) {
        val resource = File(dir, "binary").apply { writeBytes(ByteArray(4 shl 20) { it.toByte() }) }
        val target = File(dir, "cache/fontmake").toPath()

        val paths = (1..8).map {
            CompletableFuture.supplyAsync { NativeBinary.extractOnce(resource.toURI().toURL(), target) }
        }.map { it.join() }

        assertThat(paths.toSet()).containsExactly(target)
        assertThat(target.toFile().readBytes()).isEqualTo(resource.readBytes())
        assertThat(target.parent.toFile().list()).asList().containsExactly("fontmake")

        val modified = target.toFile().lastModified()
        NativeBinary.extractOnce(resource.toURI().toURL(), target)
        assertThat(target.toFile().lastModified()).isEqualTo(modified)
    }
}
