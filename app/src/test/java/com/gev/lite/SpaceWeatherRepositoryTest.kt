package com.gev.lite

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class SpaceWeatherRepositoryTest {

    private val ovationBody = """
        {
          "Observation Time": "2026-11-28T18:47:00Z",
          "Forecast Time": "2026-11-28T19:33:00Z",
          "coordinates": [
            [0, -90, 2],
            [15, 66, 12],
            [16, 67, 42],
            [200, -70, 30],
            [-30, 80, 10],
            [359, 70, 4]
          ]
        }
    """.trimIndent()

    private val scalesBody = """
        {
          "0": {
            "DateStamp": "2026-11-28",
            "TimeStamp": "18:51:00",
            "R": {"Scale": "1", "Text": "minor"},
            "S": {"Scale": 2, "Text": "moderate"},
            "G": {"Scale": "3", "Text": "strong"}
          },
          "1": {"G": {"Scale": "1", "Text": "minor"}},
          "-1": {}
        }
    """.trimIndent()

    private val objectKpBody = """
        [
          {"time_tag": "2026-11-27T21:00:00", "Kp": 1.0, "a_running": 4, "station_count": 8},
          {"time_tag": "2026-11-28T00:00:00", "Kp": 2.0, "a_running": 5, "station_count": 8},
          {"time_tag": "2026-11-28T03:00:00", "Kp": 3.0, "a_running": 8, "station_count": 8},
          {"time_tag": "2026-11-28T06:00:00", "Kp": 4.0, "a_running": 12, "station_count": 8},
          {"time_tag": "2026-11-28T09:00:00", "Kp": 5.0, "a_running": 18, "station_count": 8},
          {"time_tag": "2026-11-28T12:00:00", "Kp": 6.0, "a_running": 24, "station_count": 8},
          {"time_tag": "2026-11-28T15:00:00", "Kp": 7.0, "a_running": 30, "station_count": 8},
          {"time_tag": "2026-11-28T18:00:00", "Kp": 8.0, "a_running": 36, "station_count": 8},
          {"time_tag": "2026-11-28T21:00:00", "Kp": "9.0", "a_running": 42, "station_count": 8},
          {"time_tag": "2026-11-29T00:00:00", "Kp": null, "a_running": null, "station_count": 8}
        ]
    """.trimIndent()

    private val legacyKpBody = """
        [
          ["time_tag", "Kp", "a_running", "station_count"],
          ["2026-11-27 21:00:00.000", "1.00", "4", "8"],
          ["2026-11-28 00:00:00.000", "2.00", "5", "8"],
          ["2026-11-28 03:00:00.000", "3.00", "8", "8"],
          ["2026-11-28 06:00:00.000", "4.00", "12", "8"],
          ["2026-11-28 09:00:00.000", "5.00", "18", "8"],
          ["2026-11-28 12:00:00.000", "6.00", "24", "8"],
          ["2026-11-28 15:00:00.000", "7.00", "30", "8"],
          ["2026-11-28 18:00:00.000", "8.00", "36", "8"],
          ["2026-11-28 21:00:00.000", "4.33", "22", "8"]
        ]
    """.trimIndent()

    private class Recorder(
        private val ovation: String? = null,
        private val kp: String? = null,
        private val scales: String? = null,
    ) {
        val calls = AtomicInteger(0)
        fun fetch(url: String, @Suppress("UNUSED_PARAMETER") headers: Map<String, String>): String? {
            calls.incrementAndGet()
            return when {
                url.contains("ovation_aurora_latest") -> ovation
                url.contains("noaa-planetary-k-index") -> kp
                url.contains("noaa-scales") -> scales
                else -> null
            }
        }
    }

    @Test
    fun filtersLowProbabilityCellsAndTracksHemispherePeaks() {
        val repo = SpaceWeatherRepository(Recorder(ovation = ovationBody)::fetch)
        val parsed = repo.parseOvation(ovationBody)!!

        assertEquals("2026-11-28T18:47:00Z", parsed.obsTime)
        assertEquals("2026-11-28T19:33:00Z", parsed.forecastTime)
        // Six cells in, five above the prob >= 4 floor.
        assertEquals(5, parsed.cells.length())
        assertEquals(42, parsed.maxProb)
        assertEquals(42, parsed.northMax)
        assertEquals(30, parsed.southMax)

        // Longitude -30 is normalized to 330 so the texture never sees a
        // negative column.
        val normalized = (0 until parsed.cells.length())
            .map { parsed.cells.getJSONArray(it) }
            .first { it.getInt(1) == 80 }
        assertEquals(330, normalized.getInt(0))

        val hovland = (0 until parsed.cells.length())
            .map { parsed.cells.getJSONArray(it) }
            .first { it.getInt(1) == 67 }
        assertEquals(16, hovland.getInt(0))
        assertEquals(42, hovland.getInt(2))
    }

    @Test
    fun parsesTheObjectKpFormatAndIgnoresTrailingNulls() {
        val repo = SpaceWeatherRepository(Recorder(kp = objectKpBody)::fetch)
        val parsed = repo.parseKp(objectKpBody)!!

        assertEquals(9.0, parsed.latest, 1e-9)
        assertEquals("2026-11-28T21:00:00", parsed.time)
        // The trailing null row is skipped; the last eight finite readings win.
        assertEquals(listOf(2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0), parsed.history)
    }

    @Test
    fun parsesTheLegacyArrayKpFormat() {
        val repo = SpaceWeatherRepository(Recorder(kp = legacyKpBody)::fetch)
        val parsed = repo.parseKp(legacyKpBody)!!

        assertEquals(4.33, parsed.latest, 1e-9)
        assertEquals("2026-11-28 21:00:00.000", parsed.time)
        assertEquals(8, parsed.history.size)
        assertEquals(2.0, parsed.history.first(), 1e-9)
        assertEquals(4.33, parsed.history.last(), 1e-9)
    }

    @Test
    fun parsesCurrentGSRStormScales() {
        val repo = SpaceWeatherRepository(Recorder(scales = scalesBody)::fetch)
        val parsed = repo.parseScales(scalesBody)!!

        assertEquals(3, parsed.g.scale)
        assertEquals("strong", parsed.g.text)
        assertEquals(2, parsed.s.scale)
        assertEquals("moderate", parsed.s.text)
        assertEquals(1, parsed.r.scale)
        assertEquals("minor", parsed.r.text)
    }

    @Test
    fun missingScaleSectionsAreQuietZeros() {
        val body = """{"0":{"G":{"Scale":"2","Text":"moderate"}}}"""
        val repo = SpaceWeatherRepository(Recorder(scales = body)::fetch)
        val parsed = repo.parseScales(body)!!

        assertEquals(2, parsed.g.scale)
        assertEquals(0, parsed.s.scale)
        assertEquals("none", parsed.r.text)
    }

    @Test
    fun partialFailureStillReturnsWhatLoaded() {
        // OVATION up, Kp and scales down.
        val ovationOnly = SpaceWeatherRepository(Recorder(ovation = ovationBody)::fetch)
        val payload = JSONObject(ovationOnly.load()!!)
        assertEquals(5, payload.getJSONArray("cells").length())
        assertEquals(42, payload.getInt("northMax"))
        assertTrue(payload.has("forecastTime"))
        assertFalse(payload.has("kp"))
        assertFalse(payload.has("scales"))

        // Kp and scales up, OVATION down: the grid is empty, everything else
        // still arrives.
        val kpOnly = SpaceWeatherRepository(
            Recorder(kp = objectKpBody, scales = scalesBody)::fetch,
        )
        val second = JSONObject(kpOnly.load()!!)
        assertEquals(0, second.getJSONArray("cells").length())
        assertEquals(9.0, second.getDouble("kp"), 1e-9)
        assertEquals(3, second.getJSONObject("scales").getInt("g"))
    }

    @Test
    fun returnsNullOnlyWhenEveryFeedFails() {
        val repo = SpaceWeatherRepository(Recorder()::fetch)
        assertNull(repo.load())
    }

    @Test
    fun malformedFeedsCountAsFailures() {
        val repo = SpaceWeatherRepository(
            Recorder(ovation = "{not json", kp = "[]", scales = "{\"0\":4}")::fetch,
        )
        assertNull(repo.load())
    }

    @Test
    fun cachesTheCombinedPayloadForFiveMinutes() {
        var clock = 1_000_000L
        val recorder = Recorder(ovation = ovationBody, kp = objectKpBody, scales = scalesBody)
        val repo = SpaceWeatherRepository(recorder::fetch, now = { clock })

        val first = repo.load()!!
        val second = repo.load()!!
        assertEquals(3, recorder.calls.get())
        assertEquals(first, second)

        clock += 5 * 60 * 1000L + 1
        repo.load()
        assertEquals(6, recorder.calls.get())
    }
}
