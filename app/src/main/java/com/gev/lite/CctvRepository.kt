package com.gev.lite

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream

/**
 * One public open-data camera catalog.
 *
 * Every pack here is keyless. The Android client fetches these directly, which
 * is the whole reason this app needs no server: a native HTTP client is not
 * subject to CORS, unlike a browser.
 */
internal class CctvPack(
    val key: String,
    val label: String,
    /** Attribution text required by (or courteous to) the data owner. */
    val credit: String,
    val url: String,
    val cap: Int,
    val parse: (String) -> List<RawCamera>,
    /** Additional catalog documents merged into this pack (Caltrans districts). */
    val extraUrls: List<String> = emptyList(),
    /** Extra request headers a feed asks for (Digitraffic identifies clients). */
    val headers: Map<String, String> = emptyMap(),
    /** Coarse globe region for the cameras browser: europe, na or apac. */
    val region: String = "na",
    /** traffic, scenic, weather or nature. */
    val category: String = "traffic",
    /** Where FLY TO lands for this pack. */
    val centerLat: Double = 0.0,
    val centerLon: Double = 0.0,
    val flyHeightM: Int = 100_000,
    /** Populated by a specialized repository instead of [loadPack]. */
    val deferred: Boolean = false,
)

internal class RawCamera(
    val id: String,
    val name: String,
    val lat: Double,
    val lon: Double,
    val imageUrl: String,
    /** Present for feeds that publish video (HLS or MP4). */
    val videoUrl: String? = null,
)

/** A camera as sent to the globe. */
data class CctvCamera(
    val id: String,
    val pack: String,
    val name: String,
    val lat: Double,
    val lon: Double,
    val imageUrl: String,
    val credit: String,
    /** Video URL for feeds that publish one (HLS or MP4). */
    val videoUrl: String? = null,
    val region: String = "",
    val category: String = "",
    val centerLat: Double = lat,
    val centerLon: Double = lon,
    val flyHeightM: Int = 2_500,
    /** Detail page used for lazy live-stream token resolution. */
    val pageUrl: String? = null,
)

/**
 * Fetches and normalizes the bundled camera packs.
 *
 * Shapes were verified against the live endpoints rather than assumed, because
 * these catalogs differ in ways that quietly break a parser: Austin publishes
 * the status of every camera (including ones that are not yet switched on),
 * the Socrata feeds (Austin, Calgary) return GeoJSON columns as nested
 * *objects* while other feeds embed the same payload as a JSON *string*, and
 * WSDOT publishes coordinates in Web Mercator metres rather than degrees.
 */
class CctvRepository(private val userAgent: String = "gods-eye-lite/0.1 (Android)") {

    companion object {
        /** A slow overseas catalog must not hold the whole startup hostage. */
        private const val TIMEOUT_MS = 12_000

        /**
         * NSW's image host answers non-browser clients with an HTML placeholder
         * instead of the JPEG. Its own web map loads these stills with a browser
         * UA, so this one host is identified that way; every other feed gets the
         * app's own identifier.
         */
        private const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/126 Mobile Safari/537.36"

        /** WGS84 Web Mercator (EPSG:3857) half-circumference in metres. */
        private const val MERCATOR_ORIGIN_SHIFT = 20_037_508.34

        /** Caltrans publishes one CCTV document per district, numbered D01-D12. */
        private val CALTRANS_URLS = (1..12).map { district ->
            val suffix = district.toString().padStart(2, '0')
            "https://cwwp2.dot.ca.gov/data/d$district/cctv/cctvStatusD$suffix.json"
        }

        internal val PACKS: List<CctvPack> = listOf(
            CctvPack(
                key = "austin",
                label = "Austin",
                credit = "City of Austin Open Data (data.austintexas.gov)",
                // Only TURNED_ON cameras have a live image; the feed also carries
                // DESIRED, VOID and REMOVED entries.
                url = "https://data.austintexas.gov/resource/b4k4-adkb.json" +
                    "?%24where=camera_status%3D%27TURNED_ON%27&%24limit=1000&%24order=camera_id",
                cap = 900,
                parse = ::parseAustin,
                region = "na",
                category = "traffic",
                centerLat = 30.267,
                centerLon = -97.743,
                flyHeightM = 45_000,
            ),
            CctvPack(
                key = "calgary",
                label = "Calgary",
                credit = "Contains information licensed under the Open Government Licence - City of Calgary",
                url = "https://data.calgary.ca/resource/k7p9-kppz.json?%24limit=1000",
                cap = 400,
                parse = ::parseCalgary,
                region = "na",
                category = "traffic",
                centerLat = 51.05,
                centerLon = -114.07,
                flyHeightM = 55_000,
            ),
            CctvPack(
                key = "wsdot",
                label = "Washington",
                credit = "Washington State Department of Transportation (Travel Center)",
                url = "https://data.wsdot.wa.gov/travelcenter/Cameras.json",
                // Caps sit just above each feed's real size so nothing is dropped
                // arbitrarily: point primitives are cheap, and the whole set is
                // only a few thousand pins.
                cap = 1800,
                parse = ::parseWsdot,
                region = "na",
                category = "traffic",
                centerLat = 47.4,
                centerLon = -120.5,
                flyHeightM = 380_000,
            ),
            CctvPack(
                key = "tfl",
                label = "London",
                credit = "Powered by TfL Open Data. Contains OS data (c) Crown copyright and database rights",
                url = "https://api.tfl.gov.uk/Place/Type/JamCam",
                cap = 900,
                parse = ::parseTfl,
                region = "europe",
                category = "traffic",
                centerLat = 51.507,
                centerLon = -0.128,
                flyHeightM = 35_000,
            ),
            CctvPack(
                key = "finland",
                label = "Finland",
                credit = "Fintraffic / digitraffic.fi, license CC BY 4.0",
                url = "https://tie.digitraffic.fi/api/weathercam/v1/stations",
                cap = 2300,
                parse = ::parseFinland,
                headers = mapOf("Digitraffic-User" to "gods-eye-lite"),
                region = "europe",
                category = "weather",
                centerLat = 63.5,
                centerLon = 26.0,
                flyHeightM = 1_000_000,
            ),
            CctvPack(
                key = "norway",
                label = "Norway",
                credit = "Contains data under the Norwegian licence for Open Government data (NLOD) distributed by Statens vegvesen",
                url = "https://ogckart-sn1.atlas.vegvesen.no/ogc/features/v1/collections/datex_3_1:CctvSimple/items?limit=2000",
                cap = 900,
                parse = ::parseNorway,
                region = "europe",
                category = "weather",
                centerLat = 61.0,
                centerLon = 9.0,
                flyHeightM = 900_000,
            ),
            CctvPack(
                key = "hongkong",
                label = "Hong Kong",
                credit = "Hong Kong Transport Department / DATA.GOV.HK",
                url = "https://static.data.gov.hk/td/traffic-snapshot-images/code/Traffic_Camera_Locations_En.xml",
                cap = 1100,
                parse = ::parseHongKong,
                region = "apac",
                category = "traffic",
                centerLat = 22.35,
                centerLon = 114.15,
                flyHeightM = 30_000,
            ),
            CctvPack(
                key = "drivebc",
                label = "BC",
                credit = "DriveBC. Contains information licensed under the Open Government Licence - British Columbia",
                url = "https://www.drivebc.ca/api/webcams/",
                cap = 1100,
                parse = ::parseDriveBc,
                region = "na",
                category = "weather",
                centerLat = 53.5,
                centerLon = -124.0,
                flyHeightM = 900_000,
            ),
            CctvPack(
                key = "nsw",
                label = "NSW",
                credit = "Live Traffic NSW - Transport for NSW (CC BY 4.0)",
                url = "https://data.livetraffic.com/cameras/traffic-cam.json",
                cap = 300,
                parse = ::parseNsw,
                region = "apac",
                category = "traffic",
                centerLat = -32.5,
                centerLon = 146.5,
                flyHeightM = 900_000,
            ),
            CctvPack(
                key = "a22",
                label = "A22",
                credit = "Webcam images (c) Autostrada del Brennero S.p.A., via the Open Data Hub (NOI Techpark)",
                url = "https://tourism.api.opendatahub.com/v1/WebcamInfo?source=a22&pagesize=100",
                cap = 20,
                parse = ::parseA22,
                region = "europe",
                category = "traffic",
                centerLat = 46.5,
                centerLon = 11.3,
                flyHeightM = 120_000,
            ),
            CctvPack(
                key = "deldot",
                label = "Delaware",
                credit = "DelDOT - Delaware Department of Transportation",
                url = "https://tmc.deldot.gov/json/videocamera.json",
                cap = 400,
                parse = ::parseDelDOT,
                region = "na",
                category = "traffic",
                centerLat = 39.0,
                centerLon = -75.5,
                flyHeightM = 80_000,
            ),
            CctvPack(
                key = "california",
                label = "California",
                credit = "California Department of Transportation (Caltrans) CCTV",
                url = CALTRANS_URLS.first(),
                // All in-service rows, live and still-only. The old cap matched
                // the live-only count, so raising it keeps roughly 1,100
                // still-only cameras that would otherwise be silently dropped.
                cap = 3500,
                parse = ::parseCaltrans,
                extraUrls = CALTRANS_URLS.drop(1),
                region = "na",
                category = "traffic",
                centerLat = 37.2,
                centerLon = -119.5,
                flyHeightM = 800_000,
            ),
            CctvPack(
                key = "odh",
                label = "South Tyrol",
                credit = "South Tyrol webcams via Open Data Hub / NOI Techpark (CC0); A22 excluded",
                url = "https://tourism.api.opendatahub.com/v1/WebcamInfo?pagesize=500&active=true",
                cap = 600,
                parse = ::parseOdh,
                region = "europe",
                category = "scenic",
                centerLat = 46.6,
                centerLon = 11.35,
                flyHeightM = 180_000,
            ),
            CctvPack(
                key = "iceland",
                label = "Iceland",
                credit = "Vegagerdin - Icelandic Road and Coastal Administration",
                url = "https://gagnaveita.vegagerdin.is/api/vefmyndavelar2014_1",
                cap = 600,
                parse = ::parseIceland,
                region = "europe",
                category = "weather",
                centerLat = 64.9,
                centerLon = -18.6,
                flyHeightM = 700_000,
            ),
            CctvPack(
                key = "singapore",
                label = "Singapore",
                credit = "Singapore Land Transport Authority via data.gov.sg - Singapore Open Data Licence v1.0",
                url = "https://api.data.gov.sg/v1/transport/traffic-images",
                cap = 20,
                parse = ::parseSingapore,
                region = "apac",
                category = "traffic",
                centerLat = 1.35,
                centerLon = 103.82,
                flyHeightM = 30_000,
            ),
            CctvPack(
                key = "nzta",
                label = "New Zealand",
                credit = "Waka Kotahi NZ Transport Agency traffic cameras (CC BY 4.0)",
                url = "https://www.trafficnz.info/service/traffic/rest/4/cameras/all",
                cap = 400,
                parse = ::parseNzta,
                region = "apac",
                category = "traffic",
                centerLat = -41.2,
                centerLon = 173.0,
                flyHeightM = 1_100_000,
            ),
            CctvPack(
                key = "oregon",
                label = "Oregon",
                credit = "Oregon Department of Transportation - TripCheck",
                url = "https://tripcheck.com/Scripts/map/data/cctvinventory.js",
                cap = 1_400,
                parse = ::parseOregon,
                region = "na",
                category = "traffic",
                centerLat = 43.9,
                centerLon = -120.6,
                flyHeightM = 600_000,
            ),
            CctvPack(
                key = "usgs",
                label = "US Volcanoes",
                credit = "USGS Volcano Hazards Program Ashcam (public domain)",
                url = "https://volcview.wr.usgs.gov/ashcam-api/webcamApi/webcams",
                cap = 350,
                parse = ::parseUsgs,
                region = "na",
                category = "nature",
                centerLat = 44.0,
                centerLon = -121.5,
                flyHeightM = 1_800_000,
            ),
            CctvPack(
                key = "skyline",
                label = "SkylineWebcams",
                credit = "SkylineWebcams (skylinewebcams.com)" +
                    " - live views provided by the camera owners",
                url = "https://www.skylinewebcams.com/en/top-live-cams.html",
                cap = 200,
                parse = { emptyList() },
                region = "world",
                category = "scenic",
                centerLat = 20.0,
                centerLon = 0.0,
                flyHeightM = 1_500_000,
                deferred = true,
            ),
        )

        // ── Parsers ────────────────────────────────────────────────────────────

        private fun parseAustin(body: String): List<RawCamera> {
            val rows = JSONArray(body)
            val out = ArrayList<RawCamera>(rows.length())
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val id = row.optString("camera_id").nonBlank() ?: continue
                val image = row.optString("screenshot_address").nonBlank() ?: continue
                val point = pointFrom(row, "location") ?: continue
                val name = row.optString("location_name").trim().ifBlank { "Camera $id" }
                out += RawCamera("austin:$id", name, point[1], point[0], image)
            }
            return out
        }

        private fun parseCalgary(body: String): List<RawCamera> {
            val rows = JSONArray(body)
            val out = ArrayList<RawCamera>(rows.length())
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val image = row.nestedObject("camera_url")?.optString("url").nonBlank() ?: continue
                val point = pointFrom(row, "point") ?: continue
                val name = row.optString("camera_location").trim().ifBlank { "Camera ${i + 1}" }
                val id = image.substringAfterLast('/').substringBefore('?').ifBlank { "calgary-${i + 1}" }
                out += RawCamera("calgary:$id", name, point[1], point[0], image)
            }
            return out
        }

        private fun parseWsdot(body: String): List<RawCamera> {
            val features = JSONObject(body).optJSONArray("features") ?: return emptyList()
            val out = ArrayList<RawCamera>(features.length())
            for (i in 0 until features.length()) {
                val feature = features.optJSONObject(i) ?: continue
                val attrs = feature.optJSONObject("attributes") ?: continue
                val id = attrs.optString("CameraID").nonBlank() ?: continue
                val image = attrs.optString("ImageURL").nonBlank() ?: continue
                val geometry = feature.optJSONObject("geometry") ?: continue
                if (!geometry.has("x") || !geometry.has("y")) continue
                val (lat, lon) = mercatorToLatLon(geometry.optDouble("x"), geometry.optDouble("y"))
                val title = attrs.optString("CameraTitle").ifBlank { "Camera $id" }
                val direction = attrs.optString("CompassDirection").trim()
                val name = if (direction.isNotEmpty()) "$title ($direction)" else title
                out += RawCamera("wsdot:$id", name, lat, lon, image)
            }
            return out
        }

        private fun parseTfl(body: String): List<RawCamera> {
            val rows = JSONArray(body)
            val out = ArrayList<RawCamera>(rows.length())
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val id = row.optString("id").nonBlank() ?: continue
                val lat = row.optDouble("lat", Double.NaN)
                val lon = row.optDouble("lon", Double.NaN)
                if (lat.isNaN() || lon.isNaN()) continue
                val properties = row.optJSONArray("additionalProperties")
                val image = propertyValue(properties, "imageUrl") ?: continue
                val video = propertyValue(properties, "videoUrl")
                val name = row.optString("commonName").trim().ifBlank { "JamCam $id" }
                out += RawCamera("tfl:$id", name, lat, lon, image, video)
            }
            return out
        }

        private fun parseFinland(body: String): List<RawCamera> {
            val features = JSONObject(body).optJSONArray("features") ?: return emptyList()
            val out = ArrayList<RawCamera>(2300)
            for (i in 0 until features.length()) {
                val feature = features.optJSONObject(i) ?: continue
                val properties = feature.optJSONObject("properties") ?: continue
                // Stations that are not gathering would only serve stale frames.
                if (properties.optString("collectionStatus") != "GATHERING") continue
                val point = feature.optJSONObject("geometry")?.optJSONArray("coordinates") ?: continue
                if (point.length() < 2) continue
                val lon = point.optDouble(0, Double.NaN)
                val lat = point.optDouble(1, Double.NaN)
                if (!lat.isFinite() || !lon.isFinite()) continue
                val station = properties.optString("name").trim()
                val presets = properties.optJSONArray("presets") ?: continue
                for (j in 0 until presets.length()) {
                    val preset = presets.optJSONObject(j) ?: continue
                    if (!preset.optBoolean("inCollection", true)) continue
                    val presetId = preset.optString("id").nonBlank() ?: continue
                    // One station publishes a preset per view; the last two
                    // digits identify the view, so the cards stay distinct.
                    val name = if (station.isBlank()) {
                        "Camera $presetId"
                    } else {
                        "$station ${presetId.takeLast(2)}"
                    }
                    out += RawCamera(
                        "finland:$presetId",
                        name,
                        lat,
                        lon,
                        "https://weathercam.digitraffic.fi/$presetId.jpg",
                    )
                }
            }
            return out
        }

        private fun parseNorway(body: String): List<RawCamera> {
            val features = JSONObject(body).optJSONArray("features") ?: return emptyList()
            val out = ArrayList<RawCamera>(features.length())
            for (i in 0 until features.length()) {
                val feature = features.optJSONObject(i) ?: continue
                val properties = feature.optJSONObject("properties") ?: continue
                val image = properties.optString("stillImageUrl").nonBlank() ?: continue
                if (!image.startsWith("https://kamera.atlas.vegvesen.no/")) continue
                val point = feature.optJSONObject("geometry")?.optJSONArray("coordinates") ?: continue
                if (point.length() < 2) continue
                val lon = point.optDouble(0, Double.NaN)
                val lat = point.optDouble(1, Double.NaN)
                if (!lat.isFinite() || !lon.isFinite()) continue
                val id = properties.optString("cameraId").nonBlank()
                    ?: properties.optString("recordId").nonBlank()
                    ?: "norway-${i + 1}"
                val video = properties.optString("videoUrl").nonBlank()
                    ?.takeIf { it.startsWith("https://kamera.vegvesen.no/") }
                val place = properties.optString("description").trim()
                val facing = properties.optString("orientationDescription").trim()
                val name = when {
                    place.isNotBlank() && facing.isNotBlank() && place != facing -> "$place ($facing)"
                    place.isNotBlank() -> place
                    facing.isNotBlank() -> facing
                    else -> "Camera $id"
                }
                out += RawCamera("norway:$id", name, lat, lon, image, video)
            }
            return out
        }

        private fun parseHongKong(body: String): List<RawCamera> {
            val out = ArrayList<RawCamera>(1100)
            for (block in Regex("<image>([\\s\\S]*?)</image>").findAll(body)) {
                val xml = block.groupValues[1]
                val key = xmlTag(xml, "key") ?: continue
                val lat = xmlTag(xml, "latitude")?.toDoubleOrNull() ?: continue
                val lon = xmlTag(xml, "longitude")?.toDoubleOrNull() ?: continue
                val description = xmlTag(xml, "description").orEmpty()
                val image = xmlTag(xml, "url")
                    ?.takeIf { it.startsWith("https://tdcctv.data.one.gov.hk/") }
                    ?: "https://tdcctv.data.one.gov.hk/$key.JPG"
                out += RawCamera(
                    "hongkong:$key",
                    description.ifBlank { "Camera $key" },
                    lat,
                    lon,
                    image,
                )
            }
            return out
        }

        private fun parseDriveBc(body: String): List<RawCamera> {
            val rows = JSONArray(body)
            val out = ArrayList<RawCamera>(rows.length())
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                if (!row.optBoolean("is_on", true)) continue
                if (!row.optBoolean("should_appear", true)) continue
                val id = row.optString("id").nonBlank() ?: continue
                val path = row.optJSONObject("links")?.optString("imageDisplay").nonBlank() ?: continue
                if (!path.startsWith("/images/")) continue
                val point = row.optJSONObject("location")?.optJSONArray("coordinates") ?: continue
                if (point.length() < 2) continue
                val lon = point.optDouble(0, Double.NaN)
                val lat = point.optDouble(1, Double.NaN)
                if (!lat.isFinite() || !lon.isFinite()) continue
                val name = row.optString("name").trim()
                    .ifBlank { row.optString("caption").trim() }
                    .ifBlank { "Camera $id" }
                out += RawCamera("drivebc:$id", name, lat, lon, "https://www.drivebc.ca$path")
            }
            return out
        }

        private fun parseNsw(body: String): List<RawCamera> {
            val features = JSONObject(body).optJSONArray("features") ?: return emptyList()
            val out = ArrayList<RawCamera>(features.length())
            for (i in 0 until features.length()) {
                val feature = features.optJSONObject(i) ?: continue
                val properties = feature.optJSONObject("properties") ?: continue
                val image = properties.optString("href").nonBlank() ?: continue
                if (!image.startsWith("https://webcams.transport.nsw.gov.au/")) continue
                val point = feature.optJSONObject("geometry")?.optJSONArray("coordinates") ?: continue
                if (point.length() < 2) continue
                val lon = point.optDouble(0, Double.NaN)
                val lat = point.optDouble(1, Double.NaN)
                if (!lat.isFinite() || !lon.isFinite()) continue
                val id = feature.optString("id").nonBlank() ?: "nsw-${i + 1}"
                val name = properties.optString("title").trim().ifBlank { "Camera ${i + 1}" }
                out += RawCamera("nsw:$id", name, lat, lon, image)
            }
            return out
        }

        private fun parseA22(body: String): List<RawCamera> {
            val items = JSONObject(body).optJSONArray("Items") ?: return emptyList()
            val out = ArrayList<RawCamera>(items.length())
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                if (!item.optBoolean("Active", true)) continue
                val image = item.optString("Webcamurl").nonBlank() ?: continue
                if (!image.startsWith("https://www.autobrennero.it/WebCamImg/")) continue
                val point = item.optJSONObject("GpsPoints")?.optJSONObject("position")
                    ?: item.optJSONArray("GpsInfo")?.optJSONObject(0)
                    ?: continue
                val lat = point.optDouble("Latitude", Double.NaN)
                val lon = point.optDouble("Longitude", Double.NaN)
                if (!lat.isFinite() || !lon.isFinite()) continue
                val id = item.optString("Id").nonBlank() ?: "a22-${i + 1}"
                val name = item.optString("Shortname").trim().ifBlank { "A22 camera $id" }
                out += RawCamera("a22:$id", name, lat, lon, image)
            }
            return out
        }

        /**
         * South Tyrol's tourism webcams. The A22 motorway feed is a separate
         * pack, so its rows are excluded here even though the catalog API
         * returns them in the same page. Only feratel thumbnails are kept:
         * they are the one image host verified over HTTPS (the idm host serves
         * a certificate Android rejects).
         */
        internal fun parseOdh(body: String): List<RawCamera> {
            val items = JSONObject(body).optJSONArray("Items") ?: return emptyList()
            val out = ArrayList<RawCamera>(items.length())
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                if (!item.optBoolean("Active", true)) continue
                val source = item.optString("Source").ifBlank {
                    item.optJSONObject("_Meta")?.optString("Source").orEmpty()
                }
                if (source == "a22") continue
                val point = item.optJSONObject("GpsPoints")?.optJSONObject("position")
                    ?: item.optJSONArray("GpsInfo")?.optJSONObject(0)
                    ?: continue
                val lat = point.optDouble("Latitude", Double.NaN)
                val lon = point.optDouble("Longitude", Double.NaN)
                if (!lat.isFinite() || !lon.isFinite()) continue
                val image = odhImage(item) ?: continue
                val id = item.optString("Id").ifBlank { "odh-${i + 1}" }
                out += RawCamera("odh:$id", odhName(item), lat, lon, image)
            }
            return out
        }

        /** Iceland's Ring Road and highland camera catalog. */
        internal fun parseIceland(body: String): List<RawCamera> {
            val rows = JSONArray(body)
            val out = ArrayList<RawCamera>(rows.length())
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val image = httpsUrl(row.optString("Slod")) ?: continue
                val lat = row.optDouble("Breidd", Double.NaN)
                val lon = row.optDouble("Lengd", Double.NaN)
                if (!lat.isFinite() || !lon.isFinite()) continue
                val place = row.optString("Myndavel").trim()
                val road = row.optString("Vegheiti").trim()
                val view = row.optString("Skyring").trim()
                val name = when {
                    place.isNotBlank() && view.isNotBlank() && view != place -> "$place - $view"
                    place.isNotBlank() && road.isNotBlank() -> "$place ($road)"
                    place.isNotBlank() -> place
                    view.isNotBlank() -> view
                    road.isNotBlank() -> road
                    else -> "Iceland camera ${i + 1}"
                }
                // One station number covers several viewing directions, each
                // with its own still. The image filename is the unique key.
                val station = row.optString("Maelist_nr").ifBlank { "ice-${i + 1}" }
                val file = image.substringAfterLast('/').substringBefore('?')
                val id = if (file.isBlank()) "iceland:$station" else "iceland:$station:$file"
                out += RawCamera(id, name, lat, lon, image)
            }
            return out
        }

        /** LTA's live traffic-image snapshot, which returns raw JPEG bytes. */
        internal fun parseSingapore(body: String): List<RawCamera> {
            val items = JSONObject(body).optJSONArray("items") ?: return emptyList()
            val out = ArrayList<RawCamera>(8)
            for (i in 0 until items.length()) {
                val cameras = items.optJSONObject(i)?.optJSONArray("cameras") ?: continue
                for (j in 0 until cameras.length()) {
                    val camera = cameras.optJSONObject(j) ?: continue
                    val id = camera.optString("camera_id").ifBlank { "sg-${j + 1}" }
                    val image = httpsUrl(camera.optString("image")) ?: continue
                    val location = camera.optJSONObject("location") ?: continue
                    val lat = location.optDouble("latitude", Double.NaN)
                    val lon = location.optDouble("longitude", Double.NaN)
                    if (!lat.isFinite() || !lon.isFinite()) continue
                    out += RawCamera(
                        "singapore:$id",
                        "Singapore camera $id",
                        lat,
                        lon,
                        image,
                    )
                }
            }
            return out
        }

        /** Waka Kotahi's nationwide XML catalog; image paths are host-relative. */
        internal fun parseNzta(body: String): List<RawCamera> {
            val out = ArrayList<RawCamera>(320)
            for (block in Regex("<camera>([\\s\\S]*?)</camera>").findAll(body)) {
                val xml = block.groupValues[1]
                if (xmlTag(xml, "offline")?.equals("true", ignoreCase = true) == true) continue
                val id = xmlTag(xml, "id") ?: continue
                val lat = xmlTag(xml, "latitude")?.toDoubleOrNull() ?: continue
                val lon = xmlTag(xml, "longitude")?.toDoubleOrNull() ?: continue
                if (!lat.isFinite() || !lon.isFinite()) continue
                val path = xmlTag(xml, "imageUrl") ?: continue
                val image = httpsUrl(
                    if (path.startsWith("/")) "https://www.trafficnz.info$path" else path,
                ) ?: continue
                val name = xmlTag(xml, "name") ?: "NZTA camera $id"
                out += RawCamera("nzta:$id", name, lat, lon, image)
            }
            return out
        }

        /** ODOT TripCheck's ArcGIS camera inventory. */
        internal fun parseOregon(body: String): List<RawCamera> {
            val features = JSONObject(body).optJSONArray("features") ?: return emptyList()
            val out = ArrayList<RawCamera>(features.length())
            for (i in 0 until features.length()) {
                val feature = features.optJSONObject(i) ?: continue
                val attrs = feature.optJSONObject("attributes") ?: continue
                val lat = attrs.optDouble("latitude", Double.NaN)
                val lon = attrs.optDouble("longitude", Double.NaN)
                if (!lat.isFinite() || !lon.isFinite()) continue
                val filename = attrs.optString("filename").trim()
                if (filename.isBlank()) continue
                val image = httpsUrl("https://tripcheck.com/RoadCams/cams/$filename") ?: continue
                val cameraId = attrs.optString("cameraId").ifBlank { "or-${i + 1}" }
                // A handful of cameras publish two current images (different
                // image ids); keep both rather than silently overwriting one.
                val imageId = attrs.optString("publishedImageId").ifBlank { filename }
                val name = attrs.optString("title").trim().ifBlank { "Oregon camera $cameraId" }
                out += RawCamera("oregon:$cameraId:$imageId", name, lat, lon, image)
            }
            return out
        }

        /** USGS Ashcam webcams for Kilauea, Mauna Loa, St Helens, Yellowstone and Alaska. */
        internal fun parseUsgs(body: String): List<RawCamera> {
            val webcams = JSONObject(body).optJSONArray("webcams") ?: return emptyList()
            val out = ArrayList<RawCamera>(webcams.length())
            for (i in 0 until webcams.length()) {
                val cam = webcams.optJSONObject(i) ?: continue
                val hasImages = cam.optString("hasImages").equals("Y", ignoreCase = true) ||
                    cam.optBoolean("hasImages", false)
                if (!hasImages) continue
                val image = httpsUrl(cam.optString("currentImageUrl")) ?: continue
                val lat = cam.optDouble("latitude", Double.NaN)
                val lon = cam.optDouble("longitude", Double.NaN)
                // Some USGS rows have hasImages=Y but no position (0,0); they
                // would otherwise become pins in the Gulf of Guinea.
                if (!lat.isFinite() || !lon.isFinite() || (lat == 0.0 && lon == 0.0)) continue
                val code = cam.optString("webcamCode").ifBlank { "usgs-${i + 1}" }
                val name = cam.optString("webcamName").trim().ifBlank { "USGS $code" }
                out += RawCamera("usgs:$code", name, lat, lon, image)
            }
            return out
        }

        private fun odhImage(item: JSONObject): String? {
            val source = item.optString("Source")
            val direct = httpsUrl(item.optString("Webcamurl"))
            if (source != "feratel" && direct != null &&
                Regex("\\.(jpe?g|png)(\\?|$)", RegexOption.IGNORE_CASE).containsMatchIn(direct)
            ) {
                if (direct.startsWith("https://wtvthmb.feratel.com/")) return direct
            }
            val gallery = item.optJSONArray("ImageGallery") ?: return null
            for (i in 0 until gallery.length()) {
                val candidate = httpsUrl(gallery.optJSONObject(i)?.optString("ImageUrl").orEmpty())
                    ?: continue
                if (candidate.startsWith("https://wtvthmb.feratel.com/")) return candidate
            }
            return null
        }

        private fun odhName(item: JSONObject): String {
            val names = item.optJSONObject("Webcamname")
            for (key in listOf("en", "de", "it")) {
                val value = names?.optString(key).orEmpty().trim()
                if (value.isNotBlank()) return value
            }
            val detail = item.optJSONObject("Detail")
            for (key in listOf("en", "de", "it")) {
                val value = detail?.optJSONObject(key)?.optString("Title").orEmpty().trim()
                if (value.isNotBlank()) return value
            }
            return item.optString("Shortname").trim().ifBlank { "South Tyrol webcam" }
        }

        /** Accepts only https URLs; plain http is upgraded because the page is https. */
        private fun httpsUrl(raw: String): String? {
            var url = raw.trim()
            if (url.isBlank()) return null
            if (url.startsWith("//")) url = "https:$url"
            if (url.startsWith("http://")) url = "https://" + url.removePrefix("http://")
            return url.takeIf { it.startsWith("https://") }
        }

        private fun parseDelDOT(body: String): List<RawCamera> {
            val rows = JSONObject(body).optJSONArray("videoCameras") ?: return emptyList()
            val out = ArrayList<RawCamera>(rows.length())
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                if (!row.optBoolean("enabled", true)) continue
                if (!row.optString("status").equals("Active", ignoreCase = true)) continue
                val id = row.optString("id").nonBlank() ?: continue
                val video = row.optJSONObject("urls")?.optString("m3u8s").nonBlank()
                    // The catalog writes the https URL with an explicit :443;
                    // the default port is the same endpoint.
                    ?.replace("https://video.deldot.gov:443/", "https://video.deldot.gov/")
                    ?: continue
                // The catalog carries plain-http and https playlists; only the
                // https one can play from this app's https origin.
                if (!video.startsWith("https://video.deldot.gov/")) continue
                val lat = row.optDouble("lat", Double.NaN)
                val lon = row.optDouble("lon", Double.NaN)
                if (!lat.isFinite() || !lon.isFinite()) continue
                val title = row.optString("title").trim().ifBlank { "Camera $id" }
                // DelDOT publishes live video only, with no still frame. The
                // panel plays the HLS stream; the empty image keeps the globe
                // card a labelled LIVE card rather than a broken picture.
                out += RawCamera("deldot:$id", title, lat, lon, "", video)
            }
            return out
        }

        private fun parseCaltrans(body: String): List<RawCamera> {
            val rows = JSONObject(body).optJSONArray("data") ?: return emptyList()
            val out = ArrayList<RawCamera>(rows.length())
            for (i in 0 until rows.length()) {
                val cctv = rows.optJSONObject(i)?.optJSONObject("cctv") ?: continue
                if (!cctv.optString("inService").equals("true", ignoreCase = true)) continue
                val location = cctv.optJSONObject("location") ?: continue
                val lat = location.optString("latitude").toDoubleOrNull() ?: continue
                val lon = location.optString("longitude").toDoubleOrNull() ?: continue
                if (!lat.isFinite() || !lon.isFinite()) continue
                val imageData = cctv.optJSONObject("imageData") ?: continue
                val still = imageData.optJSONObject("static")
                    ?.optString("currentImageURL")
                    ?.takeIf { it.startsWith("https://cwwp2.dot.ca.gov/") }
                    .orEmpty()
                // Most rows publish live HLS; the rest are still-only. Keeping
                // both means a stream failure can fall back to the snapshot
                // instead of turning the camera into a dead card.
                val video = caltransStream(imageData.optString("streamingVideoURL"))
                if (still.isBlank() && video == null) continue
                val index = cctv.optString("index").ifBlank { "${i + 1}" }
                val district = location.optString("district").trim()
                val id = if (district.isBlank()) "row-${i + 1}" else "D$district:$index"
                val name = location.optString("locationName").trim()
                    .ifBlank { "Caltrans camera $id" }
                out += RawCamera("california:$id", name, lat, lon, still, video)
            }
            return out
        }

        /**
         * Normalizes a Caltrans stream URL.
         *
         * The catalog is hand-maintained: a few rows spell the scheme as
         * `ttps://`, spell out the default `:443`, or use plain http. They all
         * mean the same HTTPS endpoint, and dropping them as "not https" is
         * how those live cameras quietly became stills.
         */
        internal fun caltransStream(raw: String): String? {
            val host = "wzmedia.dot.ca.gov"
            val start = raw.indexOf(host)
            if (start < 0) return null
            // A few rows spell the default port explicitly (host:443/path), so
            // strip it before requiring the path. The scheme itself is dropped:
            // `http` and the `ttps` typo both mean the same HTTPS endpoint.
            val path = raw.substring(start + host.length)
                .removePrefix(":443")
                .trimStart('/')
                .trim()
            if (path.isBlank() || !path.contains('/')) return null
            return "https://wzmedia.dot.ca.gov/$path"
        }

        /** Reads a simple text element from one XML fragment, decoding entities. */
        private fun xmlTag(xml: String, name: String): String? {
            val match = Regex("<$name>([^<]*)</$name>").find(xml) ?: return null
            return match.groupValues[1]
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .trim()
                .ifBlank { null }
        }

        /** Reads a named entry from TfL's `additionalProperties` array. */
        private fun propertyValue(properties: JSONArray?, key: String): String? {
            if (properties == null) return null
            for (i in 0 until properties.length()) {
                val entry = properties.optJSONObject(i) ?: continue
                if (entry.optString("key") == key) {
                    return entry.optString("value").ifBlank { null }
                }
            }
            return null
        }

        /**
         * Reads a nested object that may be a real JSON object (as the Socrata
         * feeds return GeoJSON columns) or a JSON string (as other feeds embed
         * it). Assuming a single form is silent data loss: the wrong assumption
         * yields an empty pack rather than an error.
         */
        private fun JSONObject.nestedObject(key: String): JSONObject? {
            return when (val value = opt(key)) {
                is JSONObject -> value
                is String -> if (value.isBlank()) null else runCatching { JSONObject(value) }.getOrNull()
                else -> null
            }
        }

        /** `[lon, lat]` from a GeoJSON Point, whichever shape it arrives in. */
        private fun pointFrom(row: JSONObject, key: String): DoubleArray? {
            val coordinates = row.nestedObject(key)?.optJSONArray("coordinates") ?: return null
            if (coordinates.length() < 2) return null
            val lon = coordinates.optDouble(0, Double.NaN)
            val lat = coordinates.optDouble(1, Double.NaN)
            return if (lon.isFinite() && lat.isFinite()) doubleArrayOf(lon, lat) else null
        }

        /**
         * Blank-to-null. A plain `ifBlank { continue }` cannot be used here:
         * `continue` inside that inline lambda is an experimental Kotlin
         * feature this project does not enable.
         */
        private fun String?.nonBlank(): String? = if (this == null || isBlank()) null else this

        /** WSDOT geometry is EPSG:3857 metres, not degrees. */
        private fun mercatorToLatLon(x: Double, y: Double): Pair<Double, Double> {
            val lon = x / MERCATOR_ORIGIN_SHIFT * 180.0
            val lat = Math.toDegrees(
                2.0 * Math.atan(Math.exp(y / MERCATOR_ORIGIN_SHIFT * Math.PI)) - Math.PI / 2.0,
            )
            return lat to lon
        }
    }

    private fun httpGet(url: String, headers: Map<String, String> = emptyMap()): String? {
        val connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        return try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", userAgent)
            // Oregon serves its catalog as JavaScript and answers 406 to a
            // strict application/json Accept; the other feeds are JSON/XML.
            connection.setRequestProperty("Accept", "*/*")
            // Digitraffic refuses clients that do not accept gzip (HTTP 406),
            // and the large catalogs compress to a fraction of their size.
            connection.setRequestProperty("Accept-Encoding", "gzip")
            for ((name, value) in headers) connection.setRequestProperty(name, value)
            if (connection.responseCode !in 200..299) {
                null
            } else {
                val stream = if (connection.contentEncoding?.contains("gzip", ignoreCase = true) == true) {
                    GZIPInputStream(connection.inputStream)
                } else {
                    connection.inputStream
                }
                stream.bufferedReader().use { it.readText() }
            }
        } catch (error: Exception) {
            android.util.Log.w("CctvRepository", "GET failed for $url: ${error.message}")
            null
        } finally {
            connection.disconnect()
        }
    }

    /** NSW's image host needs a browser UA; every other feed gets the app's own. */
    private fun frameUserAgent(url: String): String =
        if (url.startsWith("https://webcams.transport.nsw.gov.au/")) {
            BROWSER_USER_AGENT
        } else {
            userAgent
        }

    /**
     * Fetches every pack in parallel. Catalogs fetched in sequence made
     * startup wait on each host in turn, so one slow feed delayed the rest;
     * the worker pool keeps a dead host to its own timeout. A failing pack is
     * skipped rather than failing the whole load.
     */
    internal fun loadAll(
        onPack: ((CctvPack, List<CctvCamera>) -> Unit)? = null,
    ): List<CctvCamera> {
        // Eight workers let Europe, Asia-Pacific and North America load at the
        // same time; the 12 s socket timeout bounds a dead host. Completion
        // order, rather than catalog order, is what lets the WebView show
        // cameras while slower countries are still downloading.
        // Deferred packs (SkylineWebcams) are fetched by their own repository
        // after the ordinary packs, so a first-run scrape cannot delay them.
        val packs = PACKS.filterNot { it.deferred }
        val pool = Executors.newFixedThreadPool(minOf(8, packs.size.coerceAtLeast(1)))
        return try {
            val completion = ExecutorCompletionService<Pair<CctvPack, List<CctvCamera>>>(pool)
            packs.forEach { pack ->
                completion.submit(Callable { pack to loadPack(pack) })
            }
            val all = ArrayList<CctvCamera>()
            repeat(packs.size) {
                val result = runCatching { completion.take().get() }.getOrNull()
                    ?: return@repeat
                val (pack, cameras) = result
                all += cameras
                // A UI callback must never turn one bad pack into a dead load.
                onPack?.let { callback -> runCatching { callback(pack, cameras) } }
            }
            all
        } finally {
            pool.shutdown()
        }
    }

    private fun loadPack(pack: CctvPack): List<CctvCamera> {
        val bodies = fetchPackBodies(pack)
        if (bodies.isEmpty()) {
            android.util.Log.w("CctvRepository", "pack ${pack.key} unavailable")
            return emptyList()
        }
        val parsed = bodies.flatMap { body ->
            runCatching { pack.parse(body) }
                .onFailure {
                    android.util.Log.w(
                        "CctvRepository",
                        "pack ${pack.key} parse failed: ${it.message}",
                    )
                }
                .getOrDefault(emptyList())
        }
        return parsed.take(pack.cap).map { raw ->
            CctvCamera(
                id = raw.id,
                pack = pack.key,
                name = raw.name,
                lat = raw.lat,
                lon = raw.lon,
                imageUrl = raw.imageUrl,
                credit = pack.credit,
                videoUrl = raw.videoUrl,
                region = pack.region,
                category = pack.category,
                centerLat = raw.lat,
                centerLon = raw.lon,
                flyHeightM = 2_500,
            )
        }
    }

    /**
     * Fetches a pack's primary document and any extra district documents.
     * Extra sources are fetched concurrently so California's twelve districts
     * do not turn startup into a serial download.
     */
    private fun fetchPackBodies(pack: CctvPack): List<String> {
        val urls = listOf(pack.url) + pack.extraUrls
        if (urls.size == 1) return listOfNotNull(httpGet(pack.url, pack.headers))
        val pool = Executors.newFixedThreadPool(minOf(4, urls.size))
        return try {
            val futures = urls.map { url -> pool.submit<String?> { httpGet(url, pack.headers) } }
            futures.mapNotNull { future -> runCatching { future.get() }.getOrNull() }
        } finally {
            pool.shutdown()
        }
    }

    /** Fetches a single camera frame. */
    fun fetchFrame(url: String): ByteArray? {
        // A live-only camera (DelDOT) has no still URL. URL("") throws before
        // the try block, and on a worker thread that killed the whole process.
        if (url.isBlank()) return null
        val connection = try {
            java.net.URL(url).openConnection() as java.net.HttpURLConnection
        } catch (error: Exception) {
            android.util.Log.w("CctvRepository", "frame failed for $url: ${error.message}")
            return null
        }
        return try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", frameUserAgent(url))
            connection.setRequestProperty("Cache-Control", "no-store")
            if (connection.responseCode !in 200..299) null
            else connection.inputStream.use { it.readBytes() }
        } catch (error: Exception) {
            android.util.Log.w("CctvRepository", "frame failed for $url: ${error.message}")
            null
        } finally {
            connection.disconnect()
        }
    }
}

/**
 * True when a camera is expected to show a feed rather than only a picture.
 *
 * A page URL used to imply a stream. Webcamtaxi is the first pack where it does
 * not: the directory lists cameras whose page carries no player at all, and
 * those are pinned with their thumbnail and counted as stills.
 */
val CctvCamera.isLive: Boolean
    get() = !videoUrl.isNullOrBlank() || (pageUrl != null && pack != "webcamtaxi")

/**
 * Whether an ops-wall tile can play the camera. The wall uses ExoPlayer and the
 * MJPEG player only; a Webcamtaxi feed is a WebView embed in the main panel, so
 * its tiles would just show the still and displace a camera that does play.
 * Skyline is the other side of that: it has no URL until its page is resolved,
 * which the wall's own Skyline branch does, so it counts here.
 */
val CctvCamera.playsInWall: Boolean
    get() = pack != "webcamtaxi" &&
        (!videoUrl.isNullOrBlank() || (pack == "skyline" && !pageUrl.isNullOrBlank()))
