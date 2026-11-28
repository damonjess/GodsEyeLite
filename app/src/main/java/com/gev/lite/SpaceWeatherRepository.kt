package com.gev.lite

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream

/**
 * Keyless NOAA SWPC space weather for the aurora layer.
 *
 * Three public feeds are fetched in parallel and combined into one compact
 * payload:
 *
 *  - [OVATION_URL] is the 1° aurora probability grid. The upstream document is
 *    ~900 KB of JSON for 65,160 cells; gzip takes it to ~160 KB and the grid is
 *    filtered to cells with `prob >= 4` before it ever reaches the WebView.
 *  - [KP_URL] carries the planetary K index. SWPC currently serves an array of
 *    objects but has served (and may serve again) a header row followed by
 *    arrays, so both shapes are accepted.
 *  - [SCALES_URL] carries the NOAA G/S/R storm scales; key "0" is "now".
 *
 * A single unreachable feed must not blank the layer: whatever parsed is
 * returned, and only a total failure yields null. The combined answer is
 * cached for five minutes, matching NOAA's own max-age and OVATION cadence.
 */
class SpaceWeatherRepository(
    private val fetch: (url: String, headers: Map<String, String>) -> String? = ::httpGet,
    private val now: () -> Long = System::currentTimeMillis,
) {
    internal data class Ovation(
        val obsTime: String,
        val forecastTime: String,
        val cells: JSONArray,
        val maxProb: Int,
        val northMax: Int,
        val southMax: Int,
    )

    internal data class KpData(
        val latest: Double,
        val time: String,
        val history: List<Double>,
    )

    internal data class ScaleLevel(val scale: Int, val text: String)

    internal data class StormScales(
        val g: ScaleLevel,
        val s: ScaleLevel,
        val r: ScaleLevel,
    )

    private data class Cached(val atMs: Long, val payload: String)

    @Volatile
    private var cache: Cached? = null

    /**
     * Combined space-weather JSON, or null when every feed failed. A partial
     * answer still contains the fields that loaded; `cells` is always present
     * so the globe can treat a missing grid as an empty one.
     */
    fun load(): String? {
        val cached = cache
        if (cached != null && now() - cached.atMs < CACHE_TTL_MS) return cached.payload

        val bodies = fetchAll()
        val payload = combine(bodies) ?: return null
        val text = payload.toString()
        cache = Cached(now(), text)
        return text
    }

    private fun fetchAll(): Map<String, String?> {
        val pool = Executors.newFixedThreadPool(URLS.size)
        return try {
            val futures = URLS.map { url ->
                url to pool.submit<String?> { fetch(url, HEADERS) }
            }
            futures.associate { (url, future) ->
                url to runCatching { future.get() }.getOrNull()
            }
        } finally {
            pool.shutdown()
        }
    }

    private fun combine(bodies: Map<String, String?>): JSONObject? {
        // A malformed document is the same as an unavailable one. Reading a
        // feed must never throw on the worker thread.
        val ovation = bodies[OVATION_URL]?.let { body ->
            runCatching { parseOvation(body) }.getOrNull()
        }
        val kp = bodies[KP_URL]?.let { body ->
            runCatching { parseKp(body) }.getOrNull()
        }
        val scales = bodies[SCALES_URL]?.let { body ->
            runCatching { parseScales(body) }.getOrNull()
        }
        if (ovation == null && kp == null && scales == null) return null

        val out = JSONObject()
        val cells = ovation?.cells ?: JSONArray()
        out.put("cells", cells)
        if (ovation != null) {
            out.put("obsTime", ovation.obsTime)
            out.put("forecastTime", ovation.forecastTime)
            out.put("maxProb", ovation.maxProb)
            out.put("northMax", ovation.northMax)
            out.put("southMax", ovation.southMax)
        }
        if (kp != null) {
            out.put("kp", Math.round(kp.latest * 100) / 100.0)
            out.put("kpTime", kp.time)
            val history = JSONArray()
            for (value in kp.history) history.put(Math.round(value * 100) / 100.0)
            out.put("kpHistory", history)
        }
        if (scales != null) {
            out.put(
                "scales",
                JSONObject()
                    .put("g", scales.g.scale).put("gText", scales.g.text)
                    .put("s", scales.s.scale).put("sText", scales.s.text)
                    .put("r", scales.r.scale).put("rText", scales.r.text),
            )
        }
        return out
    }

    // ── OVATION aurora grid ────────────────────────────────────────────────────

    /**
     * Parses the OVATION grid into `[lon, lat, prob]` triples.
     *
     * NOAA longitudes run 0..359 east and probabilities are 0..100. Everything
     * below [MIN_PROB] is dropped: in quiet conditions it is most of the grid,
     * and those cells are invisible in the rendered curtain anyway.
     */
    internal fun parseOvation(body: String): Ovation? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val coordinates = root.optJSONArray("coordinates") ?: return null
        val cells = JSONArray()
        var maxProb = 0
        var northMax = 0
        var southMax = 0

        for (i in 0 until coordinates.length()) {
            val cell = coordinates.optJSONArray(i) ?: continue
            if (cell.length() < 3) continue
            val lon = number(cell.opt(0)) ?: continue
            val lat = number(cell.opt(1)) ?: continue
            val prob = number(cell.opt(2)) ?: continue
            if (!lon.isFinite() || !lat.isFinite() || !prob.isFinite()) continue
            if (lat < -90.0 || lat > 90.0) continue
            val probability = Math.round(prob).toInt()
            if (probability < MIN_PROB) continue

            // The grid is east longitude; normalize a stray negative value so
            // the texture always lands in 0..359.
            val longitude = ((Math.round(lon).toInt() % 360) + 360) % 360
            val latitude = Math.round(lat).toInt()

            cells.put(JSONArray().put(longitude).put(latitude).put(probability))
            if (probability > maxProb) maxProb = probability
            if (latitude >= 0) {
                if (probability > northMax) northMax = probability
            } else if (probability > southMax) {
                southMax = probability
            }
        }

        return Ovation(
            obsTime = root.optString("Observation Time").trim(),
            forecastTime = root.optString("Forecast Time").trim(),
            cells = cells,
            maxProb = maxProb,
            northMax = northMax,
            southMax = southMax,
        )
    }

    // ── Planetary K index ──────────────────────────────────────────────────────

    /**
     * Accepts both Kp shapes: the current array of objects
     * (`{time_tag, Kp, ...}`) and the legacy header row plus arrays
     * (`[time_tag, Kp, a_running, station_count]`). Non-numeric and null
     * readings are skipped, so the latest reading is the last finite one.
     */
    internal fun parseKp(body: String): KpData? {
        val root = runCatching { JSONArray(body) }.getOrNull() ?: return null
        val readings = ArrayList<KpReading>()
        var objectRows = 0

        for (i in 0 until root.length()) {
            val row = root.optJSONObject(i) ?: continue
            objectRows++
            val (time, value) = reading(time = row.optString("time_tag"), value = row.opt("Kp"))
            if (value != null) readings += KpReading(time, value)
        }

        if (objectRows == 0) {
            for (i in 0 until root.length()) {
                val row = root.optJSONArray(i) ?: continue
                val time = row.optString(0).trim()
                // The legacy document starts with a label row.
                if (time.isBlank() || time == "time_tag") continue
                val (label, value) = reading(time = time, value = row.opt(1))
                if (value != null) readings += KpReading(label, value)
            }
        }

        if (readings.isEmpty()) return null
        val latest = readings.last()
        // Eight three-hour readings is the last 24 hours.
        val history = readings.takeLast(8).map { it.value }
        return KpData(latest.value, latest.time, history)
    }

    private data class KpReading(val time: String, val value: Double)

    private fun reading(time: String, value: Any?): Pair<String, Double?> {
        val parsed = number(value)
        val finite = parsed?.takeIf { it.isFinite() }
        return time.trim() to finite
    }

    // ── NOAA storm scales ──────────────────────────────────────────────────────

    /**
     * Reads the current (key "0") G/S/R levels. A missing section is reported
     * as a quiet zero rather than dropping the whole card.
     */
    internal fun parseScales(body: String): StormScales? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val current = root.optJSONObject("0") ?: return null
        return StormScales(
            g = level(current.optJSONObject("G")),
            s = level(current.optJSONObject("S")),
            r = level(current.optJSONObject("R")),
        )
    }

    private fun level(entry: JSONObject?): ScaleLevel {
        if (entry == null) return ScaleLevel(0, "none")
        val scale = number(entry.opt("Scale"))
            ?.takeIf { it.isFinite() }
            ?.toInt()
            ?.coerceIn(0, 5)
            ?: 0
        val text = entry.optString("Text").trim().ifBlank { "none" }
        return ScaleLevel(scale, text)
    }

    // ── Shared ─────────────────────────────────────────────────────────────────

    /**
     * Numeric value from either a JSON number or a numeric string. The legacy
     * Kp document quotes its values, and JSON nulls become [JSONObject.NULL],
     * which is neither.
     */
    private fun number(value: Any?): Double? = when (value) {
        is Number -> value.toDouble()
        is String -> value.trim().toDoubleOrNull()
        else -> null
    }

    private companion object {
        const val TIMEOUT_MS = 15_000
        const val CACHE_TTL_MS = 5 * 60 * 1000L
        const val MIN_PROB = 4
        const val USER_AGENT =
            "GodsEyeLite/1.0 (Android; space weather; contact: dev@godseye-lite.app)"

        const val OVATION_URL = "https://services.swpc.noaa.gov/json/ovation_aurora_latest.json"
        const val KP_URL =
            "https://services.swpc.noaa.gov/products/noaa-planetary-k-index.json"
        const val SCALES_URL = "https://services.swpc.noaa.gov/products/noaa-scales.json"

        val URLS = listOf(OVATION_URL, KP_URL, SCALES_URL)
        val HEADERS = mapOf(
            "Accept" to "application/json",
            // The OVATION grid is ~900 KB uncompressed (65,160 cells) and
            // ~160 KB gzipped, which is the difference between a visible load
            // and a layer that feels instant.
            "Accept-Encoding" to "gzip",
        )
    }
}

/**
 * Small JPEG-free fetch helper: NOAA answers gzip when asked, so the body is
 * decompressed here rather than handed to JSONObject as binary.
 */
private fun httpGet(url: String, headers: Map<String, String>): String? {
    val connection = try {
        URL(url).openConnection() as HttpURLConnection
    } catch (error: Exception) {
        android.util.Log.w("SpaceWeatherRepository", "bad URL $url: ${error.message}")
        return null
    }
    return try {
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", "GodsEyeLite/1.0 (Android; space weather; contact: dev@godseye-lite.app)")
        for ((name, value) in headers) connection.setRequestProperty(name, value)
        if (connection.responseCode !in 200..299) {
            android.util.Log.w(
                "SpaceWeatherRepository",
                "GET $url failed: HTTP ${connection.responseCode}",
            )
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
        android.util.Log.w("SpaceWeatherRepository", "GET failed for $url: ${error.message}")
        null
    } finally {
        connection.disconnect()
    }
}
