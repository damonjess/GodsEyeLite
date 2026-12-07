package com.gev.lite

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Opentopia's public webcam directory.
 *
 * The second camera source, and the same shape as Insecam: one page per camera
 * carrying its coordinates, plus a JPEG snapshot the globe can show. Both are
 * keyless — that is the whole point of this app, so no catalog may require an
 * API key.
 *
 * The directory pages through `hiddencam.php?showmode=standard&country=*&seewhat=highlyrated&p=N`
 * (about 150 pages, ~15 cameras each that are not already on an earlier page),
 * and each `/webcam/{id}` page publishes `latitude`/`longitude` in a meta tag
 * and a snapshot under `images.opentopia.com/cams/{id}/big.jpg`. Unlike Insecam
 * the coordinates are per camera rather than GeoIP, so entries are pushed as-is
 * and need no spiral jitter.
 *
 * `showxcams.php` is deliberately unused: it now redirects to an adult cam site.
 */
class OpentopiaRepository(private val cacheDir: File) {

    constructor(context: Context) : this(context.cacheDir)

    companion object {
        private const val TAG = "OpentopiaRepository"
        private const val CACHE_FILE = "opentopia_catalog_v1.json"
        private const val TIMEOUT_MS = 8_000
        /** ~150 listing pages at ~15 new cameras each; leave headroom above that. */
        private const val MAX_CAMERAS = 2400
        private const val MAX_PAGES = 170
        private const val WAVE_PAGES = 12
        private const val WAVE_DELAY_MS = 150L
        private const val WORKER_THREADS = 6
        /** The catalog moves slowly; a daily walk is plenty. */
        private const val CATALOG_INTERVAL_MS = 12 * 60 * 60 * 1000L
        private const val UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/126 Mobile Safari/537.36"

        private val VIEW_ID_RE = Regex("""/webcam/(\d+)""")
        /** The page links jump to the last page, which bounds the walk. */
        private val LAST_PAGE_RE = Regex("""hiddencam\.php\?[^"']*[?&]p=(\d+)""")

        /** `<meta name="latitude" content="34.6">`, also itemprop/property. */
        private val GEO_META_RE = Regex(
            """(?:name|itemprop|property)=["'](latitude|longitude)["'][^>]*content=["']([-+]?\d+(?:\.\d+)?)""",
            RegexOption.IGNORE_CASE,
        )
        private val GEO_META_REV_RE = Regex(
            """content=["']([-+]?\d+(?:\.\d+)?)["'][^>]*(?:name|itemprop|property)=["'](latitude|longitude)["']""",
            RegexOption.IGNORE_CASE,
        )
        /** `<span class="latitude">34.6</span>` and friends. */
        private val GEO_TEXT_RE = Regex(
            """(?:class|id)=["'][^"']*(latitude|longitude)[^"']*["'][^>]*>[\s:]*([-+]?\d+(?:\.\d+)?)""",
            RegexOption.IGNORE_CASE,
        )

        private val TITLE_RE = Regex(
            """<title>(.*?)</title>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val OG_TITLE_RE = Regex(
            """property=["']og:title["']\s+content=["']([^"']+)""",
            RegexOption.IGNORE_CASE,
        )

        private val NA_COUNTRIES = setOf("united states", "usa", "canada", "mexico")
        private val APAC_COUNTRIES = setOf(
            "japan", "australia", "new zealand", "singapore", "hong kong",
            "south korea", "korea", "taiwan", "china", "india", "thailand",
            "indonesia", "philippines", "malaysia", "vietnam",
        )
    }

    private data class CachedCatalog(val atMs: Long, val cameras: List<CctvCamera>)

    /**
     * How many cameras the last placement pass refused. The camera drawer
     * reports it, so a smaller pack than yesterday reads as "these could not be
     * located" rather than as silent data loss.
     */
    @Volatile
    var lastDropped: Int = 0
        private set

    /**
     * Returns the catalog, walking the directory only when the cache is missing
     * or older than [CATALOG_INTERVAL_MS], or when [forceRefresh] is set.
     * [onUpdate] fires with the cached copy first so pins return immediately.
     */
    fun load(forceRefresh: Boolean = false, onUpdate: (List<CctvCamera>) -> Unit = {}): List<CctvCamera> {
        val now = System.currentTimeMillis()
        val cached = readCache()
        // Placed once: the callback and the return value are the same list, and
        // rebuilding it twice logged the drop count twice on every launch.
        val placedCache = cached?.cameras?.takeIf { it.isNotEmpty() }?.let(::placeOnGlobe)
        if (placedCache != null) {
            Log.i(TAG, "loaded ${cached!!.cameras.size} cached cameras")
            onUpdate(placedCache)
        }

        val fresh = !forceRefresh && placedCache != null &&
            now - cached!!.atMs < CATALOG_INTERVAL_MS
        if (fresh) return placedCache!!

        val crawled = crawl()
        if (crawled.isEmpty()) {
            Log.w(TAG, "crawl produced nothing; keeping the cached catalog")
            return placedCache.orEmpty()
        }
        writeCache(crawled, now)
        val placed = placeOnGlobe(crawled)
        onUpdate(placed)
        Log.i(TAG, "finished crawl: ${crawled.size} cameras, ${placed.size} placeable")
        return placed
    }

    /**
     * Turns a crawled catalog into what the globe may draw: cameras the
     * directory can actually locate, spread so a shared point is not one dot.
     *
     * The cached file keeps the directory's own numbers, so this runs on every
     * load and the rule can improve without a re-crawl — and so the jitter can
     * never accumulate across launches.
     */
    internal fun placeOnGlobe(cameras: List<CctvCamera>): List<CctvCamera> {
        val placeable = CameraPlacement.placeable(cameras)
        val dropped = cameras.size - placeable.size
        lastDropped = dropped
        if (dropped > 0) {
            Log.i(TAG, "dropped $dropped of ${cameras.size} cameras pinned on an IP-default point")
        }
        return PinSpiral.spread(placeable, { it.lat }, { it.lon }) { camera, lat, lon ->
            camera.copy(lat = lat, lon = lon)
        }
    }

    private fun listingUrl(page: Int) =
        "https://www.opentopia.com/hiddencam.php?showmode=standard&country=%2A&seewhat=highlyrated&p=$page"

    private fun parseIds(html: String): List<String> =
        VIEW_ID_RE.findAll(html).map { it.groupValues[1] }.toList()

    private fun crawl(): List<CctvCamera> {
        val first = httpGet(listingUrl(1)) ?: return emptyList()
        val ids = LinkedHashSet<String>(parseIds(first))
        val lastPage = (LAST_PAGE_RE.findAll(first)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .maxOrNull() ?: 1).coerceIn(1, MAX_PAGES)
        Log.i(TAG, "walking $lastPage listing pages (${ids.size} ids on the first)")

        val pool = Executors.newFixedThreadPool(WORKER_THREADS)
        try {
            // Listing pages are cheap; walk them in waves and stop the moment a
            // whole wave adds nothing, which is what the tail of the walk is.
            var page = 2
            while (page <= lastPage && ids.size < MAX_CAMERAS) {
                val wave = (page until minOf(page + WAVE_PAGES, lastPage + 1)).toList()
                val futures = wave.map { p ->
                    pool.submit<List<String>> {
                        httpGet(listingUrl(p))?.let { parseIds(it) } ?: emptyList()
                    }
                }
                var added = 0
                for (future in futures) {
                    val found = runCatching { future.get() }.getOrNull() ?: continue
                    for (id in found) if (ids.add(id)) added++
                }
                page += WAVE_PAGES
                if (added == 0) break
                runCatching { Thread.sleep(WAVE_DELAY_MS) }
            }

            if (ids.isEmpty()) return emptyList()
            Log.i(TAG, "listing walk found ${ids.size} cameras; fetching details")

            val failures = AtomicInteger(0)
            val futures = ids.take(MAX_CAMERAS)
                .map { id -> pool.submit<CctvCamera?> { fetchCamera(id, failures) } }
            return futures.mapNotNull { future -> runCatching { future.get() }.getOrNull() }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun fetchCamera(id: String, failures: AtomicInteger): CctvCamera? {
        if (failures.get() >= 12) return null
        val html = httpGet("https://www.opentopia.com/webcam/$id") ?: run {
            failures.incrementAndGet()
            return null
        }
        failures.set(0)

        val coords = parseCoords(html)
        if (coords == null) return null
        val (lat, lon) = coords
        if (!lat.isFinite() || !lon.isFinite() || (lat == 0.0 && lon == 0.0)) return null

        val rawTitle = (OG_TITLE_RE.find(html)?.groupValues?.get(1)
            ?: TITLE_RE.find(html)?.groupValues?.get(1))
            ?.let { unescape(it).trim() }
            .orEmpty()

        // "Embry-Riddle … - Helipad - a webcam in Prescott, United States"
        val place = rawTitle.substringAfterLast(" - a webcam in ", "").trim()
        val name = rawTitle
            .substringBeforeLast(" - a webcam in ", rawTitle)
            .trim()
            .ifBlank { "Webcam #$id" }
        val city = place.substringBeforeLast(",", "").trim()
        val country = place.substringAfterLast(",", "").trim()
        val label = listOf(name, city, country).filter { it.isNotBlank() }
            .joinToString(" · ")
            .ifBlank { "Webcam #$id" }

        return CctvCamera(
            id = "opentopia:$id",
            pack = "opentopia",
            name = label,
            lat = lat,
            lon = lon,
            // HTTPS, so the WebView never blocks it as mixed content.
            imageUrl = "https://images.opentopia.com/cams/$id/big.jpg",
            credit = "Opentopia (public webcams)",
            videoUrl = null,
            region = regionFor(country),
            category = "scenic",
        )
    }

    private fun parseCoords(html: String): Pair<Double, Double>? {
        var lat: Double? = null
        var lon: Double? = null

        fun take(which: String, value: String) {
            val parsed = value.toDoubleOrNull() ?: return
            if (which.equals("latitude", ignoreCase = true)) {
                if (lat == null) lat = parsed
            } else if (lon == null) {
                lon = parsed
            }
        }

        for (match in GEO_META_RE.findAll(html)) take(match.groupValues[1], match.groupValues[2])
        for (match in GEO_META_REV_RE.findAll(html)) take(match.groupValues[2], match.groupValues[1])
        for (match in GEO_TEXT_RE.findAll(html)) take(match.groupValues[1], match.groupValues[2])

        val resolvedLat = lat ?: return null
        val resolvedLon = lon ?: return null
        return resolvedLat to resolvedLon
    }

    private fun regionFor(country: String): String {
        val norm = country.trim().lowercase(Locale.US)
        return when {
            norm in NA_COUNTRIES -> "na"
            norm in APAC_COUNTRIES -> "apac"
            else -> "europe"
        }
    }

    private fun unescape(value: String): String = value
        .replace("&amp;", "&")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&quot;", "\"")
        .replace("&lt;", "<")
        .replace("&gt;", ">")

    private fun readCache(): CachedCatalog? {
        val file = File(cacheDir, CACHE_FILE)
        if (!file.exists()) return null
        return runCatching {
            val root = JSONObject(file.readText())
            val arr = root.getJSONArray("entries")
            val cameras = List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                val country = o.optString("country", "")
                CctvCamera(
                    id = o.getString("id"),
                    pack = "opentopia",
                    name = o.getString("name"),
                    lat = o.getDouble("lat"),
                    lon = o.getDouble("lon"),
                    imageUrl = o.getString("imageUrl"),
                    credit = "Opentopia (public webcams)",
                    videoUrl = null,
                    region = o.optString("region", regionFor(country)),
                    category = "scenic",
                )
            }
            CachedCatalog(atMs = root.optLong("at", 0L), cameras = cameras)
        }.getOrNull()
    }

    private fun writeCache(cameras: List<CctvCamera>, atMs: Long) {
        runCatching {
            val arr = JSONArray()
            for (camera in cameras) {
                arr.put(
                    JSONObject()
                        .put("id", camera.id)
                        .put("name", camera.name)
                        .put("lat", camera.lat)
                        .put("lon", camera.lon)
                        .put("imageUrl", camera.imageUrl)
                        .put("country", camera.name.substringAfterLast(" · ", ""))
                        .put("region", camera.region),
                )
            }
            val payload = JSONObject()
                .put("at", atMs)
                .put("entries", arr)
            File(cacheDir, CACHE_FILE).writeText(payload.toString())
        }.onFailure { Log.w(TAG, "cache write failed: ${it.message}") }
    }

    private fun httpGet(startUrl: String): String? {
        var current = startUrl
        for (hop in 0 until 4) {
            val conn = (URL(current).openConnection() as HttpURLConnection)
            try {
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", UA)
                conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*")
                conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val loc = conn.getHeaderField("Location") ?: return null
                    current = URL(URL(current), loc).toString()
                    continue
                }
                if (code == 429 || code == 403 || code == 503) {
                    Log.w(TAG, "rate/block HTTP $code for $current")
                    return null
                }
                if (code !in 200..299) return null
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
