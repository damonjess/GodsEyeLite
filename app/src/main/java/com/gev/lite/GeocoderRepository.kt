package com.gev.lite

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Keyless global place search for the command panel.
 *
 * Photon (Komoot's OSM geocoder) is asked first because its GeoJSON carries
 * both the label hierarchy and an optional extent, which lets a result land at
 * a sensible camera height. When Photon is down, rate-limited or returns
 * nothing, Open-Meteo's geocoding API is the fallback; its feature codes give
 * the same coarse height classes.
 *
 * Results are normalized to a flat JSONArray of
 * `{name, subtitle, kind, lat, lon, heightM, source}` so the WebView never has
 * to know either provider's schema. Repeated queries are served from a small
 * in-memory cache: the search box asks as the user types, and a debounce alone
 * would still put three requests on the wire per word.
 */
class GeocoderRepository(
    private val fetch: (url: String, headers: Map<String, String>) -> String? = ::httpGet,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private data class Entry(val results: JSONArray, val atMs: Long)

    // Access-ordered so the least recently used query is evicted first.
    private val cache = LinkedHashMap<String, Entry>(16, 0.75f, true)
    private val lock = Any()

    /**
     * @return up to 6 normalized places; empty for blank/1-character queries,
     *   provider failures and malformed payloads. Never throws.
     */
    fun search(query: String): JSONArray {
        val key = query.trim().lowercase()
        if (key.length < 2) return JSONArray()

        synchronized(lock) {
            val cached = cache[key]
            if (cached != null) {
                if (now() - cached.atMs <= CACHE_TTL_MS) return JSONArray(cached.results.toString())
                cache.remove(key)
            }
        }

        val encoded = URLEncoder.encode(key, Charsets.UTF_8.name())
        var results = parsePhoton(fetch(PHOTON_URL.format(encoded), HEADERS))
        if (results.length() == 0) {
            results = parseOpenMeteo(fetch(OPEN_METEO_URL.format(encoded), HEADERS))
        }

        synchronized(lock) {
            cache[key] = Entry(JSONArray(results.toString()), now())
            while (cache.size > CACHE_MAX) {
                val oldest = cache.keys.firstOrNull() ?: break
                cache.remove(oldest)
            }
        }
        return results
    }

    // ── Photon ────────────────────────────────────────────────────────────────

    private fun parsePhoton(body: String?): JSONArray {
        val out = JSONArray()
        if (body.isNullOrBlank()) return out
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return out
        val features = root.optJSONArray("features") ?: return out
        val seen = mutableSetOf<String>()

        for (i in 0 until features.length()) {
            val feature = features.optJSONObject(i) ?: continue
            val geometry = feature.optJSONObject("geometry") ?: continue
            val coordinates = geometry.optJSONArray("coordinates") ?: continue
            if (coordinates.length() < 2) continue
            // GeoJSON order: [longitude, latitude].
            val lon = coordinates.optDouble(0, Double.NaN)
            val lat = coordinates.optDouble(1, Double.NaN)
            if (!validPoint(lat, lon)) continue

            val properties = feature.optJSONObject("properties") ?: JSONObject()
            val name = clean(properties.optString("name"))
            if (name.isEmpty()) continue
            val kind = clean(properties.optString("osm_value"))
                .ifBlank { clean(properties.optString("type")) }
                .lowercase()
                .ifBlank { "place" }
            if (!seen.add(dedupeKey(name, lat, lon))) continue
            val extent = properties.optJSONArray("extent")?.let(::extentOf)
            out.put(
                result(
                    name = name,
                    subtitle = subtitleOf(properties, name),
                    kind = kind,
                    lat = lat,
                    lon = lon,
                    heightM = heightFor(kind, extent),
                    source = "photon",
                ),
            )
        }
        return out
    }

    private fun subtitleOf(properties: JSONObject, name: String): String {
        val seen = mutableSetOf(name.lowercase())
        val parts = mutableListOf<String>()
        for (field in listOf("city", "state", "country")) {
            val part = clean(properties.optString(field))
            if (part.isEmpty() || !seen.add(part.lowercase())) continue
            parts += part
        }
        return parts.joinToString(", ")
    }

    /** Photon `extent` is [minLon, maxLat, maxLon, minLat]. */
    private fun extentOf(array: JSONArray): DoubleArray? {
        if (array.length() < 4) return null
        val values = DoubleArray(4) { array.optDouble(it, Double.NaN) }
        if (values.any { !it.isFinite() }) return null
        return values
    }

    // ── Open-Meteo ────────────────────────────────────────────────────────────

    private fun parseOpenMeteo(body: String?): JSONArray {
        val out = JSONArray()
        if (body.isNullOrBlank()) return out
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return out
        val results = root.optJSONArray("results") ?: return out
        val seen = mutableSetOf<String>()

        for (i in 0 until results.length()) {
            val entry = results.optJSONObject(i) ?: continue
            val name = clean(entry.optString("name"))
            val lat = entry.optDouble("latitude", Double.NaN)
            val lon = entry.optDouble("longitude", Double.NaN)
            if (name.isEmpty() || !validPoint(lat, lon)) continue

            val subtitle = listOf("admin1", "country")
                .map { clean(entry.optString(it)) }
                .filter { it.isNotEmpty() && it.lowercase() != name.lowercase() }
                .distinctBy { it.lowercase() }
                .joinToString(", ")
            if (!seen.add(dedupeKey(name, lat, lon))) continue
            val code = clean(entry.optString("feature_code"))
            out.put(
                result(
                    name = name,
                    subtitle = subtitle,
                    kind = code.lowercase().ifBlank { "place" },
                    lat = lat,
                    lon = lon,
                    heightM = heightForFeatureCode(code),
                    source = "open-meteo",
                ),
            )
        }
        return out
    }

    private fun heightForFeatureCode(code: String): Double {
        val upper = code.uppercase()
        return when {
            upper == "AIRP" -> 5_000.0
            upper.startsWith("PPL") -> CITY_HEIGHT_M
            upper.startsWith("ADM") || upper.startsWith("PCL") -> REGION_HEIGHT_M
            else -> 12_000.0
        }
    }

    // ── Shared ────────────────────────────────────────────────────────────────

    private fun heightFor(kind: String, extent: DoubleArray?): Double {
        val base = when (kind) {
            in COUNTRY_KINDS -> REGION_HEIGHT_M
            in CITY_KINDS -> CITY_HEIGHT_M
            else -> AIRPORT_HEIGHT_M
        }
        val span = extent?.let(::extentSpanMeters) ?: return base
        if (!span.isFinite() || span <= 1.0) return base
        // Cover the whole footprint without zooming so far out that a single
        // airport becomes a dot: the base class sets the floor and the region
        // class sets the ceiling, even when OSM's extent is unusually wide.
        return minOf(REGION_HEIGHT_M, maxOf(base, span * 1.6))
    }

    private fun extentSpanMeters(extent: DoubleArray): Double {
        val minLon = extent[0]
        val maxLat = extent[1]
        val maxLon = extent[2]
        val minLat = extent[3]
        if (maxLon < minLon || maxLat < minLat) return 0.0
        val midLat = Math.toRadians((minLat + maxLat) / 2)
        val latSpan = (maxLat - minLat) * METERS_PER_DEGREE
        val lonSpan = (maxLon - minLon) * METERS_PER_DEGREE * kotlin.math.cos(midLat)
        return maxOf(latSpan, lonSpan)
    }

    private fun result(
        name: String,
        subtitle: String,
        kind: String,
        lat: Double,
        lon: Double,
        heightM: Double,
        source: String,
    ): JSONObject = JSONObject()
        .put("name", name)
        .put("subtitle", subtitle)
        .put("kind", kind)
        .put("lat", lat)
        .put("lon", lon)
        .put("heightM", heightM)
        .put("source", source)

    /** Photon can return the same place twice (one node, one way). */
    private fun dedupeKey(name: String, lat: Double, lon: Double): String {
        val latKey = Math.round(lat * 1000)
        val lonKey = Math.round(lon * 1000)
        return name.lowercase() + "|" + latKey + "," + lonKey
    }

    private fun validPoint(lat: Double, lon: Double): Boolean =
        lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0

    private fun clean(value: String): String = value.trim().replace(Regex("\\s+"), " ")

    private companion object {
        const val PHOTON_URL = "https://photon.komoot.io/api?q=%s&limit=6&lang=en"
        const val OPEN_METEO_URL =
            "https://geocoding-api.open-meteo.com/v1/search?name=%s&count=6&language=en&format=json"
        const val USER_AGENT = "GodsEyeLite/1.0 (Android; contact: dev@godseye-lite.app)"
        const val TIMEOUT_MS = 8_000
        const val CACHE_TTL_MS = 30 * 60 * 1000L
        const val CACHE_MAX = 100
        const val METERS_PER_DEGREE = 111_320.0
        const val AIRPORT_HEIGHT_M = 4_000.0
        const val CITY_HEIGHT_M = 22_000.0
        const val REGION_HEIGHT_M = 180_000.0

        val HEADERS = mapOf("Accept" to "application/json")
        val COUNTRY_KINDS = setOf(
            "country", "state", "region", "province", "county", "continent",
            "archipelago", "administrative", "state_district",
        )
        val CITY_KINDS = setOf(
            "city", "town", "village", "hamlet", "municipality", "district",
            "suburb", "borough", "locality", "neighbourhood", "quarter",
        )
    }
}

private fun httpGet(url: String, headers: Map<String, String>): String? {
    var connection: HttpURLConnection? = null
    return try {
        connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 8_000
        connection.readTimeout = 8_000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty(
            "User-Agent",
            "GodsEyeLite/1.0 (Android; contact: dev@godseye-lite.app)",
        )
        for ((key, value) in headers) connection.setRequestProperty(key, value)
        if (connection.responseCode !in 200..299) return null
        connection.inputStream.bufferedReader().use { it.readText() }
    } catch (_: Exception) {
        null
    } finally {
        connection?.disconnect()
    }
}
