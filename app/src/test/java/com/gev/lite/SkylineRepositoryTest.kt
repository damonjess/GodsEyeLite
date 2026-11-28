package com.gev.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SkylineRepositoryTest {

    private val repository = SkylineRepository(
        cacheFile = File(
            System.getProperty("java.io.tmpdir"),
            "skyline-test-${System.nanoTime()}.json",
        ),
    )

    @Test
    fun parsesCardsWithTitlesPostersAndPagePaths() {
        val html = """
            <div class="cam"><span class="thumb"><img src="https://cdn.skylinewebcams.com/live395.jpg" loading="lazy" width="450" height="264" alt="Milan Cathedral"></span><div class="cam-body"><a class="cam-title" href="/en/webcam/italia/lombardia/milano/duomo-milano.html">Milan Cathedral</a><div class="meta">View of the Duomo</div></div></div>
            <div class="cam"><span class="thumb"><img src="https://cdn.skylinewebcams.com/live538.jpg" loading="lazy" width="450" height="264" alt="New York"></span><div class="cam-body"><a class="cam-title" href="/en/webcam/united-states/new-york/new-york/times-square.html">New York - Times Square</a></div></div>
            <div class="cam"><span class="thumb"><img src="https://example.com/not-a-skyline.jpg"></span><div class="cam-body"><a class="cam-title" href="/en/webcam/italia/lombardia/milano/ignored.html">Ignored</a></div></div>
        """.trimIndent()

        val cards = repository.parseCards(html)

        assertEquals(2, cards.size)
        assertEquals("skyline:italia/lombardia/milano/duomo-milano", cards[0].id)
        assertEquals("Milan Cathedral", cards[0].name)
        assertEquals(
            "https://www.skylinewebcams.com/en/webcam/italia/lombardia/milano/duomo-milano.html",
            cards[0].pageUrl,
        )
        assertEquals("https://cdn.skylinewebcams.com/live395.jpg", cards[0].imageUrl)
        assertEquals("europe", cards[0].region)
        assertEquals("new-york", cards[1].city)
        assertEquals("na", cards[1].region)
    }

    @Test
    fun rewritesTheAntiScraperStreamToTheRealHlsEndpoint() {
        val rewritten = repository.rewriteSource("livee.m3u8?a=abc123")

        assertEquals("https://hd-auth.skylinewebcams.com/live.m3u8?a=abc123", rewritten)
        assertTrue(rewritten?.contains("livee") == false)
    }

    @Test
    fun keepsAlreadyCorrectLiveUrlAndRejectsMissingTokens() {
        assertEquals(
            "https://hd-auth.skylinewebcams.com/live.m3u8?a=token-42",
            repository.rewriteSource("live.m3u8?a=token-42"),
        )
        assertNull(repository.rewriteSource("livee.m3u8"))
        assertNull(repository.rewriteSource("source: \"not a stream\""))
    }
}
