package com.gev.lite

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class InsecamEntry(
    val id: String,
    val name: String,
    val lat: Double,
    val lon: Double,
    val streamUrl: String,
    val country: String,
)

class InsecamRepository(private val cacheDir: File) {

    constructor(context: Context) : this(context.cacheDir)

    companion object {
        private const val TAG = "InsecamRepository"
        // New filename so the previous 72-camera cache is bypassed immediately.
        private const val CACHE_FILE = "insecam_catalog_v2.json"
        private const val CACHE_TTL_MS = 24 * 60 * 60 * 1000L
        private const val TIMEOUT_MS = 8_000
        private const val MAX_CAMERAS = 1500
        private const val MAX_PAGES_PER_COUNTRY = 40
        private const val WAVE_LIST_PAGES = 12 // ~72 new cameras per wave
        private const val WORKER_THREADS = 6
        private const val UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/126 Mobile Safari/537.36"

        private val FALLBACK_COUNTRIES = listOf(
            "JP", "US", "IT", "DE", "GB", "FR", "CZ", "NL", "KR", "TW",
            "CA", "AT", "CH", "ES", "SE", "NO", "PL", "AU", "BR", "TR",
            "RO", "FI", "BE", "DK", "MX", "AR", "IN", "IL", "GR", "PT",
        )

        private val VIEW_ID_RE = Regex("""/en/view/(\d+)/?""")
        private val IMG_ID0_A = Regex(
            """<img[^>]+id=["']image0["'][^>]+src=["'](https?://[^"']+)["']""",
            RegexOption.IGNORE_CASE,
        )
        private val IMG_ID0_B = Regex(
            """<img[^>]+src=["'](https?://[^"']+)["'][^>]+id=["']image0["']""",
            RegexOption.IGNORE_CASE,
        )
        private val IMG_IP_FALLBACK = Regex(
            """<img[^>]+src=["'](https?://(?:\d{1,3}\.){3}\d{1,3}[^"']+)["']""",
            RegexOption.IGNORE_CASE,
        )

        private val LAT_RE = Regex(
            """Latitude\s*:?\s*</[^>]+>\s*<[^>]+>\s*([-+]?\d+(?:\.\d+)?)""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val LON_RE = Regex(
            """Longitude\s*:?\s*</[^>]+>\s*<[^>]+>\s*([-+]?\d+(?:\.\d+)?)""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val CITY_RE = Regex(
            """City\s*:?\s*</[^>]+>\s*<[^>]+>\s*(?:<a[^>]*>)?\s*([^<]+)""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val COUNTRY_RE = Regex(
            """Country\s*:?\s*</[^>]+>\s*<[^>]+>\s*(?:<a[^>]*>)?\s*([^<]+)""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val MAKER_RE = Regex(
            """Manufacturer\s*:?\s*</[^>]+>\s*<[^>]+>\s*(?:<a[^>]*>)?\s*([^<]+)""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
    }

    private data class CountrySlot(val code: String, val maxPages: Int)
    private data class CachedCatalog(val complete: Boolean, val entries: List<InsecamEntry>)

    /**
     * Loads up to [maxCameras] worldwide Insecam entries.
     * Calls [onUpdate] after each wave (~70 cameras) so pins stream onto the globe live.
     */
    fun load(
        maxCameras: Int = MAX_CAMERAS,
        forceRefresh: Boolean = false,
        onUpdate: (List<InsecamEntry>) -> Unit = {},
    ): List<InsecamEntry> {
        if (!forceRefresh) {
            readCache()?.let { cached ->
                if (cached.entries.isNotEmpty()) {
                    Log.i(TAG, "loaded ${cached.entries.size} cached cameras (complete=${cached.complete})")
                    onUpdate(cached.entries)
                    if (cached.complete) return cached.entries
                }
            }
        }

        val countries = fetchCountries()
        Log.i(TAG, "crawling ${countries.size} countries (target=$maxCameras)")

        // Build round-robin page queue: page 1 of every country, then page 2, etc.
        val pageQueue = ArrayList<Pair<String, Int>>()
        val maxOverallPages = (countries.maxOfOrNull { it.maxPages } ?: 1)
            .coerceAtMost(MAX_PAGES_PER_COUNTRY)
        for (page in 1..maxOverallPages) {
            for (slot in countries) {
                if (page <= slot.maxPages) pageQueue.add(slot.code to page)
            }
        }

        val pool = Executors.newFixedThreadPool(WORKER_THREADS)
        val seenIds = HashSet<String>()
        val deadCountries = HashSet<String>()
        val collected = LinkedHashMap<String, InsecamEntry>()
        val rateLimitHits = AtomicInteger(0)

        try {
            var cursor = 0
            while (cursor < pageQueue.size && collected.size < maxCameras && rateLimitHits.get() < 6) {
                val wavePages = ArrayList<Pair<String, Int>>(WAVE_LIST_PAGES)
                while (cursor < pageQueue.size && wavePages.size < WAVE_LIST_PAGES) {
                    val item = pageQueue[cursor++]
                    if (item.first !in deadCountries) wavePages.add(item)
                }
                if (wavePages.isEmpty()) break

                // 1) Fetch listing pages for this wave in parallel.
                val listFutures = wavePages.map { (cc, page) ->
                    pool.submit<Pair<String, List<String>>> {
                        val html = httpGet(
                            "http://www.insecam.org/en/bycountry/$cc/?page=$page",
                            rateLimitHits,
                        )
                        val found = if (html != null) {
                            VIEW_ID_RE.findAll(html).map { it.groupValues[1] }.distinct().toList()
                        } else {
                            emptyList()
                        }
                        cc to found
                    }
                }

                val newIds = ArrayList<Pair<String, String>>()
                for (future in listFutures) {
                    val (cc, ids) = runCatching { future.get() }.getOrNull() ?: continue
                    var freshInCountry = 0
                    for (id in ids) {
                        if (collected.size + newIds.size >= maxCameras) break
                        if (seenIds.add(id)) {
                            newIds.add(id to cc)
                            freshInCountry++
                        }
                    }
                    if (freshInCountry == 0) deadCountries.add(cc)
                }
                if (newIds.isEmpty()) continue

                // 2) Fetch detail pages for this wave's newly discovered IDs in parallel.
                val detailFutures = newIds.map { (id, cc) ->
                    pool.submit<InsecamEntry?> { fetchDetail(id, cc, rateLimitHits) }
                }
                var addedThisWave = 0
                for (future in detailFutures) {
                    val entry = runCatching { future.get() }.getOrNull() ?: continue
                    if (collected.putIfAbsent(entry.id, entry) == null) addedThisWave++
                }

                if (addedThisWave > 0) {
                    val snapshot = applySpiralJitter(collected.values.toList())
                    Log.i(TAG, "wave progress: ${snapshot.size} cameras parsed")
                    writeCache(snapshot, complete = false)
                    onUpdate(snapshot)
                }
            }
        } finally {
            pool.shutdownNow()
        }

        val finalList = applySpiralJitter(collected.values.toList())
        if (finalList.isNotEmpty()) {
            writeCache(finalList, complete = true)
            onUpdate(finalList)
        }
        Log.i(TAG, "finished crawl: ${finalList.size} cameras total")
        return finalList
    }

    private fun fetchCountries(): List<CountrySlot> {
        val body = httpGet("http://www.insecam.org/en/jsoncountries/")
        if (body != null) {
            val parsed = runCatching {
                val root = JSONObject(body)
                val map = root.optJSONObject("countries") ?: root
                val list = ArrayList<Pair<String, Int>>()
                val keys = map.keys()
                while (keys.hasNext()) {
                    val code = keys.next().trim().uppercase()
                    if (!Regex("^[A-Z]{2}$").matches(code)) continue
                    val count = map.optJSONObject(code)?.optInt("count", 0)
                        ?: map.optInt(code, 0)
                    if (count > 0) list.add(code to count)
                }
                list.sortedByDescending { it.second }.map { (cc, count) ->
                    CountrySlot(cc, ceil(count / 6.0).toInt().coerceIn(1, MAX_PAGES_PER_COUNTRY))
                }
            }.getOrNull()
            if (!parsed.isNullOrEmpty()) return parsed
        }
        return FALLBACK_COUNTRIES.map { CountrySlot(it, 10) }
    }

    private fun fetchDetail(
        id: String,
        fallbackCountry: String,
        rateLimitHits: AtomicInteger,
    ): InsecamEntry? {
        if (rateLimitHits.get() >= 6) return null
        val html = httpGet("http://www.insecam.org/en/view/$id/", rateLimitHits) ?: return null
        val streamUrl = (IMG_ID0_A.find(html) ?: IMG_ID0_B.find(html) ?: IMG_IP_FALLBACK.find(html))
            ?.groupValues?.get(1)?.trim()
        val lat = LAT_RE.find(html)?.groupValues?.get(1)?.toDoubleOrNull()
        val lon = LON_RE.find(html)?.groupValues?.get(1)?.toDoubleOrNull()

        if (streamUrl == null || lat == null || lon == null || !lat.isFinite() || !lon.isFinite() || (lat == 0.0 && lon == 0.0)) {
            return null
        }

        val city = CITY_RE.find(html)?.groupValues?.get(1)?.trim().orEmpty()
        val country = COUNTRY_RE.find(html)?.groupValues?.get(1)?.trim()
            .orEmpty().ifBlank { fallbackCountry }
        val maker = MAKER_RE.find(html)?.groupValues?.get(1)?.trim().orEmpty()
        val label = listOf(city, country, maker).filter { it.isNotBlank() }
            .joinToString(" · ")
            .ifBlank { "IP Cam #$id" }

        return InsecamEntry(
            id = "insecam:$id",
            name = label,
            lat = lat,
            lon = lon,
            streamUrl = streamUrl,
            country = country,
        )
    }

    private fun applySpiralJitter(entries: List<InsecamEntry>): List<InsecamEntry> {
        val buckets = HashMap<String, Int>()
        return entries.map { e ->
            val key = "${(e.lat * 100).toInt()}:${(e.lon * 100).toInt()}"
            val idx = buckets.getOrDefault(key, 0)
            buckets[key] = idx + 1
            if (idx == 0) {
                e
            } else {
                val angle = idx * 2.3999632
                val radius = 0.005 * sqrt(idx.toDouble())
                e.copy(
                    lat = (e.lat + radius * sin(angle)).coerceIn(-85.0, 85.0),
                    lon = (e.lon + radius * cos(angle)).coerceIn(-180.0, 180.0),
                )
            }
        }
    }

    private fun readCache(): CachedCatalog? {
        val file = File(cacheDir, CACHE_FILE)
        if (!file.exists()) return null
        if (System.currentTimeMillis() - file.lastModified() > CACHE_TTL_MS) return null
        return runCatching {
            val root = JSONObject(file.readText())
            val complete = root.optBoolean("complete", false)
            val arr = root.getJSONArray("entries")
            val entries = List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                InsecamEntry(
                    id = o.getString("id"),
                    name = o.getString("name"),
                    lat = o.getDouble("lat"),
                    lon = o.getDouble("lon"),
                    streamUrl = o.getString("streamUrl"),
                    country = o.optString("country", ""),
                )
            }
            CachedCatalog(complete, entries)
        }.getOrNull()
    }

    private fun writeCache(entries: List<InsecamEntry>, complete: Boolean) {
        runCatching {
            val arr = JSONArray()
            for (e in entries) {
                arr.put(
                    JSONObject()
                        .put("id", e.id)
                        .put("name", e.name)
                        .put("lat", e.lat)
                        .put("lon", e.lon)
                        .put("streamUrl", e.streamUrl)
                        .put("country", e.country),
                )
            }
            val payload = JSONObject()
                .put("complete", complete)
                .put("entries", arr)
            File(cacheDir, CACHE_FILE).writeText(payload.toString())
        }.onFailure { Log.w(TAG, "cache write failed: ${it.message}") }
    }

    private fun httpGet(startUrl: String, rateLimitHits: AtomicInteger? = null): String? {
        var current = startUrl
        for (hop in 0 until 4) {
            val conn = (URL(current).openConnection() as HttpURLConnection)
            try {
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", UA)
                conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/json,*/*")
                conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val loc = conn.getHeaderField("Location") ?: return null
                    current = URL(URL(current), loc).toString()
                    continue
                }
                if (code == 429 || code == 403 || code == 503) {
                    rateLimitHits?.incrementAndGet()
                    Log.w(TAG, "rate/block HTTP $code for $current")
                    return null
                }
                if (code !in 200..299) return null
                rateLimitHits?.set(0)
                return conn.inputStream.bufferedReader().use { it.readText() }
            } catch (e: Exception) {
                Log.w(TAG, "GET failed ($current): ${e.message}")
                return null
            } finally {
                conn.disconnect()
            }
        }
        return null
    }
}
