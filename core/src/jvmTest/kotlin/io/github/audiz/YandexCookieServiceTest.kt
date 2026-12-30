package io.github.audiz

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class YandexCookieServiceTest {

    @Test
    fun extractsTokenFromRedirectUrl() {
        val url = "https://music.yandex.ru/#access_token=y0_AgAAAAB1234567890abcdef&token_type=bearer&expires_in=31536000"
        assertEquals(
            "y0_AgAAAAB1234567890abcdef",
            YandexCookieService.extractValidatedAccessToken(url),
        )
    }

    @Test
    fun extractsTokenWithExplicitPrefixesAndQuotes() {
        assertEquals(
            "AQAAAAAB1234567890abcdef",
            YandexCookieService.extractValidatedAccessToken("\"OAuth AQAAAAAB1234567890abcdef\""),
        )
        assertEquals(
            "3:1700000000.5.0.1700000000000:abcDEF_123",
            YandexCookieService.extractValidatedAccessToken("Session_id=3:1700000000.5.0.1700000000000:abcDEF_123"),
        )
    }

    @Test
    fun rejectsUnrelatedClipboardContent() {
        assertNull(YandexCookieService.extractValidatedAccessToken(""))
        assertNull(YandexCookieService.extractValidatedAccessToken("short_token"))
        assertNull(YandexCookieService.extractValidatedAccessToken("Привет, это просто текст из буфера"))
        assertNull(YandexCookieService.extractValidatedAccessToken("https://oauth.yandex.ru/authorize?response_type=token"))
        assertNull(YandexCookieService.extractValidatedAccessToken("https://music.yandex.ru/track/12345"))
        assertNull(YandexCookieService.extractValidatedAccessToken("https://music.yandex.ru/#access_token="))
    }

    @Test
    fun masksAccessToken() {
        assertEquals("", YandexCookieService.maskAccessToken(""))
        assertEquals("••••", YandexCookieService.maskAccessToken("1234567890"))
        assertEquals("y0_AgA••••••cdef", YandexCookieService.maskAccessToken("y0_AgAAAAB1234567890abcdef"))
    }
}
