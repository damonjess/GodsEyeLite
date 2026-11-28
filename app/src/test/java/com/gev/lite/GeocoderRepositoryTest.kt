package com.gev.lite

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeocoderRepositoryTest {

    private class Recorder(
        private val photon: String? = null,
        private val openMeteo: String? = null,
    ) {
        val urls = mutableListOf<String>()
        fun fetch(url: String, @Suppress("UNUSED_PARAMETER") headers: Map<String, String>): String? {
            urls += url
            return if (url.contains("photon.komoot.io")) photon else openMeteo
        }
    }

    private val photonBody = """
        {
          "type": "FeatureCollection",
          "features": [
            {
              "type": "Feature",
              "geometry": {"type": "Point", "coordinates": [-0.4614, 51.47]},
              "properties": {
                "name": "Heathrow Airport",
                "city": "London",
                "state": "England",
                "country": "United Kingdom",
                "osm_value": "aerodrome",
                "type": "house"
              }
            },
            {
              "type": "Feature",
              "geometry": {"type": "Point", "coordinates": [-0.1276, 51.5072]},
              "properties": {
                "name": "London",
                "city": "London",
                "state": "England",
                "country": "United Kingdom",
                "osm_value": "city"
              }
            }
          ]
        }
    """.trimIndent()

    @Test
    fun parsesPhotonFeaturesAndHeights() {
        val repo = GeocoderRepository(Recorder(photon = photonBody)::fetch)
        val results = repo.search("  Heathrow  ")

        assertEquals(2, results.length())
        val airport = results.getJSONObject(0)
        assertEquals("Heathrow Airport", airport.getString("name"))
        assertEquals("London, England, United Kingdom", airport.getString("subtitle"))
        assertEquals("aerodrome", airport.getString("kind"))
        assertEquals(-0.4614, airport.getDouble("lon"), 1e-9)
        assertEquals(51.47, airport.getDouble("lat"), 1e-9)
        assertEquals(4_000.0, airport.getDouble("heightM"), 0.1)
        assertEquals("photon", airport.getString("source"))

        // The city name repeats as the subtitle's first part, so it is dropped.
        val london = results.getJSONObject(1)
        assertEquals("England, United Kingdom", london.getString("subtitle"))
        assertEquals(22_000.0, london.getDouble("heightM"), 0.1)
    }

    @Test
    fun extentRaisesHeightToCoverTheFootprint() {
        val body = """
            {"features":[{
              "geometry":{"coordinates":[24.9,60.17]},
              "properties":{"name":"Helsinki","osm_value":"city","extent":[24.8,60.25,25.1,60.10]}
            }]}
        """.trimIndent()
        val repo = GeocoderRepository(Recorder(photon = body)::fetch)
        val height = repo.search("helsinki").getJSONObject(0).getDouble("heightM")

        // ~9 km of latitude and longitude, so 1.6x the span beats the 22 km floor.
        assertTrue("height=$height", height > 22_000.0)
        assertTrue("height=$height", height < 100_000.0)
    }

    @Test
    fun fallsBackToOpenMeteoWhenPhotonIsUnavailable() {
        val meteo = """
            {"results":[
              {"name":"Austin","admin1":"Texas","country":"United States",
               "latitude":30.2672,"longitude":-97.7431,"feature_code":"PPLA2"},
              {"name":"Austin Airport","admin1":"Texas","country":"United States",
               "latitude":30.19,"longitude":-97.67,"feature_code":"AIRP"},
              {"name":"Austin County","admin1":"Texas","country":"United States",
               "latitude":29.9,"longitude":-96.3,"feature_code":"ADM2"}
            ]}
        """.trimIndent()
        val recorder = Recorder(photon = null, openMeteo = meteo)
        val results = GeocoderRepository(recorder::fetch).search("austin")

        assertEquals(2, recorder.urls.size)
        assertTrue(recorder.urls[0].contains("photon.komoot.io"))
        assertTrue(recorder.urls[1].contains("geocoding-api.open-meteo.com"))
        assertEquals(3, results.length())
        assertEquals("Austin", results.getJSONObject(0).getString("name"))
        assertEquals("Texas, United States", results.getJSONObject(0).getString("subtitle"))
        assertEquals(22_000.0, results.getJSONObject(0).getDouble("heightM"), 0.1)
        assertEquals(5_000.0, results.getJSONObject(1).getDouble("heightM"), 0.1)
        assertEquals(180_000.0, results.getJSONObject(2).getDouble("heightM"), 0.1)
        assertEquals("open-meteo", results.getJSONObject(0).getString("source"))
    }

    @Test
    fun emptyPhotonResultTriggersFallback() {
        val recorder = Recorder(
            photon = """{"type":"FeatureCollection","features":[]}""",
            openMeteo = """{"results":[{"name":"Oslo","latitude":59.91,"longitude":10.75,"feature_code":"PPLC"}]}""",
        )
        val results = GeocoderRepository(recorder::fetch).search("oslo")

        assertEquals(2, recorder.urls.size)
        assertEquals(1, results.length())
        assertEquals("Oslo", results.getJSONObject(0).getString("name"))
    }

    @Test
    fun repeatedQueriesHitTheCache() {
        val recorder = Recorder(photon = photonBody)
        val repo = GeocoderRepository(recorder::fetch, now = { 1_000_000L })

        val first = repo.search("Heathrow")
        val second = repo.search("  heathrow ")

        assertEquals(1, recorder.urls.size)
        assertEquals(first.toString(), second.toString())
    }

    @Test
    fun cacheExpiresAfterThirtyMinutes() {
        val recorder = Recorder(photon = photonBody)
        var clock = 1_000_000L
        val repo = GeocoderRepository(recorder::fetch, now = { clock })

        repo.search("heathrow")
        clock += 31 * 60 * 1000L
        repo.search("heathrow")

        assertEquals(2, recorder.urls.size)
    }

    @Test
    fun malformedResponsesReturnAnEmptyArray() {
        val recorder = Recorder(photon = "{not json", openMeteo = """{"results":"nope"}""")
        val results = GeocoderRepository(recorder::fetch).search("zzz")
        assertEquals(0, results.length())
    }

    @Test
    fun skipsCoordinatesOutsideTheValidRange() {
        val body = """
            {"features":[
              {"geometry":{"coordinates":[200, 10]},"properties":{"name":"Nowhere","osm_value":"city"}},
              {"geometry":{"coordinates":[10, 95]},"properties":{"name":"Off Earth","osm_value":"city"}}
            ]}
        """.trimIndent()
        val repo = GeocoderRepository(Recorder(photon = body)::fetch)
        assertEquals(0, repo.search("nowhere").length())
    }

    @Test
    fun shortQueriesDoNotTouchTheNetwork() {
        val recorder = Recorder(photon = photonBody)
        val results = GeocoderRepository(recorder::fetch).search("a")
        assertEquals(0, results.length())
        assertTrue(recorder.urls.isEmpty())
        assertEquals(0, JSONArray().length())
    }
}
