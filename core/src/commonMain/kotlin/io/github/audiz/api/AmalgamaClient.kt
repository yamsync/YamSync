package io.github.audiz.api

import io.github.audiz.core.CoreLogger
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Клиент для загрузки текстов и литературных переводов песен с Amalgama (amalgama-lab.com).
 * Декодирование windows-1251 реализовано в чистом KMP без привязки к JVM.
 */
class AmalgamaClient(
    private val context: ApiSessionContext,
) {
    private val client get() = context.client

    suspend fun fetchTranslationPairs(
        artist: String,
        title: String,
    ): List<Pair<String, String>>? {
        val urls = buildCandidateUrls(artist, title)
        if (urls.isEmpty()) return null

        for (url in urls) {
            val pairs = withTimeoutOrNull(AMALGAMA_TIMEOUT_MS) {
                fetchAndParseUrl(url)
            }
            if (!pairs.isNullOrEmpty()) return pairs
        }
        return null
    }

    private suspend fun fetchAndParseUrl(url: String): List<Pair<String, String>>? {
        return try {
            val response: HttpResponse = client.get(url) {
                header(HttpHeaders.UserAgent, BROWSER_USER_AGENT)
            }
            if (response.status != HttpStatusCode.OK) return null
            val bytes = response.readRawBytes()
            val html = decodeWindows1251(bytes)
            val pairs = parseAmalgamaHtml(html)
            pairs.takeIf { it.isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.d("AmalgamaClient", "Ошибка загрузки $url: ${e.message}")
            null
        }
    }

    companion object {
        private const val AMALGAMA_TIMEOUT_MS = 4_000L
        private const val BROWSER_USER_AGENT = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36"

        private val LINE_DIV_REGEX = Regex(
            """<div\s+class="(original|translate)"[^>]*>(.*?)</div>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
        private val NUMERIC_ENTITY_REGEX = Regex("""&#(\d+);""")
        private val MULTI_SPACE_REGEX = Regex("""\s+""")
        private val NON_ALNUM_REGEX = Regex("""[^a-z0-9]+""")

        fun buildCandidateUrls(artist: String, title: String): List<String> {
            val primaryArtist = artist
                .substringBefore(",")
                .substringBefore(" feat.")
                .substringBefore(" ft.")
                .trim()
            val cleanTitle = title
                .substringBefore("(")
                .substringBefore("[")
                .trim()
                .ifBlank { title.trim() }

            val titleSlug = toSlug(cleanTitle)
            if (titleSlug.isEmpty()) return emptyList()

            val artistVariants = buildList {
                val fullSlug = toSlug(primaryArtist)
                if (fullSlug.isNotEmpty()) add(fullSlug)
                val withoutThe = primaryArtist.lowercase().removePrefix("the ").trim()
                val withoutTheSlug = toSlug(withoutThe)
                if (withoutTheSlug.isNotEmpty() && withoutTheSlug != fullSlug) {
                    add(withoutTheSlug)
                }
            }

            return artistVariants.mapNotNull { artistSlug ->
                val firstChar = artistSlug.firstOrNull() ?: return@mapNotNull null
                val bucket = if (firstChar in 'a'..'z') firstChar.toString() else "0"
                "https://www.amalgama-lab.com/songs/$bucket/$artistSlug/$titleSlug.html"
            }.distinct()
        }

        internal fun toSlug(input: String): String {
            val lower = input.lowercase()
                .replace("'", "")
                .replace("’", "")
                .replace("&", " and ")
            return NON_ALNUM_REGEX.replace(lower, "_").trim('_')
        }

        fun parseAmalgamaHtml(html: String): List<Pair<String, String>> {
            val pairs = mutableListOf<Pair<String, String>>()
            var pendingOriginal: String? = null

            for (match in LINE_DIV_REGEX.findAll(html)) {
                val kind = match.groupValues[1].lowercase()
                val text = cleanHtmlText(match.groupValues[2])
                if (kind == "original") {
                    if (pendingOriginal != null) {
                        pairs.add(pendingOriginal to "")
                    }
                    pendingOriginal = text
                } else if (kind == "translate") {
                    val orig = pendingOriginal
                    if (orig != null) {
                        if (orig.isNotBlank() || text.isNotBlank()) {
                            pairs.add(orig to text)
                        }
                        pendingOriginal = null
                    }
                }
            }
            if (!pendingOriginal.isNullOrBlank()) {
                pairs.add(pendingOriginal to "")
            }
            return pairs
        }

        fun normalizeLineForMatch(line: String): String {
            val sb = StringBuilder(line.length)
            var lastWasSpace = true
            for (ch in line.lowercase()) {
                if (ch.isLetterOrDigit()) {
                    sb.append(ch)
                    lastWasSpace = false
                } else if (!lastWasSpace) {
                    sb.append(' ')
                    lastWasSpace = true
                }
            }
            return sb.toString().trim()
        }

        private fun cleanHtmlText(raw: String): String {
            val withoutTags = HTML_TAG_REGEX.replace(raw, " ")
            val decoded = withoutTags
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&laquo;", "«")
                .replace("&raquo;", "»")
                .replace("&mdash;", "—")
                .replace("&ndash;", "–")
                .replace("&hellip;", "…")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
            val withNumeric = NUMERIC_ENTITY_REGEX.replace(decoded) { m ->
                val code = m.groupValues[1].toIntOrNull()
                if (code != null && code in 32..0xFFFF) code.toChar().toString() else ""
            }
            return MULTI_SPACE_REGEX.replace(withNumeric, " ").trim()
        }

        /**
         * Таблица Windows-1251 для байтов 0x80..0xFF (чистый KMP).
         */
        private val CP1251_HIGH = charArrayOf(
            '\u0402', '\u0403', '\u201A', '\u0453', '\u201E', '\u2026', '\u2020', '\u2021',
            '\u20AC', '\u2030', '\u0409', '\u2039', '\u040A', '\u040C', '\u040B', '\u040F',
            '\u0452', '\u2018', '\u2019', '\u201C', '\u201D', '\u2022', '\u2013', '\u2014',
            '\u0020', '\u2122', '\u0459', '\u203A', '\u045A', '\u045C', '\u045B', '\u045F',
            '\u00A0', '\u040E', '\u045E', '\u0408', '\u00A4', '\u0490', '\u00A6', '\u00A7',
            '\u0401', '\u00A9', '\u0404', '\u00AB', '\u00AC', '\u00AD', '\u00AE', '\u0407',
            '\u00B0', '\u00B1', '\u0406', '\u0456', '\u0491', '\u00B5', '\u00B6', '\u00B7',
            '\u0451', '\u2116', '\u0454', '\u00BB', '\u0458', '\u0405', '\u0455', '\u0457',
            // 0xC0..0xDF: А..Я
            'А', 'Б', 'В', 'Г', 'Д', 'Е', 'Ж', 'З', 'И', 'Й', 'К', 'Л', 'М', 'Н', 'О', 'П',
            'Р', 'С', 'Т', 'У', 'Ф', 'Х', 'Ц', 'Ч', 'Ш', 'Щ', 'Ъ', 'Ы', 'Ь', 'Э', 'Ю', 'Я',
            // 0xE0..0xFF: а..я
            'а', 'б', 'в', 'г', 'д', 'е', 'ж', 'з', 'и', 'й', 'к', 'л', 'м', 'н', 'о', 'п',
            'р', 'с', 'т', 'у', 'ф', 'х', 'ц', 'ч', 'ш', 'щ', 'ъ', 'ы', 'ь', 'э', 'ю', 'я',
        )

        fun decodeWindows1251(bytes: ByteArray): String {
            val chars = CharArray(bytes.size)
            for (i in bytes.indices) {
                val b = bytes[i].toInt() and 0xFF
                chars[i] = if (b < 0x80) b.toChar() else CP1251_HIGH[b - 0x80]
            }
            return chars.concatToString()
        }
    }
}
