package io.github.adrientetar.fontmake

/** Turns a failed fontmake run's output into a [CompilationResult.Error]. */
internal object Diagnostics {
    private const val MAX_MESSAGE_LENGTH = 500

    /** Signs that the binary itself could not start. */
    private val launchFailurePatterns = listOf(
        Regex("""dyld(\[\d+])?: .*"""),
        Regex(""".*Library not loaded.*"""),
        Regex(""".*error while loading shared libraries.*"""),
        Regex(""".*cannot execute binary file.*"""),
        Regex(""".*Exec format error.*"""),
        Regex(""".*bad CPU type in executable.*"""),
    )

    private val fontmakeErrorLine = Regex("""^fontmake: Error: (.*)$""", RegexOption.MULTILINE)

    // "<file>.fea:<line>:<column>: <message>"
    private val feaLocation = Regex("""(<features>|(?:[A-Za-z]:)?[^\s:'"(][^:\n'"(]*?\.fea):(\d+):(\d+): ?([^\n]+)""")

    // " <glyph> (first found at <file>:<line>:<column>)"
    private val missingGlyph = Regex("""^\s*(\S+) \(first found at ((?:[A-Za-z]:)?[^:\n]+):(\d+):(\d+)\)\s*$""", RegexOption.MULTILINE)

    fun failure(exitCode: Int, output: String): CompilationResult.Error {
        val lines = output.lines()

        launchFailurePatterns.firstNotNullOfOrNull { pattern -> lines.firstOrNull { pattern.matches(it.trim()) } }?.let {
            return error(
                ErrorKind.LAUNCH_FAILED,
                "The bundled fontmake binary could not start: ${it.trim()}",
                exitCode,
                output,
            )
        }

        val diagnostics = parseDiagnostics(output)

        fontmakeErrorLine.find(output)?.let { match ->
            val text = match.groupValues[1]
            val missingNames = missingGlyph.findAll(output).map { it.groupValues[1] }.toList()
            val message = if (text.trimEnd().endsWith(":") && missingNames.isNotEmpty()) {
                "$text ${missingNames.joinToString(", ")}"
            } else {
                text
            }
            return error(ErrorKind.SOURCE_ERROR, message, exitCode, output, diagnostics)
        }

        // E.g. an uncaught Python exception, whose last line is "SomeError: message".
        val last = lines.lastOrNull { it.isNotBlank() }?.trim()
        val message = if (last != null) "fontmake exited with code $exitCode: $last" else "fontmake exited with code $exitCode"
        return error(
            if (diagnostics.isNotEmpty()) ErrorKind.SOURCE_ERROR else ErrorKind.INTERNAL,
            message,
            exitCode,
            output,
            diagnostics,
        )
    }

    fun parseDiagnostics(output: String): List<Diagnostic> {
        val missing = missingGlyph.findAll(output).map { m ->
            Diagnostic(
                message = "Glyph '${m.groupValues[1]}' is referenced in features but missing from the font",
                file = m.groupValues[2].trim(),
                line = m.groupValues[3].toInt(),
                column = m.groupValues[4].toInt(),
            )
        }.toList()

        val located = output.lines()
            .filterNot { missingGlyph.matches(it) }
            .mapNotNull { line -> feaLocation.find(line) }
            .map { m ->
                Diagnostic(
                    message = m.groupValues[4].trim(),
                    file = m.groupValues[1],
                    line = m.groupValues[2].toInt(),
                    column = m.groupValues[3].toInt(),
                )
            }

        return (located + missing).distinct()
    }

    private fun error(
        kind: ErrorKind,
        message: String,
        exitCode: Int,
        output: String,
        diagnostics: List<Diagnostic> = emptyList(),
    ) = CompilationResult.Error(
        message = message.let { if (it.length > MAX_MESSAGE_LENGTH) it.take(MAX_MESSAGE_LENGTH) + "…" else it },
        exitCode = exitCode,
        output = output,
        kind = kind,
        diagnostics = diagnostics,
    )
}
