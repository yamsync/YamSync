package io.github.audiz.models

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LrcParserTest {
    @Test
    fun parsesTimestampsMultiTagsAndOffset() {
        val raw = """
            [ar:Test Artist]
            [ti:Test Song]
            [offset:500]
            [00:10.50] First line
            [00:20.250][01:05.00] Chorus line
            [00:15.0] Second line
        """.trimIndent()

        val lines = LrcParser.parse(raw)
        assertEquals(4, lines.size)
        assertEquals(LyricLine(10_000L, "First line"), lines[0])
        assertEquals(LyricLine(14_500L, "Second line"), lines[1])
        assertEquals(LyricLine(19_750L, "Chorus line"), lines[2])
        assertEquals(LyricLine(64_500L, "Chorus line"), lines[3])
    }

    @Test
    fun returnsEmptyForPlainTextWithoutTimestamps() {
        val raw = "Just a normal song\nWith multiple lines"
        assertTrue(LrcParser.parse(raw).isEmpty())
    }

    @Test
    fun findsActiveLineWithBinarySearch() {
        val lines = listOf(
            LyricLine(5_000L, "One"),
            LyricLine(10_000L, "Two"),
            LyricLine(15_000L, "Three"),
        )
        assertEquals(-1, LrcParser.findActiveLineIndex(lines, 0L))
        assertEquals(-1, LrcParser.findActiveLineIndex(lines, 4_999L))
        assertEquals(0, LrcParser.findActiveLineIndex(lines, 5_000L))
        assertEquals(0, LrcParser.findActiveLineIndex(lines, 9_999L))
        assertEquals(1, LrcParser.findActiveLineIndex(lines, 10_000L))
        assertEquals(2, LrcParser.findActiveLineIndex(lines, 25_000L))
    }
}
