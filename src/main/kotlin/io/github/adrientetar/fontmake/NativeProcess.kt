package io.github.adrientetar.fontmake

import java.io.File
import java.io.IOException
import java.io.StringWriter
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.TimeMark

internal data class NativeRun(
    val exitCode: Int,
    val output: String,
    val timedOut: Boolean,
)

internal object NativeProcess {
    private const val TERMINATE_GRACE_SECONDS = 5L

    /**
     * Run [command], capturing stdout and stderr. The process tree is killed on interruption
     * or timeout. Each run gets its own TMPDIR, deleted afterwards, so the onefile binary's
     * unpacked payload and scratch files don't outlive a killed process.
     */
    fun run(command: List<String>, workingDir: File?, deadline: TimeMark?): NativeRun {
        if (Thread.interrupted()) throw InterruptedException()

        val tempDir = Files.createTempDirectory("kotlin-fontmake-run").toFile()
        try {
            val builder = ProcessBuilder(command).redirectErrorStream(true)
            workingDir?.let { builder.directory(it) }
            builder.environment().apply {
                val tmp = tempDir.absolutePath
                put("TMPDIR", tmp)
                put("TMP", tmp)
                put("TEMP", tmp)
                // Otherwise Windows uses the locale's code page.
                put("PYTHONIOENCODING", "utf-8")
            }

            val process = builder.start()
            // Thread-safe, and keeps partial output if the process is killed.
            val output = StringWriter()
            val reader = thread(isDaemon = true, name = "fontmake-output") {
                try {
                    process.inputStream.reader(Charsets.UTF_8).use { it.copyTo(output) }
                } catch (_: IOException) {
                    // Stream closed because the process was killed.
                }
            }

            val finished = try {
                if (deadline == null) {
                    process.waitFor()
                    true
                } else {
                    process.waitFor((-deadline.elapsedNow()).inWholeNanoseconds, TimeUnit.NANOSECONDS)
                }
            } catch (e: InterruptedException) {
                killTree(process)
                reader.join(TimeUnit.SECONDS.toMillis(1))
                throw e
            }

            if (!finished) {
                killTree(process)
                reader.join(TimeUnit.SECONDS.toMillis(1))
                return NativeRun(exitCode = -1, output = output.toString(), timedOut = true)
            }

            // A leftover grandchild could keep the pipe open; don't wait on it forever.
            reader.join(TimeUnit.SECONDS.toMillis(TERMINATE_GRACE_SECONDS))
            return NativeRun(exitCode = process.exitValue(), output = output.toString(), timedOut = false)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    /** Ask politely first, so the onefile bootstrap can stop its child, then force. */
    private fun killTree(process: Process) {
        val descendants = try {
            process.descendants().toList()
        } catch (_: Exception) {
            emptyList()
        }
        try {
            process.destroy()
            descendants.forEach { it.destroy() }
            process.waitFor(TERMINATE_GRACE_SECONDS, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            descendants.forEach { if (it.isAlive) it.destroyForcibly() }
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
