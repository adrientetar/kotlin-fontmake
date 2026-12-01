package io.github.adrientetar.fontmake

import java.io.File
import java.nio.ByteBuffer

/**
 * Copies the sources in `src/test/resources/fonts`: a tiny KFTest family whose "A" is two
 * overlapping rectangles, with Regular and Bold UFO masters and a designspace adding a Medium instance.
 */
internal object TestFonts {
    fun ufo(dir: File, features: String? = null): File {
        copySources(dir)
        val ufo = File(dir, "KFTest-Regular.ufo")
        features?.let { File(ufo, "features.fea").writeText(it) }
        return ufo
    }

    fun designspace(dir: File): File {
        copySources(dir)
        return File(dir, "KFTest.designspace")
    }

    private fun copySources(dir: File) {
        File(TestFonts::class.java.getResource("/fonts")!!.toURI()).copyRecursively(dir)
    }
}

/** Just enough sfnt parsing to assert on compiled fonts without a Python dependency. */
internal class Sfnt(file: File) {
    private val data = ByteBuffer.wrap(file.readBytes())

    val tables: Map<String, Pair<Int, Int>> = buildMap {
        val numTables = data.getShort(4).toInt() and 0xFFFF
        for (i in 0 until numTables) {
            val record = 12 + i * 16
            val tag = String(ByteArray(4) { data.get(record + it) }, Charsets.US_ASCII)
            put(tag, data.getInt(record + 8) to data.getInt(record + 12))
        }
    }

    fun table(tag: String): ByteArray {
        val (offset, length) = tables.getValue(tag)
        return data.array().copyOfRange(offset, offset + length)
    }

    /** For each simple glyph with contours, whether OVERLAP_SIMPLE is set on its first point. */
    fun simpleGlyphOverlapFlags(): List<Boolean> {
        val (headOffset, _) = tables.getValue("head")
        val longLoca = data.getShort(headOffset + 50).toInt() != 0
        val (maxpOffset, _) = tables.getValue("maxp")
        val numGlyphs = data.getShort(maxpOffset + 4).toInt() and 0xFFFF
        val (locaOffset, _) = tables.getValue("loca")
        val (glyfOffset, _) = tables.getValue("glyf")

        fun loca(i: Int) = if (longLoca) data.getInt(locaOffset + i * 4) else (data.getShort(locaOffset + i * 2).toInt() and 0xFFFF) * 2

        return (0 until numGlyphs).mapNotNull { gid ->
            val start = loca(gid)
            if (loca(gid + 1) == start) return@mapNotNull null
            val glyph = glyfOffset + start
            val numberOfContours = data.getShort(glyph).toInt()
            if (numberOfContours <= 0) return@mapNotNull null
            val instructionLengthOffset = glyph + 10 + numberOfContours * 2
            val instructionLength = data.getShort(instructionLengthOffset).toInt() and 0xFFFF
            val firstFlag = data.get(instructionLengthOffset + 2 + instructionLength).toInt()
            firstFlag and 0x40 != 0
        }
    }
}
