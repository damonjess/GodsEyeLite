package com.gev.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CctvRepositoryTest {

    @Test
    fun loadsWorldwidePacksAndMedia() {
        val repository = CctvRepository()
        val cameras = repository.loadAll()
        val perPack = cameras.groupingBy { it.pack }.eachCount()
        println("Loaded ${cameras.size} cameras: $perPack")

        assertTrue("Expected the full bundled set", cameras.size >= 11000)
        for (pack in listOf(
            "austin", "calgary", "wsdot", "tfl", "finland", "norway",
            "hongkong", "drivebc", "nsw", "a22", "deldot", "california",
            "odh", "iceland", "singapore", "nzta", "oregon", "usgs",
        )) {
            assertTrue("pack $pack loaded nothing", (perPack[pack] ?: 0) > 0)
        }

        // One real still per new still pack, through the same native fetch the
        // camera panel uses. NSW is included on purpose: it only serves a JPEG
        // to a browser user-agent.
        for (pack in listOf("finland", "norway", "hongkong", "drivebc", "nsw", "a22", "california")) {
            val camera = cameras.first { it.pack == pack }
            val frame = repository.fetchFrame(camera.imageUrl)
                ?: error("frame for $pack was empty (${camera.imageUrl})")
            assertTrue("frame for $pack was only ${frame.size} bytes", frame.size > 1000)
            assertEquals("frame for $pack is not a JPEG", 0xFF.toByte(), frame[0])
            assertEquals("frame for $pack is not a JPEG", 0xD8.toByte(), frame[1])
        }

        // Live video: every Delaware row is HLS-only, and Norway carries an HLS
        // URL on the cameras that publish one. The master playlists must answer
        // through the app's native fetch and parse as HLS.
        val deldot = cameras.first { it.pack == "deldot" }
        assertTrue(
            "DelDOT has no https HLS URL",
            deldot.videoUrl?.startsWith("https://video.deldot.gov") == true,
        )
        assertTrue("DelDOT unexpectedly has a still", deldot.imageUrl.isEmpty())

        val norwayVideo = cameras.firstOrNull { it.pack == "norway" && !it.videoUrl.isNullOrBlank() }
        assertTrue("Norway has no live video cameras", norwayVideo != null)

        val californiaCameras = cameras.filter { it.pack == "california" }
        assertTrue("California has no cameras", californiaCameras.isNotEmpty())
        assertTrue(
            "California dropped the still-only cameras to the cap",
            californiaCameras.size >= 3000,
        )
        assertTrue(
            "California has no live cameras left",
            californiaCameras.count { it.videoUrl != null } >= 2000,
        )
        val california = californiaCameras.first()
        assertTrue(
            "California has no image URL",
            california.imageUrl.startsWith("https://cwwp2.dot.ca.gov/"),
        )
        assertTrue(
            "California has no live HLS URL",
            californiaCameras.firstOrNull { it.videoUrl != null }
                ?.videoUrl?.startsWith("https://wzmedia.dot.ca.gov/") == true,
        )

        for ((label, url) in listOf(
            "deldot" to deldot.videoUrl,
            "norway" to norwayVideo?.videoUrl,
            "california" to californiaCameras.firstOrNull { it.videoUrl != null }?.videoUrl,
        )) {
            val playlist = repository.fetchFrame(url!!)
            if (playlist != null) {
                assertTrue("$label is not an HLS playlist", String(playlist).contains("#EXTM3U"))
            } else {
                println("$label stream is unreachable, skipping HLS assert")
            }
        }

        val tfl = cameras.first { it.pack == "tfl" }
        val tflClip = tfl.videoUrl?.let { repository.fetchFrame(it) }
        if (tflClip != null) {
            assertTrue("TfL clip is too small to be a video", tflClip.size > 1000)
            assertEquals("TfL clip is not an MP4", "ftyp", String(tflClip, 4, 4))
        } else {
            println("TfL clip is unreachable, skipping MP4 assert")
        }
    }

    @Test
    fun normalizesEveryCaltransStreamSpelling() {
        val path = "D4/example.stream/playlist.m3u8"
        for (prefix in listOf(
            "https://wzmedia.dot.ca.gov/",
            "https://wzmedia.dot.ca.gov:443/",
            "http://wzmedia.dot.ca.gov/",
            "ttps://wzmedia.dot.ca.gov/",
        )) {
            assertEquals(
                "https://wzmedia.dot.ca.gov/$path",
                CctvRepository.caltransStream(prefix + path),
            )
        }
        assertNull(CctvRepository.caltransStream(""))
        assertNull(CctvRepository.caltransStream("https://example.com/D4/a.stream/playlist.m3u8"))
    }

    /**
     * Audits the LIVE set against the publishers' catalogs.
     *
     * The globe labels a camera LIVE purely from `videoUrl`, so a parser that
     * drops or invents one changes the filter without any visible error. This
     * pins down which packs may be live, which must never be, and the shape of
     * every stream URL.
     */
    @Test
    fun liveCamerasMatchTheirPublishers() {
        val cameras = CctvRepository().loadAll()
        val perPack = cameras.groupingBy { it.pack }.eachCount()
        val live = cameras.filter { !it.videoUrl.isNullOrBlank() }
        val livePerPack = live.groupingBy { it.pack }.eachCount()
        println("LIVE AUDIT: ${cameras.size} cameras, ${live.size} live")
        for (pack in CctvRepository.PACKS) {
            println(
                "LIVE AUDIT: ${pack.key} total=${perPack[pack.key] ?: 0} " +
                    "live=${livePerPack[pack.key] ?: 0}",
            )
        }

        // Publishers that serve snapshots only. Marking one of these live would
        // put a dead clip behind the LIVE badge.
        for (key in listOf(
            "austin", "calgary", "wsdot", "finland", "hongkong", "drivebc", "nsw", "a22",
            "odh", "iceland", "singapore", "nzta", "oregon", "usgs",
        )) {
            assertEquals("$key is snapshot-only but has live cameras", 0, livePerPack[key] ?: 0)
        }

        // Publishers that actually carry video. Each must contribute live rows.
        for (key in listOf("tfl", "norway", "deldot", "california")) {
            assertTrue("$key has no live cameras", (livePerPack[key] ?: 0) > 0)
        }

        // Every TfL jamcam and every active DelDOT camera publishes video.
        assertEquals("TfL lost live cameras", perPack["tfl"] ?: 0, livePerPack["tfl"] ?: 0)
        assertEquals("DelDOT lost live cameras", perPack["deldot"] ?: 0, livePerPack["deldot"] ?: 0)

        val expectedHost = mapOf(
            "tfl" to "https://s3-eu-west-1.amazonaws.com/jamcams.tfl.gov.uk/",
            "norway" to "https://kamera.vegvesen.no/",
            "deldot" to "https://video.deldot.gov/",
            "california" to "https://wzmedia.dot.ca.gov/",
        )
        for (camera in live) {
            val url = camera.videoUrl!!
            val host = expectedHost[camera.pack]
            assertTrue("${camera.id} is live in an unexpected pack ${camera.pack}", host != null)
            assertTrue("${camera.id} stream is not https: $url", url.startsWith("https://"))
            assertTrue("${camera.id} stream is on the wrong host: $url", url.startsWith(host!!))
            if (camera.pack == "deldot") {
                assertTrue(
                    "DelDOT camera ${camera.id} unexpectedly has a still",
                    camera.imageUrl.isBlank(),
                )
            } else {
                assertTrue(
                    "${camera.id} has no still fallback",
                    camera.imageUrl.startsWith("https://"),
                )
            }
        }

        // The California cap must not silently truncate live rows.
        val california = cameras.filter { it.pack == "california" }
        assertTrue("California lost cameras to the cap", california.size >= 3300)
        assertTrue(
            "California lost live cameras",
            california.count { it.videoUrl != null } >= 2000,
        )
        assertEquals("Duplicate camera ids", cameras.size, cameras.map { it.id }.toSet().size)
    }

    // ── Offline parser fixtures for the six newly verified packs ─────────────

    @Test
    fun odhParserKeepsScenicRowsAndSkipsA22AndWeakTls() {
        val body = """
            {"Items":[
              {"Id":"DSS_1","Active":true,"Source":"dss","Webcamname":{"en":"Valley View"},
               "GpsPoints":{"position":{"Latitude":46.7,"Longitude":11.2}},
               "Webcamurl":"https://wtvthmb.feratel.com/thumbnails/1.jpeg"},
              {"Id":"FER_2","Active":true,"Source":"feratel","Webcamname":{"en":"Alpine Ridge"},
               "GpsInfo":[{"Latitude":46.8,"Longitude":11.3}],
               "Webcamurl":"http://webtv.feratel.com/webtv/?cam=2",
               "ImageGallery":[{"ImageUrl":"http://wtvthmb.feratel.com/thumbnails/2.jpeg"}]},
              {"Id":"A22_3","Active":true,"Source":"a22","Webcamname":{"en":"Motorway"},
               "GpsInfo":[{"Latitude":46.9,"Longitude":11.4}],
               "Webcamurl":"https://www.autobrennero.it/WebCamImg/3.jpg"},
              {"Id":"IDM_4","Active":true,"Source":"idm","Webcamname":{"en":"Valley"},
               "GpsInfo":[{"Latitude":47.0,"Longitude":12.0}],
               "Webcamurl":"https://webcams.magnus.it/x.jpg"},
              {"Id":"DSS_5","Active":false,"Source":"dss","Webcamname":{"en":"Closed"},
               "GpsInfo":[{"Latitude":47.1,"Longitude":12.1}],
               "Webcamurl":"https://wtvthmb.feratel.com/thumbnails/5.jpeg"}
            ]}
        """.trimIndent()

        val cameras = CctvRepository.parseOdh(body)
        assertEquals(2, cameras.size)
        assertEquals("odh:DSS_1", cameras[0].id)
        assertEquals("Valley View", cameras[0].name)
        assertEquals("https://wtvthmb.feratel.com/thumbnails/1.jpeg", cameras[0].imageUrl)
        assertEquals("odh:FER_2", cameras[1].id)
        assertEquals("Alpine Ridge", cameras[1].name)
        assertEquals("https://wtvthmb.feratel.com/thumbnails/2.jpeg", cameras[1].imageUrl)
    }

    @Test
    fun icelandParserKeepsRoadAndCoordinates() {
        val body = """
            [{"Maelist_nr":7001,"Myndavel":"Hellisheidi","Vegheiti":"Hringvegur",
              "Slod":"https://www.vegagerdin.is/vgdata/vefmyndavelar/hellisheidi_1.jpg",
              "Breidd":64.018296,"Lengd":-21.342636}]
        """.trimIndent()

        val cameras = CctvRepository.parseIceland(body)
        assertEquals(1, cameras.size)
        assertEquals("iceland:7001:hellisheidi_1.jpg", cameras[0].id)
        assertEquals("Hellisheidi (Hringvegur)", cameras[0].name)
        assertEquals(64.018296, cameras[0].lat, 1e-9)
        assertEquals(-21.342636, cameras[0].lon, 1e-9)
        assertTrue(cameras[0].imageUrl.startsWith("https://www.vegagerdin.is/"))
    }

    @Test
    fun singaporeParserReadsTheSnapshotArray() {
        val body = """
            {"items":[{"cameras":[
              {"camera_id":"2701","image":"https://images.data.gov.sg/api/traffic-images/a.jpg",
               "location":{"latitude":1.447023728,"longitude":103.7716543}}
            ]}]}
        """.trimIndent()

        val cameras = CctvRepository.parseSingapore(body)
        assertEquals(1, cameras.size)
        assertEquals("singapore:2701", cameras[0].id)
        assertEquals("Singapore camera 2701", cameras[0].name)
        assertEquals(1.447023728, cameras[0].lat, 1e-9)
        assertEquals(103.7716543, cameras[0].lon, 1e-9)
    }

    @Test
    fun nztaParserSkipsOfflineCamerasAndNormalizesImageHost() {
        val body = """
            <?xml version="1.0"?><response>
              <camera><id>714</id><name>SH1 Tinwald </name><latitude>-43.919632</latitude>
                <longitude>171.721055</longitude><imageUrl>/camera/714.jpg</imageUrl>
                <offline>false</offline></camera>
              <camera><id>715</id><name>Closed</name><latitude>-43.0</latitude>
                <longitude>171.0</longitude><imageUrl>/camera/715.jpg</imageUrl>
                <offline>true</offline></camera>
            </response>
        """.trimIndent()

        val cameras = CctvRepository.parseNzta(body)
        assertEquals(1, cameras.size)
        assertEquals("nzta:714", cameras[0].id)
        assertEquals("SH1 Tinwald", cameras[0].name)
        assertEquals("https://www.trafficnz.info/camera/714.jpg", cameras[0].imageUrl)
    }

    @Test
    fun oregonParserBuildsTheTripCheckImageUrl() {
        val body = """
            {"features":[{"attributes":{"cameraId":277,"publishedImageId":392,
              "filename":"AstoriaUS101.jpg","latitude":46.18785,"longitude":-123.85347,
              "title":"US101 at Astoria","videoId":0}}]}
        """.trimIndent()

        val cameras = CctvRepository.parseOregon(body)
        assertEquals(1, cameras.size)
        assertEquals("oregon:277:392", cameras[0].id)
        assertEquals("US101 at Astoria", cameras[0].name)
        assertEquals(
            "https://tripcheck.com/RoadCams/cams/AstoriaUS101.jpg",
            cameras[0].imageUrl,
        )
    }

    @Test
    fun usgsParserKeepsOnlyCamerasWithCurrentImages() {
        val body = """
            {"webcams":[
              {"webcamCode":"kilauea-v2-cam","webcamName":"Kilauea V2",
               "latitude":19.4,"longitude":-155.3,"hasImages":"Y",
               "currentImageUrl":"https://volcview.wr.usgs.gov/ashcam-api/images/webcams/kilauea-v2-cam/current.jpg"},
              {"webcamCode":"no-image","webcamName":"No image","latitude":19.5,
               "longitude":-155.4,"hasImages":"N","currentImageUrl":"https://example.com/x.jpg"},
              {"webcamCode":"no-coords","webcamName":"No coords","latitude":0,
               "longitude":0,"hasImages":"Y","currentImageUrl":"https://example.com/x.jpg"}
            ]}
        """.trimIndent()

        val cameras = CctvRepository.parseUsgs(body)
        assertEquals(1, cameras.size)
        assertEquals("usgs:kilauea-v2-cam", cameras[0].id)
        assertEquals("Kilauea V2", cameras[0].name)
        assertTrue(cameras[0].imageUrl.startsWith("https://volcview.wr.usgs.gov/"))
    }

    @Test
    fun everyPackHasRegionCategoryAndFlyToTarget() {
        val packs = CctvRepository.PACKS
        assertEquals(19, packs.size)
        assertEquals(19, packs.map { it.key }.toSet().size)
        for (pack in packs) {
            assertTrue("${pack.key} has no label", pack.label.isNotBlank())
            assertTrue("${pack.key} has no credit", pack.credit.isNotBlank())
            assertTrue(
                "${pack.key} region=${pack.region}",
                pack.region in setOf("europe", "na", "apac", "world"),
            )
            assertTrue(
                "${pack.key} category=${pack.category}",
                pack.category in setOf("traffic", "scenic", "weather", "nature"),
            )
            assertTrue("${pack.key} centerLat", pack.centerLat in -90.0..90.0)
            assertTrue("${pack.key} centerLon", pack.centerLon in -180.0..180.0)
            assertTrue("${pack.key} flyHeight", pack.flyHeightM in 20_000..3_000_000)
        }

        fun pack(key: String) = packs.first { it.key == key }
        assertEquals("europe", pack("finland").region)
        assertEquals("weather", pack("finland").category)
        assertEquals("europe", pack("a22").region)
        assertEquals("traffic", pack("a22").category)
        assertEquals("europe", pack("tfl").region)
        assertEquals("traffic", pack("tfl").category)
        assertEquals("scenic", pack("odh").category)
        assertEquals("europe", pack("odh").region)
        assertEquals("apac", pack("singapore").region)
        assertEquals("nature", pack("usgs").category)
        assertEquals("na", pack("usgs").region)
        assertEquals("world", pack("skyline").region)
        assertEquals("scenic", pack("skyline").category)
        assertTrue("skyline should be deferred", pack("skyline").deferred)
    }
}
