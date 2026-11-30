package io.github.adrientetar.fontmake

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Maps fontmake output to errors. Source-error and argparse fixtures are verbatim fontmake 3.12.2 output;
 * launch failures can't be reproduced with a working binary, so they mirror what each OS loader prints.
 */
class DiagnosticsTest {

    @Test
    fun `feature syntax error is a source error with location`() {
        val output = """
            INFO:ufo2ft:Building OpenType tables
            fontmake: Error: In 'Font-Regular.ufo': Compiling UFO failed: Font-Regular.ufo/features.fea:4:1: Expected '['
        """.trimIndent()

        val error = Diagnostics.failure(1, output)

        assertThat(error.kind).isEqualTo(ErrorKind.SOURCE_ERROR)
        assertThat(error.message).isEqualTo("In 'Font-Regular.ufo': Compiling UFO failed: Font-Regular.ufo/features.fea:4:1: Expected '['")
        assertThat(error.diagnostics).containsExactly(
            Diagnostic("Expected '['", "Font-Regular.ufo/features.fea", 4, 1),
        )
        assertThat(error.output).isEqualTo(output)
    }

    @Test
    fun `feature errors on Windows keep the drive letter in the path`() {
        val diagnostics = Diagnostics.parseDiagnostics(
            "fontmake: Error: In 'C:\\fonts\\A.ufo': Compiling UFO failed: C:\\fonts\\A.ufo\\features.fea:10:5: Unknown glyph class @foo",
        )

        assertThat(diagnostics).containsExactly(
            Diagnostic("Unknown glyph class @foo", "C:\\fonts\\A.ufo\\features.fea", 10, 5),
        )
    }

    @Test
    fun `missing glyph references are listed`() {
        val output = """
            fontmake: Error: In 'Font-Regular.ufo': Compiling UFO failed: The following glyph names are referenced but are missing from the glyph set:
             f_i (first found at Font-Regular.ufo/features.fea:2:14)
             f_l (first found at Font-Regular.ufo/features.fea:3:16)
        """.trimIndent()

        val error = Diagnostics.failure(1, output)

        assertThat(error.kind).isEqualTo(ErrorKind.SOURCE_ERROR)
        assertThat(error.message).endsWith("missing from the glyph set: f_i, f_l")
        assertThat(error.diagnostics.map { it.line }).containsExactly(2, 3).inOrder()
        assertThat(error.diagnostics[0].message).contains("'f_i'")
        assertThat(error.diagnostics[0].file).isEqualTo("Font-Regular.ufo/features.fea")
    }

    @Test
    fun `dyld failure is a launch failure`() {
        val output = """
            dyld[12345]: Library not loaded: @executable_path/Python
              Referenced from: <UUID> /tmp/kotlin-fontmake123/fontmake
              Reason: tried: '/tmp/kotlin-fontmake123/Python' (no such file)
        """.trimIndent()

        val error = Diagnostics.failure(134, output)

        assertThat(error.kind).isEqualTo(ErrorKind.LAUNCH_FAILED)
        assertThat(error.message).contains("Library not loaded: @executable_path/Python")
    }

    @Test
    fun `linux loader failure is a launch failure`() {
        val error = Diagnostics.failure(
            127,
            "/tmp/fontmake: error while loading shared libraries: libpython3.14.so.1.0: cannot open shared object file",
        )

        assertThat(error.kind).isEqualTo(ErrorKind.LAUNCH_FAILED)
    }

    @Test
    fun `uncaught exception reports the last line`() {
        val output = """
            Traceback (most recent call last):
              File "fontmake/__main__.py", line 1, in <module>
            KeyError: 'foo'
        """.trimIndent()

        val error = Diagnostics.failure(1, output)

        assertThat(error.kind).isEqualTo(ErrorKind.INTERNAL)
        assertThat(error.message).isEqualTo("fontmake exited with code 1: KeyError: 'foo'")
    }
}
