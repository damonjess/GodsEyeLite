package com.gev.lite

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The catalog is shipped as an asset and never crawled on the phone, so parsing
 * is the whole safety net: a bad entry has to be dropped rather than pinned at
 * (0,0), and the site-relative paths have to come out absolute.
 */
class WebcamtaxiRepositoryTest {

    private val repo = WebcamtaxiRepository(null)

    private fun entry(
        id: String = "webcamtaxi:1",
        lat: Double = 51.5,
        lon: Double = -0.1,
        thumb: String = "/images/template/thumbs/x.jpg",
        kind: String = "yt",
        ref: String = "abcdefghijk",
    ): WebcamtaxiEntry = WebcamtaxiEntry(
        id = id,
        name = "Somewhere",
        lat = lat,
        lon = lon,
        country = "United Kingdom",
        region = "europe",
        pagePath = "/en/england/london/somewhere.html",
        thumbUrl = if (thumb.isEmpty()) "" else repo.absolute(thumb),
        videoKind = kind,
        videoRef = ref,
    )

    @Test
    fun parsesEntriesAndMakesPathsAbsolute() {
        val json = JSONObject()
            .put(
                "entries",
                org.json.JSONArray().put(
                    JSONObject()
                        .put("id", "webcamtaxi:22")
                        .put("name", "Tannenalm Live Cam")
                        .put("lat", 47.295972)
                        .put("lon", 11.907691)
                        .put("country", "Austria")
                        .put("region", "europe")
                        .put("page", "/en/austria/tyrol/tannenalm.html")
                        .put("thumb", "/images/template/thumbs/austria-strommerberg.jpg")
                        .put("kind", "yt")
                        .put("ref", "xXnLHHE2iyQ"),
                ),
            )
            .toString()

        val entries = repo.parse(json)
        assertEquals(1, entries.size)
        val entry = entries.single()
        assertEquals("webcamtaxi:22", entry.id)
        assertEquals("https://www.webcamtaxi.com/images/template/thumbs/austria-strommerberg.jpg", entry.thumbUrl)
        assertEquals(
            "https://www.webcamtaxi.com/en/austria/tyrol/tannenalm.html",
            repo.pageUrl(entry),
        )
    }

    @Test
    fun dropsCamerasThatCannotBePinned() {
        val arr = org.json.JSONArray()
        // No id.
        arr.put(JSONObject().put("lat", 10.0).put("lon", 10.0))
        // Parked on the null island: the directory does too.
        arr.put(JSONObject().put("id", "webcamtaxi:2").put("lat", 0.0).put("lon", 0.0))
        // Not a coordinate at all.
        arr.put(JSONObject().put("id", "webcamtaxi:3").put("lat", 91.0).put("lon", 0.0))
        arr.put(JSONObject().put("id", "webcamtaxi:4").put("lat", "north").put("lon", 10.0))
        // And one that is fine.
        arr.put(JSONObject().put("id", "webcamtaxi:5").put("lat", 44.5).put("lon", 11.3))

        val entries = repo.parse(JSONObject().put("entries", arr).toString())
        assertEquals(listOf("webcamtaxi:5"), entries.map { it.id })
    }

    @Test
    fun missingCatalogIsAnEmptyListRatherThanACrash() {
        assertTrue(repo.parse(null).isEmpty())
        assertTrue(repo.parse("").isEmpty())
        assertTrue(repo.parse("not json").isEmpty())
        assertTrue(repo.parse("{\"entries\":[]}").isEmpty())
    }

    @Test
    fun aYoutubeCameraPlaysItsEmbed() {
        val url = repo.embedUrl(entry(ref = "xXnLHHE2iyQ"))
        assertTrue(url!!.startsWith("https://www.youtube.com/embed/xXnLHHE2iyQ?"))
        // Muted and inline: the panel must not start talking, and the embed has
        // to stay inside the WebView rather than offering a full-screen intent.
        assertTrue(url.contains("autoplay=1"))
        assertTrue(url.contains("mute=1"))
        assertTrue(url.contains("playsinline=1"))
        assertTrue(repo.isLive(entry(ref = "xXnLHHE2iyQ")))
    }

    @Test
    fun aChannelCameraPlaysTheChannelsLiveStream() {
        val url = repo.embedUrl(entry(kind = "ch", ref = "UCabc123"))
        assertTrue(url!!.startsWith("https://www.youtube.com/embed/live_stream?channel=UCabc123"))
    }

    @Test
    fun aCameraWithNoPlayerIsOnlyAPicture() {
        // Twitch and the pages with no embed at all: the catalog carries no
        // player for them, so they must not be counted as live.
        val still = entry(kind = "", ref = "")
        assertNull(repo.embedUrl(still))
        assertFalse(repo.isLive(still))
    }

    @Test
    fun idsAreNamespacedOnce() {
        assertEquals("webcamtaxi:77", repo.cameraId(entry(id = "77")))
        assertEquals("webcamtaxi:77", repo.cameraId(entry(id = "webcamtaxi:77")))
    }
}
