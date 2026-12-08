package io.github.audiz.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AmalgamaClientTest {
    @Test
    fun buildsExpectedAmalgamaUrlsIncludingThePrefixFallback() {
        val queenUrls = AmalgamaClient.buildCandidateUrls("Queen", "Bohemian Rhapsody (Remastered)")
        assertEquals(
            listOf("https://www.amalgama-lab.com/songs/q/queen/bohemian_rhapsody.html"),
            queenUrls,
        )

        val beatlesUrls = AmalgamaClient.buildCandidateUrls("The Beatles", "Yesterday")
        assertTrue("https://www.amalgama-lab.com/songs/t/the_beatles/yesterday.html" in beatlesUrls)
        assertTrue("https://www.amalgama-lab.com/songs/b/beatles/yesterday.html" in beatlesUrls)
    }

    @Test
    fun parsesOriginalAndTranslateDivPairs() {
        val html = """
            <div class="string_container">
                <div class="original">Is this the real life?</div>
                <div class="translate">Неужто это жизнь?</div>
            </div>
            <div class="string_container">
                <div class="original">I&#39;m just a poor boy &amp; nobody loves me</div>
                <div class="translate">Я просто бедный парень &mdash; и никто меня не любит</div>
            </div>
        """.trimIndent()

        val pairs = AmalgamaClient.parseAmalgamaHtml(html)
        assertEquals(2, pairs.size)
        assertEquals("Is this the real life?" to "Неужто это жизнь?", pairs[0])
        assertEquals("I'm just a poor boy & nobody loves me" to "Я просто бедный парень — и никто меня не любит", pairs[1])
    }

    @Test
    fun decodesWindows1251CyrillicBytes() {
        // "Привет" in CP1251: П=0xCF, р=0xF0, и=0xE8, в=0xE2, е=0xE5, т=0xF2
        val bytes = byteArrayOf(0xCF.toByte(), 0xF0.toByte(), 0xE8.toByte(), 0xE2.toByte(), 0xE5.toByte(), 0xF2.toByte())
        assertEquals("Привет", AmalgamaClient.decodeWindows1251(bytes))
    }

    @Test
    fun normalizesLinesForFuzzyMatch() {
        assertEquals(
            "is this the real life",
            AmalgamaClient.normalizeLineForMatch("Is this the real life?! "),
        )
    }
}
