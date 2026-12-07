package com.gev.lite

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Insecam publishes its image URLs HTML-escaped. Passing `&amp;` through asks
 * the camera for a parameter literally named `amp;JpegCam`, so every option
 * after the first is dropped and the stream quietly falls back to a default.
 */
class InsecamStreamUrlTest {

    @Test
    fun escapedAmpersandsBecomeParameters() {
        val raw = "http://210.156.165.141:8081/cgi-bin/camera?resolution=640&amp;quality=1&amp;COUNTER"

        assertEquals(
            "http://210.156.165.141:8081/cgi-bin/camera?resolution=640&quality=1&COUNTER",
            InsecamRepository.cleanStreamUrl(raw),
        )
    }

    @Test
    fun aPlainUrlIsLeftAlone() {
        val raw = "http://216.14.224.51:80/mjpg/video.mjpg"

        assertEquals(raw, InsecamRepository.cleanStreamUrl(raw))
    }

    @Test
    fun aNumericEntityIsDecodedToo() {
        assertEquals(
            "http://10.0.0.2/snap.jpg?a=1&b=2",
            InsecamRepository.cleanStreamUrl("http://10.0.0.2/snap.jpg?a=1&#38;b=2"),
        )
    }
}
