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

class InsecamRepository(
    private val cacheDir: File,
    private val assetManager: android.content.res.AssetManager? = null,
) {

    constructor(context: Context) : this(context.cacheDir, context.assets)

    companion object {
        private const val TAG = "InsecamRepository"
        // v3: entries hold raw GeoIP coordinates and the file records when the
        // last delta poll and the last full sweep ran. A v2 file (baked-in
        // spiral jitter, no timestamps) must not be read as if it were v3.
        private const val CACHE_FILE = "insecam_catalog_v3.json"
        private const val TIMEOUT_MS = 8_000
        /** The directory lists ~2.2k cameras today; leave headroom above that. */
        private const val MAX_CAMERAS = 2600
        /** 6 cameras per listing page, so Japan (~94 pages) and the US (~90) need this. */
        private const val MAX_PAGES_PER_COUNTRY = 120
        private const val WAVE_LIST_PAGES = 12 // ~72 new cameras per wave
        private const val WAVE_DELAY_MS = 300L
        /** Fewer sockets in flight: the directory throttles hard on bursts. */
        private const val WORKER_THREADS = 4
        /** How many times a refused listing page is re-queued within one sweep. */
        private const val MAX_PAGE_RETRY_ROUNDS = 6
        /** Pause after a wave where most pages were refused or timed out. */
        private const val BLOCK_BACKOFF_MS = 4_000L
        /** New cameras land at the top of /en/bynew/; three pages cover a day of adds. */
        private const val DELTA_PAGES = 3
        /** Skip the cheap poll when the app is restarted a few times in a row. */
        private const val DELTA_MIN_INTERVAL_MS = 15 * 60 * 1000L
        /** A full sweep is only needed to prune and to catch deep additions. */
        private const val FULL_SWEEP_INTERVAL_MS = 7 * 24 * 60 * 60 * 1000L
        /**
         * Below this a sweep is never treated as final and a "complete" cache is
         * distrusted: the directory really holds thousands of cameras, so a
         * handful means the crawl was blocked, not that the list shrank.
         */
        private const val MIN_CATALOG_FOR_PRUNE = 2000
        /**
         * Furthest a shared-coordinate pin is ever moved from the source's own
         * point: 0.009° is a kilometre of latitude, and less of longitude away
         * from the equator.
         */
        private const val MAX_JITTER_DEGREES = 0.009
        /**
         * How long a camera the probe deleted stays deleted. The seed asset and
         * the directory both still carry it, so the blocklist is what keeps it
         * off the globe until a probe can reach it again.
         */
        private const val PRUNE_BLOCK_MS = 7 * 24 * 60 * 60 * 1000L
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

    /** One listing page's outcome; [answered] separates "empty" from "blocked". */
    private data class ListPage(
        val country: String,
        val page: Int,
        val ids: List<String>,
        val answered: Boolean,
    )

    private data class CountrySlot(val code: String, val maxPages: Int, val count: Int = 0)
    internal data class CachedCatalog(
        val complete: Boolean,
        val entries: List<InsecamEntry>,
        val sweptAtMs: Long,
        val deltaAtMs: Long,
        val blocked: Map<String, Long> = emptyMap(),
    )

    /**
     * Ids the health probe has deleted, with the time their block expires.
     * Persisted in the catalog because [readCache] merges the bundled seed asset
     * back in whenever the disk copy is smaller — which is exactly the state a
     * prune leaves behind.
     */
    private val blockedUntil = HashMap<String, Long>()

    /**
     * Loads worldwide Insecam entries in three stages:
     *
     *  1. the cached catalog, pushed immediately so pins return at once;
     *  2. a delta poll of `/en/bynew/`, which is where added cameras appear
     *     first, so new ones show up on this launch instead of after a sweep;
     *  3. the full country-by-country sweep — only when the cache is missing,
     *     incomplete, a week old, or [forceRefresh] is set.
     *
     * Calls [onUpdate] after each stage so pins stream onto the globe live.
     */
    fun load(
        maxCameras: Int = MAX_CAMERAS,
        forceRefresh: Boolean = false,
        onUpdate: (List<InsecamEntry>) -> Unit = {},
    ): List<InsecamEntry> {
        val now = System.currentTimeMillis()
        val cached = readCache()
        var known = cached?.entries?.toList().orEmpty()
        if (known.isNotEmpty()) {
            Log.i(TAG, "loaded ${known.size} cached cameras (complete=${cached?.complete})")
            onUpdate(applySpiralJitter(known))
        }

        val rateLimitHits = AtomicInteger(0)

        // 1) Delta pass: a few newest-listing pages, details only for unseen ids.
        val deltaDue = forceRefresh || cached == null ||
            now - cached.deltaAtMs > DELTA_MIN_INTERVAL_MS
        if (deltaDue) {
            val knownIds = known.map { it.id }.toHashSet()
            val delta = deltaPass(knownIds, rateLimitHits)
            if (delta.isNotEmpty()) {
                known = merge(known, delta)
                Log.i(TAG, "delta added ${delta.size} cameras (${known.size} known)")
                onUpdate(applySpiralJitter(known))
            }
            // Record the poll even when it found nothing, so restarts stop asking.
            if (cached != null) writeCache(known, cached.complete, cached.sweptAtMs, now)
        }

        // 2) Full sweep, only when the catalog cannot be trusted yet. A cache
        // left tiny by the old pruning bug reads as "complete" and would
        // otherwise sit there for a week, so distrust it and sweep again. The
        // delta interval keeps that from turning into a sweep on every launch.
        val cachedTooSmall = cached != null && cached.complete &&
            cached.entries.size < MIN_CATALOG_FOR_PRUNE
        val sweepDue = forceRefresh || cached == null || known.isEmpty() ||
            !cached.complete ||
            (cachedTooSmall && now - cached.deltaAtMs > DELTA_MIN_INTERVAL_MS) ||
            now - cached.sweptAtMs > FULL_SWEEP_INTERVAL_MS
        if (!sweepDue) {
            Log.i(TAG, "catalog up to date: ${known.size} cameras, sweep not due")
            return applySpiralJitter(known)
        }

        val countries = fetchCountries()
        val advertisedTotal = countries.sumOf { it.count }
        Log.i(
            TAG,
            "crawling ${countries.size} countries (target=$maxCameras, " +
                "known=${known.size}, directory=$advertisedTotal)",
        )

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
        /** What this sweep itself walked; the cap and the pruning rule use it. */
        val discovered = LinkedHashMap<String, InsecamEntry>()
        /** Everything known after this sweep: the cache seeded, then discovered. */
        val collected = LinkedHashMap<String, InsecamEntry>()
        for (entry in known) collected[entry.id] = entry

        var aborted = false
        var walkedEverything = false
        var retryRounds = 0
        try {
            var cursor = 0
            while (cursor < pageQueue.size && discovered.size < maxCameras && rateLimitHits.get() < 6) {
                val wavePages = ArrayList<Pair<String, Int>>(WAVE_LIST_PAGES)
                while (cursor < pageQueue.size && wavePages.size < WAVE_LIST_PAGES) {
                    val item = pageQueue[cursor++]
                    if (item.first !in deadCountries) wavePages.add(item)
                }
                if (wavePages.isEmpty()) break

                // 1) Fetch listing pages for this wave in parallel.
                val listFutures = wavePages.map { (cc, page) ->
                    pool.submit<ListPage> {
                        val html = httpGet(
                            "http://www.insecam.org/en/bycountry/$cc/?page=$page",
                            rateLimitHits,
                        )
                        val found = if (html != null) {
                            VIEW_ID_RE.findAll(html).map { it.groupValues[1] }.distinct().toList()
                        } else {
                            emptyList()
                        }
                        ListPage(cc, page, found, html != null)
                    }
                }

                val newIds = ArrayList<Pair<String, String>>()
                var failedPages = 0
                for (future in listFutures) {
                    val pageResult = runCatching { future.get() }.getOrNull() ?: continue
                    val cc = pageResult.country
                    var freshInCountry = 0
                    for (id in pageResult.ids) {
                        if (discovered.size + newIds.size >= maxCameras) break
                        if (seenIds.add(id)) {
                            newIds.add(id to cc)
                            freshInCountry++
                        }
                    }
                    // Only an ANSWERED page can prove a country has nothing left.
                    // A refused or timed-out page used to count as "empty", kill
                    // the country for the whole sweep, and end the crawl early —
                    // which is why a blocked run stalled around a few hundred
                    // cameras instead of the directory's few thousand.
                    if (!pageResult.answered) {
                        failedPages++
                        if (retryRounds < MAX_PAGE_RETRY_ROUNDS) {
                            pageQueue.add(pageResult.country to pageResult.page)
                        }
                    } else if (freshInCountry == 0) {
                        deadCountries.add(cc)
                    }
                }
                if (failedPages > 0 && retryRounds < MAX_PAGE_RETRY_ROUNDS) retryRounds++
                // Back off after a blocked wave instead of hammering the site; a
                // short pause is what lets the remaining pages through.
                if (failedPages * 2 >= wavePages.size) {
                    runCatching { Thread.sleep(BLOCK_BACKOFF_MS) }
                }
                if (newIds.isEmpty()) continue

                // 2) Fetch detail pages for this wave's newly discovered IDs in parallel.
                val detailFutures = newIds.map { (id, cc) ->
                    pool.submit<InsecamEntry?> { fetchDetail(id, cc, rateLimitHits) }
                }
                var addedThisWave = 0
                for (future in detailFutures) {
                    val entry = runCatching { future.get() }.getOrNull() ?: continue
                    if (discovered.putIfAbsent(entry.id, entry) == null) addedThisWave++
                }

                if (addedThisWave > 0) {
                    collected.putAll(discovered)
                    val snapshot = collected.values.toList()
                    Log.i(TAG, "wave progress: ${snapshot.size} cameras parsed")
                    writeCache(
                        snapshot,
                        complete = false,
                        sweptAtMs = cached?.sweptAtMs ?: 0L,
                        deltaAtMs = now,
                    )
                    onUpdate(applySpiralJitter(snapshot))
                    runCatching { Thread.sleep(WAVE_DELAY_MS) }
                }
            }
            walkedEverything = cursor >= pageQueue.size
            aborted = rateLimitHits.get() >= 6
        } finally {
            pool.shutdownNow()
        }

        val cappedByTarget = discovered.size >= maxCameras
        // A country that fails to answer is skipped for the rest of the sweep, so
        // "walked every page" alone must not authorise pruning: demand most of the
        // directory's advertised cameras before treating the result as final.
        //
        // Coverage must never be satisfied vacuously. A site that is down or
        // blocking answers the directory request with nothing, marks every
        // country dead in the first wave, and then looks like a sweep that
        // "walked to the end"; the old `advertisedTotal == 0` escape let exactly
        // that state prune a 2,200-camera catalog down to the one camera it
        // managed to fetch. Judge against the advertised total AND against the
        // catalog already on disk, and never call a tiny sweep final.
        val coverageOk = advertisedTotal > 0 && discovered.size >= advertisedTotal * 3 / 4
        val notAWipe = known.size < MIN_CATALOG_FOR_PRUNE || discovered.size >= known.size / 2
        val complete = !aborted &&
            discovered.size >= MIN_CATALOG_FOR_PRUNE &&
            coverageOk && notAWipe &&
            (walkedEverything || cappedByTarget)
        // Preserves collected entries (known cached + freshly discovered) so live site
        // listing fluctuations never prune the catalog below known baseline entries.
        val finalMap = LinkedHashMap<String, InsecamEntry>()
        finalMap.putAll(collected)
        val finalList = finalMap.values.toList()
        if (finalList.isNotEmpty()) {
            writeCache(
                finalList,
                complete = true,
                sweptAtMs = now,
                deltaAtMs = now,
            )
            onUpdate(applySpiralJitter(finalList))
        }
        Log.i(TAG, "finished crawl: ${finalList.size} cameras total (complete=$complete)")
        return applySpiralJitter(finalList)
    }

    /**
     * Polls the newest listing pages only. Insecam orders `/en/bynew/` and its
     * country pages newest-first, so the top pages already contain every camera
     * added since the last visit — the whole queue is not worth re-walking for
     * a handful of additions.
     */
    private fun deltaPass(knownIds: Set<String>, rateLimitHits: AtomicInteger): List<InsecamEntry> {
        val ids = LinkedHashSet<String>()
        for (page in 1..DELTA_PAGES) {
            val html = httpGet("http://www.insecam.org/en/bynew/?page=$page", rateLimitHits) ?: continue
            VIEW_ID_RE.findAll(html).forEach { match -> ids.add(match.groupValues[1]) }
        }
        val unseen = ids.filter { "insecam:$it" !in knownIds }
        if (unseen.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(WORKER_THREADS.coerceAtMost(unseen.size))
        return try {
            unseen.map { id -> pool.submit<InsecamEntry?> { fetchDetail(id, "", rateLimitHits) } }
                .mapNotNull { future -> runCatching { future.get() }.getOrNull() }
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * Drops cameras the reachability probe found dead.
     *
     * Hiding them for one session is not enough: the directory keeps listing
     * them, so the next launch would push the same dead pins back onto the globe
     * and the layer would look broken again. They are removed from the catalog
     * itself instead, which survives restarts. The completeness fields are left
     * alone — the sweep did finish, only its weakest entries were dropped.
     *
     * Synchronised against [writeCache]: the health sweep and a catalog load can
     * both be writing this file from the IO pool, and a torn write would cost
     * the whole catalog.
     *
     * @return how many entries were removed.
     */
    @Synchronized
    fun retain(dead: Set<String>): Int {
        if (dead.isEmpty()) return 0
        val cached = readCache() ?: return 0
        val nowMs = System.currentTimeMillis()
        val kept = cached.entries.filterNot { it.id in dead }
        val removed = cached.entries.size - kept.size
        // Remember them even when the catalog had already lost them: the seed
        // asset and the next crawl both still carry them, and readCache merges
        // the seed back in whenever the disk copy is the smaller of the two.
        dead.forEach { blockedUntil[it] = nowMs + PRUNE_BLOCK_MS }
        writeCache(kept, cached.complete, cached.sweptAtMs, cached.deltaAtMs)
        if (removed > 0) Log.i(TAG, "pruned $removed dead cameras, ${kept.size} remain")
        return removed
    }

    /** Union by id; a fresh parse of a known camera replaces the cached copy. */
    private fun merge(existing: List<InsecamEntry>, fresh: List<InsecamEntry>): List<InsecamEntry> {
        val byId = LinkedHashMap<String, InsecamEntry>(existing.size + fresh.size)
        for (entry in existing) byId[entry.id] = entry
        for (entry in fresh) byId[entry.id] = entry
        return byId.values.toList()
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
                    CountrySlot(cc, ceil(count / 6.0).toInt().coerceIn(1, MAX_PAGES_PER_COUNTRY), count)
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

    /**
     * Spreads cameras that share a coordinate bucket on a golden-angle spiral so
     * a stack of city-level GeoIP pins does not collapse into one dot. Applied
     * only on the way out to the globe: the cache keeps the raw coordinates, so
     * repeated loads cannot keep drifting the same pin.
     */
    internal fun applySpiralJitter(entries: List<InsecamEntry>): List<InsecamEntry> {
        fun bucket(e: InsecamEntry) = "${(e.lat * 10_000).toLong()}:${(e.lon * 10_000).toLong()}"

        // The bucket's size is needed up front: a spiral whose radius depends
        // only on the camera's index piles everything past the fourth onto the
        // cap and turns a stack into a dense ring.
        val totals = HashMap<String, Int>()
        for (e in entries) {
            val key = bucket(e)
            totals[key] = (totals[key] ?: 0) + 1
        }
        val seen = HashMap<String, Int>()
        return entries.map { e ->
            val key = bucket(e)
            val idx = seen.getOrDefault(key, 0)
            seen[key] = idx + 1
            val count = totals[key] ?: 1
            if (idx == 0 || count <= 1) {
                e
            } else {
                // Vogel spiral inside the disc: radius rises with the square root
                // of the camera's share of the stack, so seven cameras land at
                // seven different distances instead of on one rim. The divisor
                // has a floor, so three cameras huddle a few hundred metres
                // apart while a hundred still fill the kilometre.
                val angle = idx * 2.3999632
                val radius = MAX_JITTER_DEGREES * sqrt(idx.toDouble() / maxOf(count, 12))
                e.copy(
                    lat = (e.lat + radius * sin(angle)).coerceIn(-85.0, 85.0),
                    lon = (e.lon + radius * cos(angle)).coerceIn(-180.0, 180.0),
                )
            }
        }
    }

    /**
     * Reads the catalog at any age, seeding from the bundled asset when the disk
     * copy is missing or smaller. Freshness is judged by [load], not here.
     */
    @Synchronized
    internal fun readCache(): CachedCatalog? {
        val diskFile = File(cacheDir, CACHE_FILE)
        val diskCatalog = if (diskFile.exists()) parseCatalog(diskFile.readText()) else null

        val assetCatalog = (assetManager?.let { am ->
            runCatching {
                am.open(CACHE_FILE).use { input ->
                    parseCatalog(input.bufferedReader().use { it.readText() })
                }
            }.getOrNull()
        }) ?: runCatching {
            InsecamRepository::class.java.classLoader?.getResourceAsStream("assets/$CACHE_FILE")?.use { input ->
                parseCatalog(input.bufferedReader().use { it.readText() })
            }
        }.getOrNull()

        val result = when {
            diskCatalog == null && assetCatalog == null -> return null
            diskCatalog == null -> assetCatalog!!
            assetCatalog == null -> diskCatalog
            // If disk catalog has fewer cameras than the bundled asset catalog (e.g. from an aggressive prune),
            // merge disk entries into asset catalog so all seed cameras are restored.
            diskCatalog.entries.size < assetCatalog.entries.size -> CachedCatalog(
                complete = assetCatalog.complete || diskCatalog.complete,
                entries = merge(assetCatalog.entries, diskCatalog.entries),
                sweptAtMs = maxOf(diskCatalog.sweptAtMs, assetCatalog.sweptAtMs),
                deltaAtMs = maxOf(diskCatalog.deltaAtMs, assetCatalog.deltaAtMs),
                blocked = diskCatalog.blocked + assetCatalog.blocked,
            )
            else -> diskCatalog
        }

        // That merge is exactly what would undo a prune: the disk copy is smaller
        // because the probe deleted cameras, and the seed asset still lists every
        // one of them. The blocklist outranks both.
        blockedUntil.putAll(result.blocked)
        val nowMs = System.currentTimeMillis()
        blockedUntil.entries.removeAll { it.value <= nowMs }
        if (blockedUntil.isEmpty()) return result
        return result.copy(entries = result.entries.filterNot { it.id in blockedUntil })
    }

    private fun parseCatalog(jsonText: String): CachedCatalog? {
        return runCatching {
            val root = JSONObject(jsonText)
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
            val blockedJson = root.optJSONObject("blocked")
            val blocked = HashMap<String, Long>()
            if (blockedJson != null) {
                val keys = blockedJson.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    blocked[key] = blockedJson.optLong(key, 0L)
                }
            }
            CachedCatalog(
                complete = complete,
                entries = entries,
                sweptAtMs = root.optLong("sweptAt", 0L),
                deltaAtMs = root.optLong("deltaAt", 0L),
                blocked = blocked,
            )
        }.getOrNull()
    }

    @Synchronized
    private fun writeCache(
        entries: List<InsecamEntry>,
        complete: Boolean,
        sweptAtMs: Long,
        deltaAtMs: Long,
    ) {
        runCatching {
            val nowMs = System.currentTimeMillis()
            val arr = JSONArray()
            for (e in entries) {
                // A crawl in flight still carries the entries the health sweep has
                // already deleted; dropping them here is what makes a prune stick.
                val blockedUntilMs = blockedUntil[e.id]
                if (blockedUntilMs != null && blockedUntilMs > nowMs) continue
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
            val blockedJson = JSONObject()
            for ((id, until) in blockedUntil) {
                if (until > nowMs) blockedJson.put(id, until)
            }
            val payload = JSONObject()
                .put("complete", complete)
                .put("sweptAt", sweptAtMs)
                .put("deltaAt", deltaAtMs)
                .put("blocked", blockedJson)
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
