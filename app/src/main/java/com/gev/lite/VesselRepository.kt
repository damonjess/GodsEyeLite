package com.gev.lite

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** One vessel as sent to the globe. Speeds are m/s, bearings degrees true. */
data class Vessel(
    val mmsi: Long,
    val name: String,
    val lat: Double,
    val lon: Double,
    /** Speed over ground in metres per second (converted from AIS knots). */
    val speedMs: Double,
    /** Course over ground, degrees clockwise from true north. */
    val courseDeg: Double,
    /** Bow heading, degrees true. Equals [courseDeg] when the feed omits it. */
    val headingDeg: Double,
    val destination: String,
    /** Raw AIS ship-type code, 0 when unknown. */
    val shipType: Int,
    val callSign: String,
    /** AIS navigational status (0 under way, 5 moored, ...). */
    val navStat: Int,
    /** sar | passenger | cargo | tanker | fishing | other */
    val category: String,
    val imo: Int = 0,
    val draughtM: Double = 0.0,
    val lengthM: Int = 0,
    val beamM: Int = 0,
    /** AIS ETA decoded to "02 MAY 09:32 UTC", empty when not available. */
    val etaText: String = "",
    val rotDeg: Double = 0.0,
    val flag: String = "",
    val flagCode: String = "",
    val navText: String = "",
)

/**
 * Fetches the keyless Fintraffic Digitraffic Marine AIS feed, and enriches a
 * tapped ship on demand from two more free, keyless sources.
 *
 * AIS: [LOCATIONS_URL] carries every position and the motion fields, while
 * [VESSELS_URL] carries static particulars keyed by MMSI. The static catalog is
 * cached for an hour; each 30 s poll only re-downloads positions.
 *
 * On tap ([detailsFor]):
 *  - Digitraffic Portnet (`/port-call/v1/...`) supplies official particulars
 *    and the latest port call. It is queried per vessel, so the 455 KB port
 *    catalog is only fetched once and cached for an hour.
 *  - Wikidata (IMO P458 / MMSI P587) supplies operator, owner, shipyard, build
 *    year, capacity, home port, the English article and the Commons category
 *    (P373).
 *  - Wikimedia Commons supplies a licensed photo: the item's P18 image first,
 *    then the P373 category, then the IMO category/search, and finally a
 *    name search guarded against namesakes.
 */
internal class VesselRepository {

    companion object {
        private const val TAG = "VesselRepository"
        const val LOCATIONS_URL = "https://meri.digitraffic.fi/api/ais/v1/locations"
        const val VESSELS_URL = "https://meri.digitraffic.fi/api/ais/v1/vessels"
        const val VESSEL_DETAILS_URL = "https://meri.digitraffic.fi/api/port-call/v1/vessel-details"
        const val PORT_CALLS_URL = "https://meri.digitraffic.fi/api/port-call/v1/port-calls"
        const val PORTS_URL = "https://meri.digitraffic.fi/api/port-call/v1/ports"
        const val SPARQL_URL = "https://query.wikidata.org/sparql"
        const val COMMONS_API = "https://commons.wikimedia.org/w/api.php"

        private const val TIMEOUT_MS = 15_000
        private const val MAX_VESSELS = 800
        private const val META_TTL_MS = 60 * 60 * 1000L

        private const val DETAILS_TTL_MS = 6 * 60 * 60 * 1000L
        // A payload without a photo may only be missing because Commons was
        // slow or rate-limited, so it is retried rather than pinned for hours.
        private const val PARTIAL_TTL_MS = 3 * 60 * 1000L
        private const val MAX_DETAILS = 300
        private const val PORT_CALLS_TTL_MS = 30 * 60 * 1000L
        private const val PORTS_TTL_MS = 60 * 60 * 1000L

        private const val KT_TO_MS = 0.514444
        private const val SOG_UNAVAILABLE = 102.2
        private const val COG_UNAVAILABLE = 359.9
        private const val DIGITRAFFIC_USER = "gods-eye-lite"

        private val TIME_OUT = DateTimeFormatter.ofPattern("dd MMM HH:mm", Locale.US)
            .withZone(ZoneOffset.UTC)
        private val MONTHS = arrayOf(
            "", "JAN", "FEB", "MAR", "APR", "MAY", "JUN",
            "JUL", "AUG", "SEP", "OCT", "NOV", "DEC",
        )

        /**
         * ITU Maritime Identification Digits: the first three digits of an
         * MMSI name the flag state. Covers the Baltic/Nordic region, the rest
         * of Europe, and the flags of convenience that actually call here.
         */
        private val MID: Map<Int, Pair<String, String>> = mapOf(
            211 to ("Germany" to "DE"),
            215 to ("Malta" to "MT"),
            218 to ("Germany" to "DE"),
            219 to ("Denmark" to "DK"),
            220 to ("Denmark" to "DK"),
            224 to ("Spain" to "ES"),
            225 to ("Spain" to "ES"),
            226 to ("France" to "FR"),
            227 to ("France" to "FR"),
            228 to ("France" to "FR"),
            229 to ("Malta" to "MT"),
            230 to ("Finland" to "FI"),
            231 to ("Faroe Islands" to "FO"),
            232 to ("United Kingdom" to "GB"),
            233 to ("United Kingdom" to "GB"),
            234 to ("United Kingdom" to "GB"),
            235 to ("United Kingdom" to "GB"),
            236 to ("Gibraltar" to "GI"),
            237 to ("Greece" to "GR"),
            238 to ("Croatia" to "HR"),
            244 to ("Netherlands" to "NL"),
            245 to ("Netherlands" to "NL"),
            246 to ("Netherlands" to "NL"),
            247 to ("Italy" to "IT"),
            248 to ("Malta" to "MT"),
            249 to ("Malta" to "MT"),
            250 to ("Ireland" to "IE"),
            251 to ("Iceland" to "IS"),
            253 to ("Luxembourg" to "LU"),
            255 to ("Portugal" to "PT"),
            256 to ("Malta" to "MT"),
            257 to ("Norway" to "NO"),
            258 to ("Norway" to "NO"),
            259 to ("Norway" to "NO"),
            261 to ("Poland" to "PL"),
            263 to ("Portugal" to "PT"),
            265 to ("Sweden" to "SE"),
            266 to ("Sweden" to "SE"),
            269 to ("Switzerland" to "CH"),
            270 to ("Czechia" to "CZ"),
            271 to ("Türkiye" to "TR"),
            272 to ("Ukraine" to "UA"),
            273 to ("Russia" to "RU"),
            275 to ("Latvia" to "LV"),
            276 to ("Estonia" to "EE"),
            277 to ("Lithuania" to "LT"),
            278 to ("Slovenia" to "SI"),
            279 to ("Serbia" to "RS"),
            304 to ("Antigua and Barbuda" to "AG"),
            305 to ("Antigua and Barbuda" to "AG"),
            308 to ("Bahamas" to "BS"),
            309 to ("Bahamas" to "BS"),
            311 to ("Bermuda" to "BM"),
            316 to ("Canada" to "CA"),
            319 to ("Cayman Islands" to "KY"),
            338 to ("United States" to "US"),
            351 to ("Panama" to "PA"),
            352 to ("Panama" to "PA"),
            353 to ("Panama" to "PA"),
            354 to ("Panama" to "PA"),
            355 to ("Panama" to "PA"),
            356 to ("Panama" to "PA"),
            357 to ("Panama" to "PA"),
            370 to ("Panama" to "PA"),
            371 to ("Panama" to "PA"),
            372 to ("Panama" to "PA"),
            373 to ("Panama" to "PA"),
            374 to ("Panama" to "PA"),
            375 to ("Saint Vincent and the Grenadines" to "VC"),
            376 to ("Saint Vincent and the Grenadines" to "VC"),
            377 to ("Saint Vincent and the Grenadines" to "VC"),
            412 to ("China" to "CN"),
            413 to ("China" to "CN"),
            431 to ("Japan" to "JP"),
            432 to ("Japan" to "JP"),
            440 to ("South Korea" to "KR"),
            441 to ("South Korea" to "KR"),
            477 to ("Hong Kong" to "HK"),
            503 to ("Australia" to "AU"),
            512 to ("New Zealand" to "NZ"),
            525 to ("Indonesia" to "ID"),
            533 to ("Malaysia" to "MY"),
            538 to ("Marshall Islands" to "MH"),
            548 to ("Philippines" to "PH"),
            563 to ("Singapore" to "SG"),
            564 to ("Singapore" to "SG"),
            565 to ("Singapore" to "SG"),
            566 to ("Singapore" to "SG"),
            574 to ("Vietnam" to "VN"),
            636 to ("Liberia" to "LR"),
            637 to ("Liberia" to "LR"),
            710 to ("Brazil" to "BR"),
            725 to ("Chile" to "CL"),
        )

        private val NAV_STATUS = arrayOf(
            "UNDER WAY", "AT ANCHOR", "NOT UNDER COMMAND", "RESTRICTED MANOEUVRABILITY",
            "CONSTRAINED BY DRAUGHT", "MOORED", "AGROUND", "FISHING",
            "UNDER SAIL", "HIGH-SPEED CRAFT", "WING IN GROUND", "RESERVED",
            "RESERVED", "RESERVED", "AIS-SART", "UNDEFINED",
        )

        /**
         * AIS reserves month 0 and day 0 for "not available", and transponders
         * that have no ETA routinely send 01 JAN 00:00 instead, which is just
         * as meaningless on a card.
         */
        private fun isEtaUnset(month: Int, day: Int, hour: Int, minute: Int): Boolean =
            month < 1 || month > 12 || day <= 0 || day > 31 || hour < 0 || hour > 23 ||
                minute < 0 || minute > 59 ||
                (month == 1 && day == 1 && hour == 0 && minute == 0)
    }

    private val userAgent = "GodsEyeLite/1.0 (Android; AIS viewer; contact: dev@godseye-lite.app)"

    private class MetaCache(val atMs: Long, val byMmsi: Map<Long, JSONObject>)
    private class Cached<T>(val atMs: Long, val value: T)

    @Volatile
    private var metaCache: MetaCache? = null

    @Volatile
    private var portCallsCache: Cached<JSONArray>? = null

    @Volatile
    private var portsCache: Cached<Map<String, String>>? = null

    private val detailsCache = ConcurrentHashMap<String, Cached<JSONObject>>()

    // ── Live positions ─────────────────────────────────────────────────────────

    /**
     * Latest positions plus cached metadata, or null when the position feed is
     * unreachable. A metadata failure is tolerated: the ships still appear,
     * just without names.
     */
    fun load(): List<Vessel>? {
        val locations = httpGet(LOCATIONS_URL) ?: return null
        val now = System.currentTimeMillis()
        val cached = metaCache
        val meta = if (cached != null && now - cached.atMs < META_TTL_MS) {
            cached.byMmsi
        } else {
            val body = httpGet(VESSELS_URL)
            if (body == null) {
                cached?.byMmsi ?: emptyMap()
            } else {
                val parsed = runCatching { parseVessels(body) }
                    .onFailure { android.util.Log.w(TAG, "vessel metadata parse failed: ${it.message}") }
                    .getOrDefault(emptyMap())
                // Only cache a real answer, so a one-off empty body is retried.
                if (parsed.isNotEmpty()) metaCache = MetaCache(now, parsed)
                parsed
            }
        }
        return parse(locations, meta)
    }

    /**
     * Joins a locations response with a vessels response.
     *
     * `vesselsBody` may be null (metadata unavailable) or empty. Vessels whose
     * coordinates are missing, NaN or off the planet are dropped. The result is
     * capped at [MAX_VESSELS], moving ships first, so a feed hiccup that leaves
     * a thousand moored boats cannot crowd out the traffic that matters.
     */
    internal fun parse(locationsBody: String, vesselsBody: String?): List<Vessel> {
        val meta = if (vesselsBody.isNullOrBlank()) emptyMap() else parseVessels(vesselsBody)
        return parse(locationsBody, meta)
    }

    private fun parse(locationsBody: String, meta: Map<Long, JSONObject>): List<Vessel> {
        val root = runCatching { JSONObject(locationsBody) }.getOrNull() ?: return emptyList()
        val features = root.optJSONArray("features") ?: return emptyList()
        val parsed = ArrayList<Vessel>(minOf(features.length(), MAX_VESSELS))

        for (i in 0 until features.length()) {
            val feature = features.optJSONObject(i) ?: continue
            val mmsi = feature.optLong("mmsi", 0L)
            if (mmsi <= 0L) continue

            val coordinates = feature.optJSONObject("geometry")?.optJSONArray("coordinates")
            if (coordinates == null || coordinates.length() < 2) continue
            val lon = coordinates.optDouble(0, Double.NaN)
            val lat = coordinates.optDouble(1, Double.NaN)
            if (!lat.isFinite() || !lon.isFinite()) continue
            if (lat < -90.0 || lat > 90.0 || lon < -180.0 || lon > 180.0) continue

            val props = feature.optJSONObject("properties")
            val sog = props?.optDouble("sog", Double.NaN) ?: Double.NaN
            val speedMs = if (sog.isFinite() && sog >= 0.0 && sog <= SOG_UNAVAILABLE) {
                sog * KT_TO_MS
            } else {
                0.0
            }

            val headingRaw = props?.optDouble("heading", Double.NaN) ?: Double.NaN
            val heading = if (headingRaw.isFinite() && headingRaw >= 0.0 && headingRaw < 360.0) {
                headingRaw
            } else {
                Double.NaN
            }
            val cogRaw = props?.optDouble("cog", Double.NaN) ?: Double.NaN
            val course = if (cogRaw.isFinite() && cogRaw >= 0.0 && cogRaw <= COG_UNAVAILABLE) {
                cogRaw
            } else {
                Double.NaN
            }

            // A moored ship reports no course; pointing it at its last heading
            // keeps the icon stable instead of spinning it to north.
            val bearing = when {
                course.isFinite() -> course
                heading.isFinite() -> heading
                else -> 0.0
            }
            val bow = when {
                heading.isFinite() -> heading
                course.isFinite() -> course
                else -> 0.0
            }

            val info = meta[mmsi]
            val shipType = info?.optInt("shipType", 0) ?: 0
            val refA = info?.optInt("referencePointA", 0) ?: 0
            val refB = info?.optInt("referencePointB", 0) ?: 0
            val refC = info?.optInt("referencePointC", 0) ?: 0
            val refD = info?.optInt("referencePointD", 0) ?: 0
            val lengthM = if (refA > 0 && refB > 0) refA + refB else 0
            val beamM = if (refC > 0 && refD > 0) refC + refD else 0
            val draughtRaw = info?.optDouble("draught", 0.0) ?: 0.0
            val navStat = props?.optInt("navStat", -1) ?: -1
            val mid = midFor(mmsi)

            parsed += Vessel(
                mmsi = mmsi,
                name = clean(info?.optString("name")),
                lat = lat,
                lon = lon,
                speedMs = speedMs,
                courseDeg = bearing,
                headingDeg = bow,
                destination = clean(info?.optString("destination")),
                shipType = shipType,
                callSign = clean(info?.optString("callSign")),
                navStat = navStat,
                category = categoryFor(shipType),
                imo = info?.optInt("imo", 0) ?: 0,
                draughtM = if (draughtRaw.isFinite() && draughtRaw > 0) draughtRaw / 10.0 else 0.0,
                lengthM = lengthM,
                beamM = beamM,
                etaText = etaText(info?.optInt("eta", 0) ?: 0),
                rotDeg = props?.optDouble("rot", 0.0)?.takeIf { it.isFinite() } ?: 0.0,
                flag = mid?.first ?: "",
                flagCode = mid?.second ?: "",
                navText = navStatusText(navStat),
            )
        }

        if (parsed.size <= MAX_VESSELS) return parsed

        // Moving ships first, then the rest in feed order.
        val sorted = parsed.sortedByDescending { it.speedMs }
        return sorted.take(MAX_VESSELS)
    }

    /** AIS ship-type ranges, as used for the globe's category colours. */
    internal fun categoryFor(shipType: Int): String = when {
        // 50-59 covers pilot, search and rescue, tug and law-enforcement craft:
        // the vessels that need the high-visibility treatment.
        shipType in 50..59 -> "sar"
        shipType in 60..69 -> "passenger"
        shipType in 70..79 -> "cargo"
        shipType in 80..89 -> "tanker"
        shipType == 30 -> "fishing"
        else -> "other"
    }

    /**
     * Decodes the AIS 20-bit ETA field: month (4 bits), day (5), hour (5),
     * minute (6). Returns "" for the "not available" sentinels.
     */
    internal fun etaText(bits: Int): String {
        if (bits <= 0) return ""
        val month = (bits shr 16) and 0x0F
        val day = (bits shr 11) and 0x1F
        val hour = (bits shr 6) and 0x1F
        val minute = bits and 0x3F
        if (isEtaUnset(month, day, hour, minute)) return ""
        return String.format(Locale.US, "%02d %s %02d:%02d UTC", day, MONTHS[month], hour, minute)
    }

    /** Flag state from the MMSI's first three digits, or null when unknown. */
    internal fun midFor(mmsi: Long): Pair<String, String>? {
        if (mmsi < 100_000_000L || mmsi > 999_999_999L) return null
        return MID[(mmsi / 1_000_000L).toInt()]
    }

    internal fun navStatusText(navStat: Int): String {
        if (navStat < 0 || navStat >= NAV_STATUS.size) return ""
        return NAV_STATUS[navStat]
    }

    /**
     * Maps MMSI to its static metadata.
     *
     * The locations feed is GeoJSON, but `/api/ais/v1/vessels` is a plain JSON
     * array of flat records (`[{mmsi, name, shipType, ...}]`). Parsing only
     * `features` silently joins nothing, so both shapes are accepted here.
     */
    private fun parseVessels(body: String): Map<Long, JSONObject> {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return emptyMap()
        val records: JSONArray = if (trimmed.startsWith("[")) {
            runCatching { JSONArray(trimmed) }.getOrNull() ?: return emptyMap()
        } else {
            runCatching { JSONObject(trimmed).optJSONArray("features") }.getOrNull()
                ?: return emptyMap()
        }
        val out = HashMap<Long, JSONObject>(records.length())
        for (i in 0 until records.length()) {
            val record = records.optJSONObject(i) ?: continue
            val mmsi = record.optLong("mmsi", 0L)
            if (mmsi <= 0L) continue
            // A flat record is its own property bag; a GeoJSON feature nests
            // its metadata under `properties`.
            out[mmsi] = record.optJSONObject("properties") ?: record
        }
        return out
    }

    private fun clean(value: String?): String {
        if (value == null) return ""
        val trimmed = value.trim()
        return if (trimmed.isEmpty() || trimmed == "null") "" else trimmed
    }

    /**
     * Compact JSON for the globe: the feed is up to 800 vessels every 30 s.
     *
     * m MMSI, n name, la/lo degrees, s speed m/s, c course, h heading,
     * d destination, t ship type, cs call sign, ns nav status, k category,
     * im IMO, dr draught m, ln length m, bm beam m, et ETA text, rot turn rate,
     * ct flag country, cc flag code, nst decoded nav status.
     */
    fun toJson(vessels: List<Vessel>): JSONArray {
        val array = JSONArray()
        for (v in vessels) {
            array.put(
                JSONObject()
                    .put("m", v.mmsi)
                    .put("n", v.name.take(32))
                    .put("la", Math.round(v.lat * 1e5) / 1e5)
                    .put("lo", Math.round(v.lon * 1e5) / 1e5)
                    .put("s", Math.round(v.speedMs * 10) / 10.0)
                    .put("c", Math.round(v.courseDeg))
                    .put("h", Math.round(v.headingDeg))
                    .put("d", v.destination.take(28))
                    .put("t", v.shipType)
                    .put("cs", v.callSign.take(12))
                    .put("ns", v.navStat)
                    .put("k", v.category)
                    .put("im", v.imo)
                    .put("dr", Math.round(v.draughtM * 10) / 10.0)
                    .put("ln", v.lengthM)
                    .put("bm", v.beamM)
                    .put("et", v.etaText)
                    .put("rot", Math.round(v.rotDeg * 10) / 10.0)
                    .put("ct", v.flag)
                    .put("cc", v.flagCode)
                    .put("nst", v.navText),
            )
        }
        return array
    }

    // ── On-demand enrichment for a tapped vessel ──────────────────────────────

    /**
     * Registry, voyage and media for one ship. Cached for six hours per MMSI.
     *
     * Returns `{photo:{src,by,license,link}, portnet:{...}, wiki:{...}}`, or
     * null when every source failed. All three sources are free and keyless.
     */
    fun detailsFor(mmsi: Long, imo: Int, name: String): JSONObject? {
        val key = mmsi.toString()
        val now = System.currentTimeMillis()
        detailsCache[key]?.let { cached ->
            if (now - cached.atMs < detailsTtlMs(cached.value)) return cached.value
        }
        if (detailsCache.size > MAX_DETAILS) detailsCache.clear()

        val out = JSONObject()

        val vesselDetails = fetchVesselDetails(mmsi, imo)
        val particulars = if (vesselDetails == null) JSONObject() else parsePortnetDetails(vesselDetails.toString())
        val call = latestPortCall(mmsi, imo)
        if (call != null) {
            val ports = portNames()
            val voyage = runCatching { parsePortCall(call.toString(), mmsi, imo, ports) }.getOrDefault(JSONObject())
            for (k in voyage.keys()) particulars.put(k, voyage.get(k))
        }
        if (particulars.length() > 0) out.put("portnet", particulars)

        val wiki = fetchWiki(imo, mmsi, name)
        val imageTitle = wiki?.optString("image").orEmpty()
        val commonsCategory = wiki?.optString("commonsCategory").orEmpty()
        wiki?.remove("image")
        wiki?.remove("commonsCategory")
        if (wiki != null && wiki.length() > 0) out.put("wiki", wiki)

        // Best evidence first: the item's own P18 file, then the Commons
        // category Wikidata records for the ship, then the IMO-based lookups,
        // and only then the ship's name, which is the weakest signal.
        val photo = when {
            imageTitle.isNotEmpty() -> commonsImage("File:$imageTitle")
            else -> null
        }
            ?: if (commonsCategory.isNotEmpty()) commonsCategoryFiles(commonsCategory) else null
            ?: if (imo > 0) commonsCategoryFiles("Category:IMO $imo") else null
            ?: if (imo > 0) commonsSearch(imo) else null
            ?: commonsNameSearch(name, imo)
        if (photo != null) out.put("photo", photo)

        if (out.length() == 0) return null
        detailsCache[key] = Cached(now, out)
        return out
    }

    /**
     * How long a payload stays warm. A result with a photo is stable; one
     * without may only be missing because a source was unavailable, so a
     * later tap retries instead of waiting six hours.
     */
    internal fun detailsTtlMs(payload: JSONObject): Long =
        if (payload.has("photo")) DETAILS_TTL_MS else PARTIAL_TTL_MS

    private fun fetchVesselDetails(mmsi: Long, imo: Int): JSONObject? {
        if (mmsi > 0) {
            val body = httpGet("$VESSEL_DETAILS_URL?mmsi=$mmsi") ?: ""
            firstJson(body)?.let { return it }
        }
        if (imo > 0) {
            val body = httpGet("$VESSEL_DETAILS_URL?imo=$imo") ?: ""
            firstJson(body)?.let { return it }
        }
        return null
    }

    private fun firstJson(body: String): JSONObject? {
        if (body.isBlank()) return null
        val trimmed = body.trim()
        return if (trimmed.startsWith("[")) {
            runCatching { JSONArray(trimmed).optJSONObject(0) }.getOrNull()
        } else {
            runCatching { JSONObject(trimmed) }.getOrNull()
        }
    }

    /**
     * Official particulars from a `/vessel-details` response. Portnet's field
     * names are not AIS's: tonnage is `deathWeight`, length is
     * `overallLength`, and ice class sits under `vesselConstruction`.
     */
    internal fun parsePortnetDetails(body: String): JSONObject {
        val record = firstJson(body) ?: return JSONObject()
        val dims = record.optJSONObject("vesselDimensions")
        val construction = record.optJSONObject("vesselConstruction")
        val registration = record.optJSONObject("vesselRegistration")
        val out = JSONObject()

        dims?.let { d ->
            d.optInt("grossTonnage", 0).takeIf { it > 0 }?.let { out.put("gt", group(it)) }
            d.optInt("deathWeight", 0).takeIf { it > 0 }?.let { out.put("dwt", group(it)) }
            d.optInt("netTonnage", 0).takeIf { it > 0 }?.let { out.put("net", group(it)) }
            d.optDouble("overallLength", 0.0).takeIf { it > 0 }?.let { out.put("loa", it.round1()) }
            d.optDouble("breadth", 0.0).takeIf { it > 0 }?.let { out.put("beam", it.round1()) }
            d.optDouble("maxSpeed", 0.0).takeIf { it > 0 }?.let { out.put("maxSpeed", it.round1()) }
        }
        construction?.optString("iceClassCode").orEmpty().trim()
            .takeIf { it.isNotEmpty() && !it.equals("UNKNOWN", true) }
            ?.let { out.put("ice", it.uppercase(Locale.US).replace("IA", "1A")) }
        registration?.optString("portOfRegistry").orEmpty().trim()
            .takeIf { it.isNotEmpty() && it != " " }
            ?.let { out.put("registry", it) }
        registration?.optString("nationality").orEmpty().trim()
            .takeIf { it.isNotEmpty() && it != " " }
            ?.let { out.put("flag", it.uppercase(Locale.US)) }
        record.optString("radioCallSign").orEmpty().trim()
            .takeIf { it.isNotEmpty() }
            ?.let { out.put("callSign", it) }
        return out
    }

    /** Latest port call for the ship, from the cached catalog. */
    private fun latestPortCall(mmsi: Long, imo: Int): JSONObject? {
        val calls = portCalls() ?: return null
        var best: JSONObject? = null
        var bestTime = ""
        for (i in 0 until calls.length()) {
            val call = calls.optJSONObject(i) ?: continue
            val matches = (mmsi > 0 && call.optLong("mmsi", 0L) == mmsi) ||
                (imo > 0 && call.optInt("imoLloyds", 0) == imo)
            if (!matches) continue
            val stamp = call.optString("portCallTimestamp")
            if (best == null || stamp > bestTime) {
                best = call
                bestTime = stamp
            }
        }
        return best
    }

    /**
     * Selects the latest matching call and flattens it for the card. Port and
     * berth timing live inside `portAreaDetails`; the agent is the first entry
     * of `agentInfo`.
     */
    internal fun parsePortCall(
        body: String,
        mmsi: Long,
        imo: Int,
        ports: Map<String, String>,
    ): JSONObject {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return JSONObject()
        // Accept either the catalog ({portCalls:[...]}) or one call object, so
        // detailsFor can hand over the record it already picked.
        val calls = root.optJSONArray("portCalls") ?: JSONArray().put(root)
        var best: JSONObject? = null
        var bestTime = ""
        for (i in 0 until calls.length()) {
            val call = calls.optJSONObject(i) ?: continue
            val matches = (mmsi > 0 && call.optLong("mmsi", 0L) == mmsi) ||
                (imo > 0 && call.optInt("imoLloyds", 0) == imo)
            if (!matches) continue
            val stamp = call.optString("portCallTimestamp")
            if (best == null || stamp > bestTime) {
                best = call
                bestTime = stamp
            }
        }
        val call = best ?: return JSONObject()
        val out = JSONObject()

        fun portName(code: String): String {
            val trimmed = code.trim()
            if (trimmed.isEmpty()) return ""
            return ports[trimmed] ?: trimmed
        }
        call.optString("prevPort").let { if (portName(it).isNotEmpty()) out.put("prev", portName(it)) }
        call.optString("portToVisit").let { if (portName(it).isNotEmpty()) out.put("port", portName(it)) }
        call.optString("nextPort").let { if (portName(it).isNotEmpty()) out.put("next", portName(it)) }

        val area = call.optJSONArray("portAreaDetails")?.optJSONObject(0)
        area?.optString("berthName").orEmpty().trim()
            .takeIf { it.isNotEmpty() && it != " " }
            ?.let { out.put("berth", it) }
        area?.optString("portAreaName").orEmpty().trim()
            .takeIf { it.isNotEmpty() && it != " " }
            ?.let { out.put("area", it) }
        for ((field, label) in listOf("eta" to "eta", "ata" to "ata", "etd" to "etd", "atd" to "atd")) {
            area?.optString(field).orEmpty().let { iso ->
                val text = formatTime(iso)
                if (text.isNotEmpty()) out.put(label, text)
            }
        }
        call.optJSONArray("agentInfo")?.optJSONObject(0)?.optString("name").orEmpty().trim()
            .takeIf { it.isNotEmpty() && it != " " }
            ?.let { out.put("agent", it) }
        return out
    }

    /** UN/LOCODE -> human port name, from `/port-call/v1/ports`. */
    internal fun parsePortNames(body: String): Map<String, String> {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyMap()
        val features = root.optJSONObject("ssnLocations")?.optJSONArray("features") ?: return emptyMap()
        val out = HashMap<String, String>(features.length())
        for (i in 0 until features.length()) {
            val props = features.optJSONObject(i)?.optJSONObject("properties") ?: continue
            val locode = props.optString("locode").trim()
            val name = props.optString("locationName").trim()
            if (locode.isNotEmpty() && name.isNotEmpty()) out[locode] = name
        }
        return out
    }

    private fun portCalls(): JSONArray? {
        val now = System.currentTimeMillis()
        portCallsCache?.let { if (now - it.atMs < PORT_CALLS_TTL_MS) return it.value }
        val body = httpGet(PORT_CALLS_URL) ?: return portCallsCache?.value
        val calls = runCatching { JSONObject(body).optJSONArray("portCalls") }.getOrNull() ?: return null
        portCallsCache = Cached(now, calls)
        return calls
    }

    private fun portNames(): Map<String, String> {
        val now = System.currentTimeMillis()
        portsCache?.let { if (now - it.atMs < PORTS_TTL_MS) return it.value }
        val body = httpGet(PORTS_URL) ?: return portsCache?.value ?: emptyMap()
        val names = parsePortNames(body)
        if (names.isNotEmpty()) portsCache = Cached(now, names)
        return names
    }

    // ── Wikidata ──────────────────────────────────────────────────────────────

    /**
     * Operator/owner/shipyard/build year/capacity/home port/article, the P18
     * image filename and the P373 Commons category, matched by IMO (P458) and
     * falling back to MMSI (P587).
     */
    private fun fetchWiki(imo: Int, mmsi: Long, name: String): JSONObject? {
        if (imo <= 0 && mmsi <= 0) return null
        val match = if (imo > 0) {
            """?item wdt:P458 "$imo" ."""
        } else {
            """?item wdt:P587 "$mmsi" ."""
        }
        val query = """
            SELECT ?item ?itemLabel ?image ?commonscat ?operatorLabel ?ownerLabel ?shipyardLabel
                   ?built ?service ?homeportLabel ?capacity ?article WHERE {
              $match
              OPTIONAL { ?item wdt:P18 ?image }
              OPTIONAL { ?item wdt:P373 ?commonscat }
              OPTIONAL { ?item wdt:P137 ?operator }
              OPTIONAL { ?item wdt:P127 ?owner }
              OPTIONAL { ?item wdt:P176 ?shipyard }
              OPTIONAL { ?item wdt:P571 ?built }
              OPTIONAL { ?item wdt:P729 ?service }
              OPTIONAL { ?item wdt:P504 ?homeport }
              OPTIONAL { ?item wdt:P1083 ?capacity }
              OPTIONAL { ?article schema:about ?item ; schema:isPartOf <https://en.wikipedia.org/> }
              SERVICE wikibase:label { bd:serviceParam wikibase:language "en". }
            } LIMIT 5
        """.trimIndent()
        val body = httpGet(
            "$SPARQL_URL?format=json&query=" + URLEncoder.encode(query, "UTF-8"),
            mapOf("Accept" to "application/sparql-results+json"),
        ) ?: return null
        return parseWiki(body)
    }

    internal fun parseWiki(body: String): JSONObject {
        val bindings = runCatching {
            JSONObject(body).optJSONObject("results")?.optJSONArray("bindings")
        }.getOrNull() ?: return JSONObject()
        if (bindings.length() == 0) return JSONObject()

        val out = JSONObject()
        var image = ""
        var commonsCategory = ""
        var built = ""
        for (i in 0 until bindings.length()) {
            val row = bindings.optJSONObject(i) ?: continue
            fun value(key: String): String = row.optJSONObject(key)?.optString("value").orEmpty()

            if (image.isEmpty() && value("image").isNotEmpty()) image = value("image")
            if (commonsCategory.isEmpty() && value("commonscat").isNotEmpty()) {
                commonsCategory = value("commonscat")
            }
            if (built.isEmpty()) {
                val year = value("built").take(4).ifEmpty { value("service").take(4) }
                if (year.length == 4 && year.all { it.isDigit() }) built = year
            }
            putIfMissing(out, "operator", value("operatorLabel"))
            putIfMissing(out, "owner", value("ownerLabel"))
            putIfMissing(out, "shipyard", value("shipyardLabel"))
            putIfMissing(out, "homePort", value("homeportLabel"))
            putIfMissing(out, "capacity", value("capacity"))
            putIfMissing(out, "url", value("article"))
        }
        if (built.isNotEmpty()) out.put("built", built)
        if (image.isNotEmpty()) {
            out.put("image", imageFileName(image))
        }
        if (commonsCategory.isNotEmpty()) {
            out.put("commonsCategory", commonsCategory)
        }
        return out
    }

    /** Turns a Wikidata P18 Special:FilePath URI into a Commons file name. */
    internal fun imageFileName(uri: String): String {
        val marker = "Special:FilePath/"
        val raw = if (uri.contains(marker)) uri.substringAfter(marker) else uri.substringAfterLast('/')
        return runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
            .replace('_', ' ')
            .substringBefore('?')
    }

    private fun putIfMissing(out: JSONObject, key: String, value: String) {
        if (value.isBlank() || out.has(key)) return
        out.put(key, value)
    }

    // ── Wikimedia Commons photos ──────────────────────────────────────────────

    private fun commonsQuery(params: String): String? =
        httpGet("$COMMONS_API?action=query&format=json&prop=imageinfo&iiprop=url|extmetadata&iiurlwidth=480&$params")

    private fun commonsImage(title: String): JSONObject? {
        val body = commonsQuery("titles=" + URLEncoder.encode(title, "UTF-8")) ?: return null
        return parseCommonsImage(body, 0)
    }

    /** Files in a Commons category, e.g. "Viking Grace (ship, 2013)". */
    private fun commonsCategoryFiles(category: String): JSONObject? {
        val title = if (category.startsWith("Category:")) category else "Category:$category"
        val body = commonsQuery(
            "generator=categorymembers&gcmtype=file&gcmlimit=5&gcmtitle=" +
                URLEncoder.encode(title, "UTF-8"),
        ) ?: return null
        return parseCommonsImage(body, 0)
    }

    /**
     * Last resort: Commons file search by ship name. The file title has to
     * carry the name, and a file that states a different IMO is rejected, so a
     * common name cannot attach another ship's photo.
     */
    private fun commonsNameSearch(name: String, imo: Int): JSONObject? {
        val query = name.trim()
        if (query.length < 3) return null
        val body = commonsQuery(
            "generator=search&gsrnamespace=6&gsrlimit=8&gsrsearch=" +
                URLEncoder.encode("\"$query\" ship", "UTF-8"),
        ) ?: return null
        return parseCommonsImage(body, 0, requireName = query, rejectOtherImo = imo)
    }

    private fun commonsSearch(imo: Int): JSONObject? {
        val body = commonsQuery(
            "generator=search&gsrnamespace=6&gsrlimit=5&gsrsearch=" +
                URLEncoder.encode("\"IMO $imo\"", "UTF-8"),
        ) ?: return null
        return parseCommonsImage(body, imo)
    }

    /**
     * Picks the first usable thumbnail.
     *
     * When [requireImo] is set (category and search fallbacks), the file title
     * or description must contain the exact IMO number, because a Commons
     * search happily returns near misses. When [requireName] is set (name
     * fallback), the title must contain the ship name, and [rejectOtherImo]
     * drops files that name a different IMO.
     */
    internal fun parseCommonsImage(
        body: String,
        requireImo: Int,
        requireName: String = "",
        rejectOtherImo: Int = 0,
    ): JSONObject? {
        val pages = runCatching {
            JSONObject(body).optJSONObject("query")?.optJSONObject("pages")
        }.getOrNull() ?: return null

        for (key in pages.keys()) {
            val page = pages.optJSONObject(key) ?: continue
            val info = page.optJSONArray("imageinfo")?.optJSONObject(0) ?: continue
            val thumb = info.optString("thumburl")
            if (!thumb.startsWith("https://")) continue

            val meta = info.optJSONObject("extmetadata") ?: JSONObject()
            val title = page.optString("title")
            val description = cleanHtml(
                meta.optJSONObject("ImageDescription")?.optString("value").orEmpty(),
            )
            if (requireImo > 0) {
                if (!title.contains(requireImo.toString()) && !description.contains(requireImo.toString())) continue
            }
            if (requireName.isNotEmpty()) {
                if (!normalizeName(title).contains(normalizeName(requireName))) continue
                if (rejectOtherImo > 0 && mentionsOtherImo(title, description, imo = rejectOtherImo)) continue
            }

            val by = cleanHtml(meta.optJSONObject("Artist")?.optString("value").orEmpty())
            val license = cleanHtml(meta.optJSONObject("LicenseShortName")?.optString("value").orEmpty())
            return JSONObject()
                .put("src", thumb)
                .put("by", by.take(60))
                .put("license", license.take(32))
                .put("link", info.optString("descriptionurl"))
        }
        return null
    }

    /** Lowercase, underscores as spaces and runs of whitespace collapsed. */
    private fun normalizeName(value: String): String =
        value.lowercase(Locale.US)
            .replace('_', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()

    /** True when the text names an IMO number that is not [imo]. */
    private fun mentionsOtherImo(vararg texts: String, imo: Int): Boolean {
        val pattern = Regex("IMO\\s*#?\\s*([0-9]{7})", RegexOption.IGNORE_CASE)
        return texts.any { text ->
            pattern.findAll(text).any { match -> match.groupValues[1].toIntOrNull() != imo }
        }
    }

    private fun cleanHtml(value: String): String {
        if (value.isBlank()) return ""
        return value
            .replace(Regex("<[^>]*>"), "")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&nbsp;", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    // ── Formatting / HTTP ─────────────────────────────────────────────────────

    private fun group(value: Int): String = String.format(Locale.US, "%,d", value)

    private fun Double.round1(): Double = Math.round(this * 10) / 10.0

    /** ISO timestamp -> "27 NOV 03:05" in UTC, or "" when unparseable. */
    internal fun formatTime(iso: String): String {
        val trimmed = iso.trim()
        if (trimmed.isEmpty() || trimmed == "null") return ""
        return runCatching {
            TIME_OUT.format(Instant.parse(trimmed)).uppercase(Locale.US)
        }.getOrDefault("")
    }

    private fun httpGet(url: String, extraHeaders: Map<String, String> = emptyMap()): String? {
        val connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        return try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", userAgent)
            connection.setRequestProperty("Accept", "application/json")
            // Digitraffic answers 406 without this and compresses the catalog.
            connection.setRequestProperty("Accept-Encoding", "gzip")
            connection.setRequestProperty("Digitraffic-User", DIGITRAFFIC_USER)
            for ((name, value) in extraHeaders) connection.setRequestProperty(name, value)
            if (connection.responseCode !in 200..299) {
                null
            } else {
                val stream = if (connection.contentEncoding?.contains("gzip", ignoreCase = true) == true) {
                    java.util.zip.GZIPInputStream(connection.inputStream)
                } else {
                    connection.inputStream
                }
                stream.bufferedReader().use { it.readText() }
            }
        } catch (error: Exception) {
            android.util.Log.w(TAG, "GET failed for $url: ${error.message}")
            null
        } finally {
            connection.disconnect()
        }
    }
}
