package com.gev.lite

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.cos
import kotlin.math.sin

/**
 * SkylineWebcams is a public tourism-webcam site without a JSON catalog.
 *
 * Two things make it different from the other camera packs:
 *  - Listing pages carry titles, page paths and poster images, but no
 *    coordinates. Coordinates are resolved once per city through the existing
 *    GeocoderRepository (with a bundled city table for the initial catalogue)
 *    and then cached with the catalog.
 *  - Detail pages contain a short-lived `source: "livee.m3u8?a=...` token.
 *    The stream host serves `live.m3u8`, not `livee.m3u8`; the latter is an
 *    anti-scraper trap. The token is resolved only when a camera is opened.
 *
 * The catalog is fetched at most once every seven days. A normal launch does
 * no Skyline scraping or geocoding at all.
 */
internal class SkylineRepository(
    private val cacheFile: File,
    private val geocoder: GeocoderRepository = GeocoderRepository(),
    private val fetch: (url: String, headers: Map<String, String>) -> String? = ::httpGet,
    private val now: () -> Long = System::currentTimeMillis,
    seedJson: String? = null,
) {
    data class SkylineCard(
        val id: String,
        val name: String,
        val pageUrl: String,
        val imageUrl: String,
        val countrySlug: String,
        val countryLabel: String,
        val countryLat: Double,
        val countryLon: Double,
        val area: String,
        val city: String,
        val region: String,
        val featured: Boolean = false,
    )

    private data class Country(
        val slug: String,
        val label: String,
        val region: String,
        val lat: Double,
        val lon: Double,
    )

    private data class Point(val lat: Double, val lon: Double)

    private data class Seed(
        val cities: Map<String, Point>,
        val countries: Map<String, Point>,
    )

    private val seed: Seed = parseSeed(seedJson)

    /**
     * Fetches (or loads) the normalized catalog. A cache hit is completely
     * offline; a miss crawls every country listing and geocodes only cities
     * that are not covered by the bundled city table.
     */
    fun load(): List<CctvCamera> {
        readCache()?.let {
            Log.i(TAG, "cache hit: ${it.size} cameras")
            return it
        }

        val cards = crawl()
        if (cards.isEmpty()) {
            Log.w(TAG, "no catalog cards parsed")
            return emptyList()
        }
        Log.i(TAG, "catalog: ${cards.size} cards")
        val cameras = materialize(cards)
        writeCache(cameras)
        return cameras
    }

    /**
     * Resolves a fresh stream token. Must be called immediately before
     * playback: the token is short-lived. `livee.m3u8` is deliberately
     * rewritten to `live.m3u8` because the former points at a copyright
     * warning stream.
     */
    fun resolveStream(pageUrl: String): String? {
        if (!pageUrl.startsWith("https://www.skylinewebcams.com/en/webcam/")) return null
        val html = fetch(pageUrl, PAGE_HEADERS) ?: return null
        val source = Regex(
            "source\\s*:\\s*[\"']([^\"']*livee?\\.m3u8[^\"']*)[\"']",
            RegexOption.IGNORE_CASE,
        ).find(html)?.groupValues?.get(1) ?: return null
        return rewriteSource(source)
    }

    internal fun rewriteSource(source: String): String? {
        val token = Regex("[?&]a=([A-Za-z0-9._~-]+)").find(source)
            ?.groupValues?.get(1)
            ?: return null
        return "$STREAM_ORIGIN/live.m3u8?a=$token"
    }

    internal fun parseCards(html: String): List<SkylineCard> = parseCards(html, COUNTRIES)

    private fun parseCards(html: String, countries: List<Country>): List<SkylineCard> {
        val out = LinkedHashMap<String, SkylineCard>()
        for (match in CARD_REGEX.findAll(html)) {
            val image = decode(match.groupValues[1])
            if (!image.startsWith("https://cdn.skylinewebcams.com/")) continue
            val href = decode(match.groupValues[2])
            val pageUrl = when {
                href.startsWith("https://www.skylinewebcams.com/en/webcam/") -> href
                href.startsWith("/en/webcam/") -> "$SITE$href"
                else -> continue
            }.substringBefore('#').substringBefore('?')
            if (!pageUrl.startsWith("$SITE/en/webcam/")) continue
            val path = pageUrl.substringAfter("$SITE/en/webcam/").removeSuffix(".html")
            val parts = path.split('/').filter { it.isNotBlank() }
            // country/region/city/camera.html is the normal shape. A city page
            // itself is not a camera card and is skipped.
            if (parts.size < 4) continue
            val country = countries.firstOrNull { it.slug == parts[0] } ?: continue
            val area = parts[1]
            val city = parts[parts.size - 2]
            val id = "skyline:$path"
            val card = SkylineCard(
                id = id,
                name = decode(match.groupValues[3]),
                pageUrl = pageUrl,
                imageUrl = image,
                countrySlug = country.slug,
                countryLabel = country.label,
                countryLat = country.lat,
                countryLon = country.lon,
                area = area,
                city = city,
                region = country.region,
            )
            out.putIfAbsent(id, card)
        }
        return out.values.toList()
    }

    private fun parseCountries(html: String): List<Country> {
        val out = LinkedHashMap<String, Country>()
        for (menu in COUNTRY_MENU_REGEX.findAll(html)) {
            val region = when (menu.groupValues[1].trim().uppercase()) {
                "AMERICAS" -> "na"
                "EUROPE" -> "europe"
                "ASIA", "OCEANIA" -> "apac"
                else -> "world"
            }
            for (link in COUNTRY_LINK_REGEX.findAll(menu.groupValues[2])) {
                val slug = link.groupValues[1]
                val label = decode(link.groupValues[2])
                val center = seed.countries[slug] ?: Point(0.0, 0.0)
                out.putIfAbsent(
                    slug,
                    Country(slug, label, region, center.lat, center.lon),
                )
            }
        }
        return out.values.toList()
    }

    private fun crawl(): List<SkylineCard> {
        val index = fetch(COUNTRIES_INDEX, PAGE_HEADERS)
        val countries = index
            ?.let(::parseCountries)
            .orEmpty()
            .ifEmpty {
                Log.w(TAG, "country index unavailable, using fallback list")
                COUNTRIES
            }
        val pages = buildList {
            add(TOP_PAGE)
            for (country in countries) add("$SITE/en/webcam/${country.slug}.html")
        }
        // The site returns HTTP 429 when country pages are fetched in
        // parallel. Country pages are therefore read one at a time, with a
        // small pause and retries, so one throttled page cannot silently
        // remove a country from the pack.
        val cards = LinkedHashMap<String, SkylineCard>()
        for ((index, page) in pages.withIndex()) {
            val html = fetchPage(page)
            if (html.isNullOrBlank()) {
                Log.w(TAG, "listing unavailable: $page")
            } else {
                val featured = page == TOP_PAGE
                for (card in parseCards(html, countries)) {
                    cards.putIfAbsent(
                        card.id,
                        if (featured) card.copy(featured = true) else card,
                    )
                }
            }
            if (index < pages.lastIndex) Thread.sleep(PAGE_DELAY_MS)
        }
        return cards.values.toList()
    }

    private fun fetchPage(page: String): String? {
        repeat(PAGE_RETRIES) { attempt ->
            val html = fetch(page, PAGE_HEADERS)
            if (!html.isNullOrBlank()) return html
            if (attempt < PAGE_RETRIES - 1) Thread.sleep(RETRY_DELAY_MS * (attempt + 1))
        }
        return null
    }

    private fun materialize(cards: List<SkylineCard>): List<CctvCamera> {
        val byCity = cards.groupBy(::cityKey)
        val points = resolveCityPoints(cards)
        val out = ArrayList<CctvCamera>(cards.size)
        for ((key, cityCards) in byCity) {
            val point = points[key] ?: continue
            val ordered = cityCards.sortedBy { it.id }
            for ((index, card) in ordered.withIndex()) {
                // Skyline's HTML has no camera coordinates. City centres are
                // resolved once; a tiny deterministic spiral stops same-city
                // pins from hiding each other.
                val jitter = if (ordered.size == 1) 0.0 else SPIRAL_RADIUS
                val angle = index * GOLDEN_ANGLE
                val lat = (point.lat + jitter * cos(angle)).coerceIn(-89.9, 89.9)
                val lon = (
                    point.lon + jitter * sin(angle) /
                        maxOf(0.2, cos(Math.toRadians(point.lat)))
                    ).coerceIn(-179.9, 179.9)
                out += CctvCamera(
                    id = card.id,
                    pack = PACK_KEY,
                    name = card.name,
                    lat = lat,
                    lon = lon,
                    imageUrl = card.imageUrl,
                    credit = CREDIT,
                    videoUrl = null,
                    region = card.region,
                    category = "scenic",
                    centerLat = lat,
                    centerLon = lon,
                    flyHeightM = 2_500,
                    pageUrl = card.pageUrl,
                )
            }
        }
        return out
    }

    private fun resolveCityPoints(cards: List<SkylineCard>): Map<String, Point> {
        val cityCards = cards.groupBy(::cityKey)
        val points = ConcurrentHashMap<String, Point>()
        // The bundled table covers the initial crawl, so opening the pack does
        // not depend on hundreds of geocoder calls. New cities still fall back
        // to the existing GeocoderRepository.
        for (key in cityCards.keys) seed.cities[key]?.let { points[key] = it }
        val missing = cityCards.filterKeys { points[it] == null }
        if (missing.isEmpty()) {
            return cityCards.keys.associateWith { key ->
                points[key] ?: cityCards.getValue(key).first().let {
                    Point(it.countryLat, it.countryLon)
                }
            }
        }

        val pool = Executors.newFixedThreadPool(minOf(3, missing.size))
        return try {
            val futures = missing.map { (key, group) ->
                pool.submit<Pair<String, Point?>> {
                    val first = group.first()
                    val cityLabel = first.city.replace('-', ' ')
                    val areaLabel = first.area.replace('-', ' ')
                    // "milano, Italy" resolves to a tiny Umbrian village in
                    // Open-Meteo's ranking. The listing path's admin area
                    // (lombardia) disambiguates the intended city. Fall back
                    // to the plain city/country query for paths where the
                    // area wording is not recognized by the provider.
                    val queries = buildList {
                        if (areaLabel.isNotBlank() && areaLabel != cityLabel) {
                            add("$cityLabel, $areaLabel, ${first.countryLabel}")
                        }
                        add("$cityLabel, ${first.countryLabel}")
                    }
                    val row = queries.asSequence()
                        .mapNotNull { query ->
                            runCatching { geocoder.search(query) }
                                .getOrElse { JSONArray() }
                                .firstMatching(first.countryLabel)
                        }
                        .firstOrNull()
                    val lat = row?.optDouble("lat", Double.NaN) ?: Double.NaN
                    val lon = row?.optDouble("lon", Double.NaN) ?: Double.NaN
                    val point = if (lat.isFinite() && lon.isFinite()) {
                        Point(lat, lon)
                    } else {
                        Log.w(TAG, "geocode miss: $cityLabel, ${first.countryLabel}")
                        Point(first.countryLat, first.countryLon)
                    }
                    key to point
                }
            }
            for (future in futures) {
                val (key, point) = runCatching { future.get() }.getOrNull() ?: continue
                if (point != null) points[key] = point
            }
            cityCards.keys.associateWith { key ->
                points[key] ?: cityCards.getValue(key).first().let {
                    Point(it.countryLat, it.countryLon)
                }
            }
        } finally {
            pool.shutdown()
        }
    }

    private fun readCache(): List<CctvCamera>? {
        if (!cacheFile.isFile) return null
        return runCatching {
            val root = JSONObject(cacheFile.readText())
            if (root.optInt("version", 0) != CACHE_VERSION) return null
            if (now() - root.optLong("fetchedAt", 0L) > CACHE_TTL_MS) return null
            val rows = root.optJSONArray("cameras") ?: return null
            val out = ArrayList<CctvCamera>(rows.length())
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val id = row.optString("id")
                val name = row.optString("name")
                val pageUrl = row.optString("pageUrl")
                val imageUrl = row.optString("imageUrl")
                if (id.isBlank() || name.isBlank() || pageUrl.isBlank() || imageUrl.isBlank()) {
                    continue
                }
                val region = row.optString("region").ifBlank { "europe" }
                val lat = row.optDouble("lat", Double.NaN)
                val lon = row.optDouble("lon", Double.NaN)
                if (!lat.isFinite() || !lon.isFinite()) continue
                out += CctvCamera(
                    id = id,
                    pack = PACK_KEY,
                    name = name,
                    lat = lat,
                    lon = lon,
                    imageUrl = imageUrl,
                    credit = CREDIT,
                    videoUrl = null,
                    region = region,
                    category = "scenic",
                    centerLat = lat,
                    centerLon = lon,
                    flyHeightM = 2_500,
                    pageUrl = pageUrl,
                )
            }
            out.takeIf { it.isNotEmpty() }
        }.getOrElse {
            Log.w(TAG, "cache unreadable: ${it.message}")
            null
        }
    }

    private fun JSONArray.firstMatching(country: String): JSONObject? {
        for (i in 0 until length()) {
            val row = optJSONObject(i) ?: continue
            if (row.optString("subtitle").contains(country, ignoreCase = true)) return row
        }
        return null
    }

    private fun writeCache(cameras: List<CctvCamera>) {
        if (cameras.isEmpty()) return
        runCatching {
            val rows = JSONArray()
            for (camera in cameras) {
                rows.put(
                    JSONObject()
                        .put("id", camera.id)
                        .put("name", camera.name)
                        .put("lat", camera.lat)
                        .put("lon", camera.lon)
                        .put("imageUrl", camera.imageUrl)
                        .put("pageUrl", camera.pageUrl)
                        .put("region", camera.region),
                )
            }
            val root = JSONObject()
                .put("version", CACHE_VERSION)
                .put("fetchedAt", now())
                .put("cameras", rows)
            cacheFile.parentFile?.mkdirs()
            val temp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
            temp.writeText(root.toString())
            if (!temp.renameTo(cacheFile)) {
                cacheFile.writeText(root.toString())
                temp.delete()
            }
        }.onFailure { Log.w(TAG, "cache write failed: ${it.message}") }
    }

    private fun parseSeed(json: String?): Seed {
        if (json.isNullOrBlank()) return Seed(emptyMap(), emptyMap())
        return runCatching {
            val root = JSONObject(json)
            fun read(section: String): Map<String, Point> {
                val objectRows = root.optJSONObject(section) ?: return emptyMap()
                val out = LinkedHashMap<String, Point>()
                for (key in objectRows.keys()) {
                    val row = objectRows.optJSONArray(key) ?: continue
                    val lat = row.optDouble(0, Double.NaN)
                    val lon = row.optDouble(1, Double.NaN)
                    if (lat.isFinite() && lon.isFinite()) out[key] = Point(lat, lon)
                }
                return out
            }
            Seed(read("cities"), read("countries"))
        }.getOrElse {
            Log.w(TAG, "city seed unreadable: ${it.message}")
            Seed(emptyMap(), emptyMap())
        }
    }

    private fun cityKey(card: SkylineCard): String =
        "${card.countrySlug}/${card.area}/${card.city}"

    private companion object {
        const val TAG = "SkylineRepository"
        const val PACK_KEY = "skyline"
        const val CREDIT =
            "SkylineWebcams (skylinewebcams.com) - live views provided by the camera owners"
        const val SITE = "https://www.skylinewebcams.com"
        const val STREAM_ORIGIN = "https://hd-auth.skylinewebcams.com"
        const val COUNTRIES_INDEX = "$SITE/en/webcam.html"
        const val TOP_PAGE = "$SITE/en/top-live-cams.html"
        const val CACHE_VERSION = 6
        const val CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000
        const val PAGE_RETRIES = 3
        const val PAGE_DELAY_MS = 140L
        const val RETRY_DELAY_MS = 800L
        const val SPIRAL_RADIUS = 0.003
        const val GOLDEN_ANGLE = 2.399963229728653
        internal const val USER_AGENT = SKYLINE_USER_AGENT

        val PAGE_HEADERS = mapOf(
            "Accept" to "text/html,application/xhtml+xml",
            "Accept-Language" to "en",
        )

        /** Only used when the country index cannot be fetched. */
        val COUNTRIES = listOf(
            Country("italia", "Italy", "europe", 42.8, 12.5),
            Country("espana", "Spain", "europe", 40.4, -3.7),
            Country("united-kingdom", "United Kingdom", "europe", 54.0, -2.0),
            Country("ellada", "Greece", "europe", 39.0, 22.0),
            Country("united-states", "United States", "na", 39.8, -98.6),
            Country("japan", "Japan", "apac", 36.2, 138.3),
        )

        val CARD_REGEX = Regex(
            "<div class=\"cam\">[\\s\\S]*?<img src=\"([^\"]+)\"[^>]*>" +
                "[\\s\\S]*?<a class=\"cam-title\" href=\"([^\"]+)\">([^<]+)</a>",
        )

        val COUNTRY_MENU_REGEX = Regex(
            "<h2 class=\"menu-nm\">([^<]+)</h2><div class=\"menu-list\">([\\s\\S]*?)</div>",
        )

        val COUNTRY_LINK_REGEX = Regex(
            "href=\"/en/webcam/([a-z0-9-]+)\\.html\">([^<]+)</a>",
        )

        fun decode(value: String): String = value
            .replace("&amp;", "&")
            .replace("&#039;", "'")
            .replace("&quot;", "\"")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .trim()
    }
}

private const val SKYLINE_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

private fun httpGet(url: String, headers: Map<String, String>): String? {
    var connection: HttpURLConnection? = null
    return try {
        connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 12_000
        connection.readTimeout = 12_000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", SKYLINE_USER_AGENT)
        for ((key, value) in headers) connection.setRequestProperty(key, value)
        if (connection.responseCode !in 200..299) {
            Log.w(TAG, "$url returned HTTP ${connection.responseCode}")
            null
        } else {
            connection.inputStream.bufferedReader().use { it.readText() }
        }
    } catch (error: Exception) {
        Log.w(TAG, "GET failed for $url: ${error.message}")
        null
    } finally {
        connection?.disconnect()
    }
}

private const val TAG = "SkylineRepository"
