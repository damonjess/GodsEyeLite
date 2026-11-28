package com.gev.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VesselRepositoryTest {

    private val locations = """
        {"type":"FeatureCollection","features":[
          {"type":"Feature","mmsi":230123456,"geometry":{"type":"Point","coordinates":[24.95,60.12]},
           "properties":{"sog":10.0,"cog":90.0,"heading":88,"navStat":0}},
          {"type":"Feature","mmsi":230654321,"geometry":{"type":"Point","coordinates":[25.10,60.05]},
           "properties":{"sog":0.0,"cog":360.0,"heading":511,"navStat":5}},
          {"type":"Feature","mmsi":230999999,"geometry":{"type":"Point","coordinates":[181.0,60.0]},
           "properties":{"sog":3.0,"cog":10.0,"heading":10,"navStat":0}},
          {"type":"Feature","mmsi":230888888,"geometry":{"type":"Point","coordinates":[24.5,60.5]},
           "properties":{"sog":102.3,"cog":45.0,"navStat":0}},
          {"type":"Feature","mmsi":230777777,"geometry":{"type":"Point","coordinates":[24.5,60.5]},
           "properties":{"sog":12.0,"cog":180.0,"heading":180,"navStat":0}}
        ]}
    """.trimIndent()

    // The real /api/ais/v1/vessels shape: a flat array, not GeoJSON.
    private val vessels = """
        [
          {"mmsi":230123456,"name":"CARGO ONE","destination":"HELSINKI","shipType":70,"callSign":"OJUU"},
          {"mmsi":230654321,"name":"SILJA SERENADE","destination":"TALLINN","shipType":60,"callSign":"OJCS"},
          {"mmsi":230777777,"name":"TUG BOAT","destination":null,"shipType":52,"callSign":"OGXX"},
          {"mmsi":230666666,"name":"TANKER","shipType":80,"callSign":"OGBB"}
        ]
    """.trimIndent()

    @Test
    fun joinsMetadataConvertsKnotsAndDropsBadCoordinates() {
        val repo = VesselRepository()
        val result = repo.parse(locations, vessels)

        // 181 degrees of longitude and a missing MMSI are rejected: 4 of the 5
        // features survive (the 102.3 kn sentinel still has a position).
        assertEquals(4, result.size)

        val cargo = result.first { it.mmsi == 230123456L }
        assertEquals("CARGO ONE", cargo.name)
        assertEquals("HELSINKI", cargo.destination)
        assertEquals("OJUU", cargo.callSign)
        assertEquals("cargo", cargo.category)
        assertEquals(70, cargo.shipType)
        assertEquals(90.0, cargo.courseDeg, 0.01)
        assertEquals(10.0 * 0.514444, cargo.speedMs, 0.001)

        val ferry = result.first { it.mmsi == 230654321L }
        assertEquals("passenger", ferry.category)
        // A moored ship's 360 course and 511 heading are not real bearings.
        assertEquals(0.0, ferry.courseDeg, 0.01)
        assertEquals(0.0, ferry.headingDeg, 0.01)

        val tug = result.first { it.mmsi == 230777777L }
        assertEquals("sar", tug.category)
        assertEquals("", tug.destination)

        // The "speed not available" sentinel must not become 52 m/s.
        val unknown = result.first { it.mmsi == 230888888L }
        assertEquals(0.0, unknown.speedMs, 0.001)

        assertFalse(result.any { it.mmsi == 230999999L })
        // A metadata-only vessel has no position and must not appear.
        assertFalse(result.any { it.mmsi == 230666666L })
    }

    @Test
    fun categorisesAisShipTypeRanges() {
        val repo = VesselRepository()
        assertEquals("sar", repo.categoryFor(30 + 20)) // 50 pilot
        assertEquals("sar", repo.categoryFor(59))
        assertEquals("passenger", repo.categoryFor(60))
        assertEquals("passenger", repo.categoryFor(69))
        assertEquals("cargo", repo.categoryFor(70))
        assertEquals("cargo", repo.categoryFor(79))
        assertEquals("tanker", repo.categoryFor(80))
        assertEquals("tanker", repo.categoryFor(89))
        assertEquals("fishing", repo.categoryFor(30))
        assertEquals("other", repo.categoryFor(0))
        assertEquals("other", repo.categoryFor(90))
    }

    @Test
    fun acceptsGeojsonMetadataAsWellAsFlatRecords() {
        val geojson = """
            {"type":"FeatureCollection","features":[
              {"mmsi":230123456,"properties":{"name":"CARGO ONE","shipType":70}}
            ]}
        """.trimIndent()
        val result = VesselRepository().parse(locations, geojson)
        assertEquals("CARGO ONE", result.first { it.mmsi == 230123456L }.name)
        assertEquals("cargo", result.first { it.mmsi == 230123456L }.category)
    }

    @Test
    fun toleratesMissingMetadataCatalog() {
        val repo = VesselRepository()
        val result = repo.parse(locations, null)
        assertEquals(4, result.size)
        assertTrue(result.all { it.name.isEmpty() && it.category == "other" })
    }

    @Test
    fun capsTheFeedAtEightHundredMovingFirst() {
        val features = StringBuilder()
        for (i in 0 until 900) {
            if (i > 0) features.append(',')
            val sog = if (i < 50) 12.0 else 0.0
            features.append(
                """{"type":"Feature","mmsi":${200000000 + i},""" +
                    """"geometry":{"type":"Point","coordinates":[24.0,60.0]},""" +
                    """"properties":{"sog":$sog,"cog":90.0,"navStat":0}}""",
            )
        }
        val body = """{"features":[$features]}"""
        val result = VesselRepository().parse(body, null)
        assertEquals(800, result.size)
        // Every one of the 50 moving vessels is kept ahead of the moored ones.
        assertEquals(50, result.count { it.speedMs > 0.0 })
    }

    @Test
    fun exposesAisParticularsAndDecodesEta() {
        val locations = """
            {"features":[{"mmsi":230123456,
              "geometry":{"type":"Point","coordinates":[24.95,60.12]},
              "properties":{"sog":10.0,"cog":90.0,"heading":88,"navStat":0,"rot":2.5}}]}
        """.trimIndent()
        val vessels = """
            [{"mmsi":230123456,"name":"CARGO ONE","imo":9468920,"callSign":"OJPS",
              "destination":"HELSINKI","shipType":70,"draught":47,"eta":332384,
              "referencePointA":100,"referencePointB":99,"referencePointC":16,"referencePointD":16}]
        """.trimIndent()

        val v = VesselRepository().parse(locations, vessels).single()
        assertEquals(9468920, v.imo)
        assertEquals("OJPS", v.callSign)
        assertEquals(4.7, v.draughtM, 0.001)
        assertEquals(199, v.lengthM)
        assertEquals(32, v.beamM)
        assertEquals(2.5, v.rotDeg, 0.001)
        assertEquals("02 MAY 09:32 UTC", v.etaText)
        assertEquals("Finland", v.flag)
        assertEquals("FI", v.flagCode)
        assertEquals("UNDER WAY", v.navText)
    }

    @Test
    fun decodesEtaSentinelsAndNavStatus() {
        val repo = VesselRepository()
        assertEquals("", repo.etaText(0))
        // Month 0 and day 0 mean "not available".
        assertEquals("", repo.etaText(2 shl 11 or (9 shl 6) or 32))
        assertEquals("", repo.etaText(13 shl 16 or (2 shl 11) or (9 shl 6) or 32))
        assertEquals("23 MAY 00:00 UTC", repo.etaText(5 shl 16 or (23 shl 11)))
        // 01 JAN 00:00 is the common "no ETA programmed" placeholder.
        assertEquals("", repo.etaText((1 shl 16) or (1 shl 11)))
        assertEquals("MOORED", repo.navStatusText(5))
        assertEquals("FISHING", repo.navStatusText(7))
        assertEquals("", repo.navStatusText(-1))
    }

    @Test
    fun resolvesFlagStateFromMmsiMid() {
        val repo = VesselRepository()
        assertEquals("Finland" to "FI", repo.midFor(230_123_456L))
        assertEquals("Estonia" to "EE", repo.midFor(276_000_123L))
        assertEquals("Sweden" to "SE", repo.midFor(265_555_555L))
        assertEquals("Panama" to "PA", repo.midFor(351_123_456L))
        assertEquals("United Kingdom" to "GB", repo.midFor(232_000_001L))
        assertEquals("Liberia" to "LR", repo.midFor(636_000_001L))
        assertEquals(null, repo.midFor(123_456_789L))
    }

    @Test
    fun parsesPortnetParticulars() {
        val body = """
            [{"mmsi":230631000,"radioCallSign":"OJPS",
              "vesselConstruction":{"iceClassCode":"IA"},
              "vesselDimensions":{"grossTonnage":36295,"netTonnage":21588,"deathWeight":63377,
                                  "overallLength":199.9,"breadth":32.26},
              "vesselRegistration":{"nationality":"FI","portOfRegistry":"Helsinki"}}]
        """.trimIndent()

        val out = VesselRepository().parsePortnetDetails(body)
        assertEquals("36,295", out.getString("gt"))
        assertEquals("63,377", out.getString("dwt"))
        assertEquals("1A", out.getString("ice"))
        assertEquals(199.9, out.getDouble("loa"), 0.01)
        assertEquals(32.3, out.getDouble("beam"), 0.01)
        assertEquals("Helsinki", out.getString("registry"))
        assertEquals("FI", out.getString("flag"))
        assertEquals("OJPS", out.getString("callSign"))
    }

    @Test
    fun picksLatestPortCallAndNamesPorts() {
        val body = """
            {"portCalls":[
              {"portCallTimestamp":"2026-11-20T10:00:00.000Z","mmsi":230631000,"imoLloyds":9468920,
               "portToVisit":"FIHEL","prevPort":"PLGDY","nextPort":"FIKTK"},
              {"portCallTimestamp":"2026-11-25T10:00:00.000Z","mmsi":230999999,"imoLloyds":1111111,
               "portToVisit":"FIHEL"},
              {"portCallTimestamp":"2026-11-27T14:13:03.000Z","mmsi":230631000,"imoLloyds":9468920,
               "portToVisit":"FIHKO","prevPort":"PLGDY","nextPort":"PLGDY",
               "portAreaDetails":[{"berthName":"Roro 2","portAreaName":"LANSISATAMA",
                 "eta":"2026-11-27T04:00:00.000Z","ata":"2026-11-27T03:05:00.000Z",
                 "etd":"2026-11-27T11:00:00.000Z"}],
               "agentInfo":[{"name":"Finnlines Oyj."}]}
            ]}
        """.trimIndent()
        val ports = mapOf("FIHKO" to "Hanko (Hango)", "PLGDY" to "Gdynia", "FIKTK" to "Kotka")

        val out = VesselRepository().parsePortCall(body, 230631000L, 0, ports)
        assertEquals("Gdynia", out.getString("prev"))
        assertEquals("Hanko (Hango)", out.getString("port"))
        assertEquals("Roro 2", out.getString("berth"))
        assertEquals("27 NOV 04:00", out.getString("eta"))
        assertEquals("27 NOV 03:05", out.getString("ata"))
        assertEquals("Finnlines Oyj.", out.getString("agent"))

        // Matching by IMO works when the MMSI is not known.
        val byImo = VesselRepository().parsePortCall(body, 0L, 9468920, ports)
        assertEquals("Hanko (Hango)", byImo.getString("port"))

        // detailsFor hands over one already-picked call, not the catalog.
        val single = org.json.JSONObject(body).optJSONArray("portCalls")!!.optJSONObject(2)!!.toString()
        val fromSingle = VesselRepository().parsePortCall(single, 230631000L, 0, ports)
        assertEquals("Hanko (Hango)", fromSingle.getString("port"))
        assertEquals("Roro 2", fromSingle.getString("berth"))
    }

    @Test
    fun parsesWikidataAndCommonsPhoto() {
        val wiki = """
            {"results":{"bindings":[
              {"item":{"value":"http://www.wikidata.org/entity/Q83640069"},
               "image":{"value":"http://commons.wikimedia.org/wiki/Special:FilePath/Finntide%20IMO%209468920.jpg"},
               "operatorLabel":{"value":"Finnlines"},
               "shipyardLabel":{"value":"CSC Jinling"},
               "built":{"value":"2012-01-01T00:00:00Z"},
               "article":{"value":"https://en.wikipedia.org/wiki/MS_Finntide"}}
            ]}}
        """.trimIndent()
        val repo = VesselRepository()
        val parsed = repo.parseWiki(wiki)
        assertEquals("Finnlines", parsed.getString("operator"))
        assertEquals("CSC Jinling", parsed.getString("shipyard"))
        assertEquals("2012", parsed.getString("built"))
        assertEquals("Finntide IMO 9468920.jpg", parsed.getString("image"))
        assertEquals("https://en.wikipedia.org/wiki/MS_Finntide", parsed.getString("url"))

        val commons = """
            {"query":{"pages":{"123":{
              "title":"File:Finntide IMO 9468920.jpg",
              "imageinfo":[{
                "thumburl":"https://upload.wikimedia.org/thumb.jpg",
                "descriptionurl":"https://commons.wikimedia.org/wiki/File:Finntide_IMO_9468920.jpg",
                "extmetadata":{
                  "Artist":{"value":"<a href=\"//commons.wikimedia.org/wiki/User:WF\">Wolfgang Fricke</a>"},
                  "LicenseShortName":{"value":"CC BY 3.0"}
                }
              }]
            }}}}
        """.trimIndent()
        val photo = repo.parseCommonsImage(commons, 9468920)
        assertEquals("https://upload.wikimedia.org/thumb.jpg", photo?.getString("src"))
        assertEquals("Wolfgang Fricke", photo?.getString("by"))
        assertEquals("CC BY 3.0", photo?.getString("license"))

        // A file that does not carry the exact IMO is rejected by the fallback.
        assertNull(repo.parseCommonsImage(commons, 9773064))
    }

    @Test
    fun readsTheCommonsCategoryFromWikidata() {
        val body = """
            {"results":{"bindings":[
              {"item":{"value":"http://www.wikidata.org/entity/Q1"},
               "commonscat":{"value":"Viking Grace (ship, 2013)"}}
            ]}}
        """.trimIndent()
        assertEquals(
            "Viking Grace (ship, 2013)",
            VesselRepository().parseWiki(body).getString("commonsCategory"),
        )
    }

    @Test
    fun nameFallbackMatchesTheTitleAndRejectsOtherImos() {
        val repo = VesselRepository()

        fun page(title: String, description: String, thumb: String) = """
            {"query":{"pages":{"1":{"title":"$title","imageinfo":[{
              "thumburl":"$thumb",
              "descriptionurl":"https://commons.wikimedia.org/wiki/File:X",
              "extmetadata":{"ImageDescription":{"value":"$description"}}}]}}}}
        """.trimIndent()

        // The name in the file title is what the fallback looks for.
        val match = repo.parseCommonsImage(
            page("File:PEACE departing Helsinki.jpg", "Cargo ship", "https://upload.wikimedia.org/peace.jpg"),
            0,
            requireName = "PEACE",
            rejectOtherImo = 9553983,
        )
        assertEquals("https://upload.wikimedia.org/peace.jpg", match?.getString("src"))

        // The same name on another ship: the file states a different IMO.
        assertNull(
            repo.parseCommonsImage(
                page("File:PEACE at anchor.jpg", "Ferry PEACE, IMO 9000001", "https://upload.wikimedia.org/other.jpg"),
                0,
                requireName = "PEACE",
                rejectOtherImo = 9553983,
            ),
        )

        // A name that only appears in the description is too weak on its own.
        assertNull(
            repo.parseCommonsImage(
                page("File:Helsinki harbour 2019.jpg", "PEACE alongside", "https://upload.wikimedia.org/harbour.jpg"),
                0,
                requireName = "PEACE",
            ),
        )
    }

    @Test
    fun retriesPhotoLessPayloadsLongBeforeSixHours() {
        val repo = VesselRepository()
        val withPhoto = org.json.JSONObject()
            .put("photo", org.json.JSONObject().put("src", "https://upload.wikimedia.org/x.jpg"))
        val partial = org.json.JSONObject().put("wiki", org.json.JSONObject().put("operator", "X"))

        assertEquals(6 * 60 * 60 * 1000L, repo.detailsTtlMs(withPhoto))
        assertTrue(repo.detailsTtlMs(partial) <= 5 * 60 * 1000L)
    }
}
