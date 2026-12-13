package io.github.youtubeextractor

import io.github.youtubeextractor.innertube.YouTubePlayerJsResolver
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

class YouTubePlayerJsResolverTest {

    @Test
    fun extractsNestedYtcfgJsonAndBuildsPlayerUrls() {
        val html = """
            <html><script>
            ytcfg.set({"INNERTUBE_API_KEY":"abc123","PLAYER_JS_URL":"/s/player/9a8b7c6d/tv-player-ias.vflset/tv-player-ias.js","NESTED":{"text":"brace } inside \"string\""}});
            </script></html>
        """.trimIndent()

        val extracted = YouTubePlayerJsResolver.extractYtcfgJson(html)!!
        val obj = Json.parseToJsonElement(extracted).jsonObject
        val rawPath = YouTubePlayerJsResolver.extractRawPlayerPath(obj)
        assertEquals("/s/player/9a8b7c6d/tv-player-ias.vflset/tv-player-ias.js", rawPath)

        assertEquals(
            "https://www.youtube.com/s/player/9a8b7c6d/tv-player-ias.vflset/tv-player-ias.js",
            YouTubePlayerJsResolver.constructPlayerUrl(rawPath!!, forceStsSuffix = null),
        )
        assertEquals(
            "https://www.youtube.com/s/player/9a8b7c6d/player_ias_tcl.vflset/en_US/base.js",
            YouTubePlayerJsResolver.constructPlayerUrl(rawPath, forceStsSuffix = "001"),
        )
        assertEquals(20456, YouTubePlayerJsResolver.extractStsFromPlayerCode("foo={signatureTimestamp:20456,bar:1};"))
        assertEquals(75013312, YouTubePlayerJsResolver.extractStsFromPlayerCode("sts: 75013312"))
    }
}
